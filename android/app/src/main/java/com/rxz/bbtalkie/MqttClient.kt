package com.rxz.bbtalkie

import android.os.Handler
import android.os.Looper
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * 极简 MQTT 3.1.1 客户端（TCP / TLS / WebSocket+TLS，QoS 0，Clean Session）。
 * 仅实现本项目所需：CONNECT / SUBSCRIBE / PUBLISH(QoS0) / PING / 断线自动重连。
 *
 * useWs=true 时走 MQTT over WebSocket（GET /mqtt，Sec-WebSocket-Protocol: mqtt，
 * 二进制帧 + 客户端掩码）。EMQX Cloud 8883 原生 TLS 单连接上行约 10 条/秒限速，
 * 8084 WSS 无此限制，语音 31.25 帧/秒必须用 WebSocket。
 */
class MqttClient(
    private val host: String,
    private val port: Int,
    private val useTls: Boolean,
    private val useWs: Boolean = false,
    private val username: String,
    private val password: String,
    private val clientId: String,
    private val onState: (connected: Boolean, detail: String) -> Unit,
    private val onMessage: (topic: String, payload: ByteArray) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val writeLock = Any()
    private val subsLock = Any()
    private val subscriptions = ArrayList<String>()

    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var connected = false
    @Volatile private var lastRecvAt = 0L
    private var packetId = 1
    private var loopThread: Thread? = null

    fun isConnected(): Boolean = connected

    fun subscribe(topic: String) {
        synchronized(subsLock) {
            if (!subscriptions.contains(topic)) subscriptions.add(topic)
        }
        if (connected) sendSubscribe(topic)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        loopThread = Thread({ runLoop() }, "mqtt-loop").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        closeSocket()
        try {
            loopThread?.interrupt()
        } catch (_: Exception) {
        }
        notifyState(false, "已断开")
    }

    private fun notifyState(c: Boolean, detail: String) {
        connected = c
        main.post { onState(c, detail) }
    }

    private fun closeSocket() {
        connected = false
        val s = socket
        socket = null
        output = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    private fun runLoop() {
        while (running.get()) {
            var detail = "连接结束"
            try {
                detail = connectAndServe()
            } catch (e: Exception) {
                detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                AppState.log("MQTT 异常: ${e.javaClass.simpleName}: $detail")
            } finally {
                closeSocket()
            }
            if (!running.get()) break
            notifyState(false, "连接断开：$detail，2 秒后重连")
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun connectAndServe(): String {
        val h = host.trim()
        val scheme = when {
            useWs && useTls -> "wss"
            useWs -> "ws"
            useTls -> "mqtts"
            else -> "mqtt"
        }
        AppState.log("MQTT 连接 $scheme://$h:$port${if (useWs) "/mqtt" else ""} (clientId=$clientId)")
        val raw = Socket()
        raw.connect(InetSocketAddress(h, port), 8000)
        raw.tcpNoDelay = true
        val s: Socket = if (useTls) {
            val ctx = SSLContext.getDefault()
            val ssl = ctx.socketFactory.createSocket(raw, h, port, true) as SSLSocket
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            try {
                params.serverNames = listOf(SNIHostName(h))
            } catch (_: Exception) {
            }
            ssl.sslParameters = params
            ssl.startHandshake()
            ssl
        } else {
            raw
        }
        socket = s
        val rawOut = s.getOutputStream()
        val rawIn = s.getInputStream()
        val out: OutputStream
        val inStream: InputStream
        if (useWs) {
            s.soTimeout = 10000
            wsHandshake(rawOut, rawIn, h, port)
            AppState.log("WebSocket 握手成功（/mqtt）")
            inStream = WsInput(rawIn, rawOut, writeLock)
            out = WsOutput(rawOut, writeLock)
        } else {
            inStream = rawIn
            out = rawOut
        }
        output = out
        writePacket(out, buildConnect())
        val ins = DataInputStream(inStream)
        s.soTimeout = 10000
        val first = readPacket(ins) ?: return "服务器关闭连接"
        if (first.type != 2 || first.body.size < 2) return "CONNACK 响应异常"
        val rc = first.body[1].toInt() and 0xFF
        if (rc != 0) return "MQTT 拒绝连接（返回码 $rc）"

        notifyState(true, "已连接 $h:$port")
        lastRecvAt = System.currentTimeMillis()
        s.soTimeout = 4000

        // 每次重连后重新订阅
        val toSub: List<String>
        synchronized(subsLock) { toSub = subscriptions.toList() }
        for (t in toSub) sendSubscribe(t)

        while (running.get() && connected) {
            try {
                val pkt = readPacket(ins) ?: break
                lastRecvAt = System.currentTimeMillis()
                handlePacket(pkt, out)
            } catch (_: SocketTimeoutException) {
                val idle = System.currentTimeMillis() - lastRecvAt
                if (idle > 30000) break
                sendPing(out)
            }
        }
        return "连接关闭"
    }

    /** 执行 WebSocket 握手（GET /mqtt，子协议 mqtt） */
    private fun wsHandshake(rawOut: OutputStream, rawIn: InputStream, h: String, p: Int) {
        val rnd = SecureRandom()
        val key = Base64.encodeToString(ByteArray(16).also { rnd.nextBytes(it) }, Base64.NO_WRAP)
        val req = "GET /mqtt HTTP/1.1\r\n" +
            "Host: $h:$p\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "Sec-WebSocket-Protocol: mqtt\r\n\r\n"
        rawOut.write(req.toByteArray(Charsets.US_ASCII))
        rawOut.flush()
        val head = ByteArrayOutputStream()
        var tail = 0
        while (true) {
            val b = rawIn.read()
            if (b < 0) throw IOException("WebSocket 握手时连接被关闭")
            head.write(b)
            tail = (tail shl 8) or (b and 0xFF)
            if (head.size() >= 4 && tail == 0x0D0A0D0A) break
            if (head.size() > 4096) throw IOException("WebSocket 握手响应过长")
        }
        val text = head.toString("US-ASCII")
        val first = text.lineSequence().firstOrNull() ?: ""
        if (!first.contains(" 101")) throw IOException("WebSocket 握手失败: ${first.trim()}")
    }

    private data class Packet(val type: Int, val flags: Int, val body: ByteArray)

    private fun readPacket(ins: DataInputStream): Packet? {
        val b0 = ins.read() // 包间空闲：按当前 soTimeout 抛 SocketTimeoutException，用于发送 PINGREQ
        if (b0 < 0) return null
        // 已收到包头字节：给剩余部分更长超时，避免半个包超时后流错位
        try {
            socket?.soTimeout = 15000
        } catch (_: Exception) {
        }
        try {
            var multiplier = 1
            var remaining = 0
            var count = 0
            while (true) {
                val b = ins.read()
                if (b < 0) return null
                remaining += (b and 0x7F) * multiplier
                if ((b and 0x80) == 0) break
                multiplier *= 128
                count++
                if (count > 3) throw java.io.IOException("remaining length 非法")
                if (remaining > 1 shl 20) throw java.io.IOException("报文过大")
            }
            val body = ByteArray(remaining)
            if (remaining > 0) ins.readFully(body)
            return Packet((b0 ushr 4) and 0x0F, b0 and 0x0F, body)
        } finally {
            try {
                socket?.soTimeout = 4000
            } catch (_: Exception) {
            }
        }
    }

    private fun handlePacket(pkt: Packet, out: OutputStream) {
        when (pkt.type) {
            3 -> { // PUBLISH
                val qos = (pkt.flags ushr 1) and 0x03
                val body = pkt.body
                if (body.size < 2) return
                val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                if (body.size < 2 + topicLen) return
                val topic = String(body, 2, topicLen, Charsets.UTF_8)
                var pos = 2 + topicLen
                if (qos > 0) {
                    if (body.size < pos + 2) return
                    val pid = ((body[pos].toInt() and 0xFF) shl 8) or (body[pos + 1].toInt() and 0xFF)
                    pos += 2
                    if (qos == 1) sendPubAck(out, pid)
                }
                val payload = body.copyOfRange(pos, body.size)
                try {
                    onMessage(topic, payload)
                } catch (e: Exception) {
                    AppState.log("处理 MQTT 消息异常: ${e.message}")
                }
            }
            13 -> { /* PINGRESP */ }
            9 -> { /* SUBACK */ }
            else -> {}
        }
    }

    private fun sendPubAck(out: OutputStream, pid: Int) {
        try {
            writePacket(out, byteArrayOf(0x40, 0x02, (pid shr 8).toByte(), pid.toByte()))
        } catch (_: Exception) {
        }
    }

    private fun sendPing(out: OutputStream) {
        try {
            writePacket(out, byteArrayOf(0xC0.toByte(), 0x00))
        } catch (e: Exception) {
            AppState.log("MQTT PING 写失败: ${e.javaClass.simpleName}: ${e.message}")
            closeSocket()
        }
    }

    fun publish(topic: String, payload: ByteArray): Boolean {
        val out = output ?: return false
        if (!connected) return false
        val t = topic.toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream()
        baos.write(0x30) // PUBLISH QoS0
        writeRemaining(baos, 2 + t.size + payload.size)
        baos.write((t.size shr 8) and 0xFF)
        baos.write(t.size and 0xFF)
        baos.write(t)
        baos.write(payload)
        return try {
            writePacket(out, baos.toByteArray())
            true
        } catch (e: Exception) {
            AppState.log("MQTT 发布失败: ${e.javaClass.simpleName}: ${e.message}")
            closeSocket()
            false
        }
    }

    private fun sendSubscribe(topic: String) {
        val out = output ?: return
        val t = topic.toByteArray(Charsets.UTF_8)
        val id = nextPacketId()
        val baos = ByteArrayOutputStream()
        baos.write(0x82)
        writeRemaining(baos, 2 + 2 + t.size + 1)
        baos.write((id shr 8) and 0xFF)
        baos.write(id and 0xFF)
        baos.write((t.size shr 8) and 0xFF)
        baos.write(t.size and 0xFF)
        baos.write(t)
        baos.write(0)
        try {
            writePacket(out, baos.toByteArray())
            AppState.log("MQTT 订阅 $topic")
        } catch (e: Exception) {
            AppState.log("MQTT 订阅写失败: ${e.javaClass.simpleName}: ${e.message}")
            closeSocket()
        }
    }

    private fun nextPacketId(): Int {
        synchronized(writeLock) {
            if (++packetId > 65000) packetId = 1
            return packetId
        }
    }

    private fun buildConnect(): ByteArray {
        val cid = clientId.toByteArray(Charsets.UTF_8)
        val user = username.toByteArray(Charsets.UTF_8)
        val pass = password.toByteArray(Charsets.UTF_8)
        var flags = 0x02 // clean session
        if (user.isNotEmpty()) flags = flags or 0x80
        if (pass.isNotEmpty()) flags = flags or 0x40
        val body = ByteArrayOutputStream()
        writeUtf(body, "MQTT".toByteArray(Charsets.UTF_8))
        body.write(4) // protocol level 4 (3.1.1)
        body.write(flags)
        body.write(0); body.write(30) // keepalive 30s
        writeUtf(body, cid)
        if (user.isNotEmpty()) writeUtf(body, user)
        if (pass.isNotEmpty()) writeUtf(body, pass)
        val b = body.toByteArray()
        val baos = ByteArrayOutputStream()
        baos.write(0x10)
        writeRemaining(baos, b.size)
        baos.write(b)
        return baos.toByteArray()
    }

    private fun writeUtf(out: ByteArrayOutputStream, bytes: ByteArray) {
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun writeRemaining(out: ByteArrayOutputStream, len: Int) {
        var x = len
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x > 0) b = b or 0x80
            out.write(b)
        } while (x > 0)
    }

    private fun writePacket(out: OutputStream, data: ByteArray) {
        synchronized(writeLock) {
            out.write(data)
            out.flush()
        }
    }
}


/** WebSocket 客户端发送流：每次 write 作为一条带掩码的二进制帧发送（锁与 MQTT 写锁共用） */
private class WsOutput(private val raw: OutputStream, private val lock: Any) : OutputStream() {
    private val rnd = SecureRandom()
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        synchronized(lock) {
            val mask = ByteArray(4).also { rnd.nextBytes(it) }
            val hd = ByteArrayOutputStream()
            hd.write(0x82) // FIN + 二进制帧
            when {
                len < 126 -> hd.write(0x80 or len)
                len < 65536 -> {
                    hd.write(0x80 or 126)
                    hd.write((len shr 8) and 0xFF)
                    hd.write(len and 0xFF)
                }
                else -> {
                    hd.write(0x80 or 127)
                    for (i in 7 downTo 0) hd.write(((len.toLong() shr (8 * i)) and 0xFF).toInt())
                }
            }
            hd.write(mask)
            raw.write(hd.toByteArray())
            val masked = ByteArray(len) { i -> (b[off + i].toInt() xor mask[i and 3].toInt()).toByte() }
            raw.write(masked)
            raw.flush()
        }
    }

    override fun flush() {
        synchronized(lock) { raw.flush() }
    }
}

/** WebSocket 客户端接收流：解析服务器帧（未掩码），自动回 Pong，拼接二进制负载为字节流 */
private class WsInput(
    private val rawIn: InputStream,
    private val rawOut: OutputStream,
    private val lock: Any
) : InputStream() {
    private val rnd = SecureRandom()
    private var buf = ByteArray(0)
    private var pos = 0

    override fun read(): Int {
        while (pos >= buf.size) {
            if (!nextDataFrame()) return -1
        }
        return buf[pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (pos >= buf.size) {
            if (!nextDataFrame()) return -1
        }
        val n = minOf(len, buf.size - pos)
        System.arraycopy(buf, pos, b, off, n)
        pos += n
        return n
    }

    private fun nextDataFrame(): Boolean {
        while (true) {
            val b0 = rawIn.read()
            if (b0 < 0) return false
            val b1 = rawIn.read()
            if (b1 < 0) return false
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val h = readN(2)
                len = ((h[0].toLong() and 0xFF) shl 8) or (h[1].toLong() and 0xFF)
            } else if (len == 127L) {
                val h = readN(8)
                var v = 0L
                for (x in h) v = (v shl 8) or (x.toLong() and 0xFF)
                len = v
            }
            if (len > 2L * 1024 * 1024) throw IOException("WebSocket 帧过大: $len")
            val mask = if (masked) readN(4) else null
            val payload = readN(len.toInt())
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            when (opcode) {
                0x2, 0x1, 0x0 -> { // 二进制 / 文本 / 续帧
                    if (payload.isNotEmpty()) {
                        buf = payload
                        pos = 0
                        return true
                    }
                }
                0x9 -> sendFrame(0xA, payload) // Ping -> Pong
                0xA -> {}                      // Pong
                0x8 -> return false            // Close
                else -> {}
            }
        }
    }

    private fun readN(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = rawIn.read(out, got, n - got)
            if (r < 0) throw java.io.EOFException("WebSocket 连接关闭")
            got += r
        }
        return out
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(lock) {
            val mask = ByteArray(4).also { rnd.nextBytes(it) }
            val hd = ByteArrayOutputStream()
            hd.write(0x80 or opcode)
            val n = payload.size
            when {
                n < 126 -> hd.write(0x80 or n)
                n < 65536 -> {
                    hd.write(0x80 or 126)
                    hd.write((n shr 8) and 0xFF)
                    hd.write(n and 0xFF)
                }
                else -> {
                    hd.write(0x80 or 127)
                    for (i in 7 downTo 0) hd.write(((n.toLong() shr (8 * i)) and 0xFF).toInt())
                }
            }
            hd.write(mask)
            rawOut.write(hd.toByteArray())
            val masked = ByteArray(n) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
            rawOut.write(masked)
            rawOut.flush()
        }
    }
}
