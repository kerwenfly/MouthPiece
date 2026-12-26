package com.rxz.bbtalkie

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手机端对讲：MQTT 收发 + 16k PCM 采集/播放 + 与固件一致的 IMA-ADPCM 编解码。
 * 主题：bbtalkie/<group>/{ping,cmd,audio,msg}/<senderId>，订阅 bbtalkie/<group>/+/+
 */
class Intercom(private val prefs: Prefs) {
    private val running = AtomicBoolean(false)
    private var mqtt: MqttClient? = null
    private var prefix = "bbtalkie/default/"
    private val phoneId = prefs.phoneId

    private val peerLock = Any()
    private val peers = HashMap<String, Long>()

    @Volatile private var talking = false
    @Volatile private var lastRxAt = 0L
    @Volatile private var lastTxAt = 0L

    // 单工（半双工）互斥窗口：
    //  - rxHoldUntil：最近一次接收远端音频后的一段时间内视为“接收/放音中”，期间不采集发送本端声音
    //  - txGuardUntil：松开 PTT 后的短暂保护期，期间丢弃对端可能因网络延迟迟到的音频包
    @Volatile private var rxHoldUntil = 0L
    @Volatile private var txGuardUntil = 0L

    companion object {
        private const val RX_BUSY_MS = 380L
        private const val TX_GUARD_MS = 200L
    }

    private var capThread: Thread? = null
    private var playThread: Thread? = null
    private val playQueue = ArrayBlockingQueue<ShortArray>(24)

    fun isRunning(): Boolean = running.get()
    fun isConnected(): Boolean = mqtt?.isConnected() == true

    fun start() {
        stop()
        val rawAddress = prefs.mqttHost.trim()
        // 兼容用户直接粘贴 mqtt(s)://host:port/ 形式的地址
        var host = rawAddress
        var useTls = prefs.mqttTls
        var useWs = prefs.mqttWs
        var port = prefs.mqttPort
        val schemeIdx = host.indexOf("://")
        if (schemeIdx >= 0) {
            val scheme = host.substring(0, schemeIdx).lowercase()
            when (scheme) {
                "wss" -> { useTls = true; useWs = true }
                "ws" -> { useTls = false; useWs = true }
                "mqtts", "ssl", "tls" -> { useTls = true; useWs = false }
                "mqtt", "tcp" -> { useTls = false; useWs = false }
            }
            host = host.substring(schemeIdx + 3)
        }
        if (useWs && useTls && port == 8883) port = 8084
        val slash = host.indexOf('/')
        if (slash >= 0) host = host.substring(0, slash)
        if (!host.startsWith("[") && host.count { it == ':' } == 1) {
            val idx = host.lastIndexOf(':')
            val embeddedPort = host.substring(idx + 1).toIntOrNull()
            if (embeddedPort != null && embeddedPort in 1..65535) {
                port = embeddedPort
                host = host.substring(0, idx)
            }
        }
        host = host.trim()
        if (host.isEmpty()) {
            AppState.ui { AppState.mqttStatus = "未配置 MQTT Broker 地址" }
            AppState.log("请先在「配网」页填写 MQTT Broker 地址")
            return
        }
        val group = prefs.group.trim().ifEmpty { "default" }
        prefix = "bbtalkie/$group/"
        port = port.coerceIn(1, 65535)
        running.set(true)
        synchronized(peerLock) { peers.clear() }
        AppState.ui {
            AppState.mqttActive = true
            AppState.mqttStatus = "连接中…"
        }

        startPlayback()

        val client = MqttClient(
            host = host,
            port = port,
            useTls = useTls,
            useWs = useWs,
            username = prefs.mqttUser,
            password = prefs.mqttPass,
            clientId = "bbtalkie-$phoneId",
            onState = { connected, detail ->
                AppState.ui {
                    AppState.mqttConnected = connected
                    AppState.mqttStatus = detail
                }
                AppState.log("MQTT: $detail")
                // 注意：不能在这里直接 publish（onState 在主线程回调会触发 NetworkOnMainThreadException），
                // 心跳由下方后台线程负责发送。
            },
            onMessage = { topic, payload -> handleMessage(topic, payload) }
        )
        client.subscribe(prefix + "+/+")
        mqtt = client
        client.start()

        Thread({
            var tick = 0
            while (running.get()) {
                val now = System.currentTimeMillis()
                if (client.isConnected() && (tick % 2 == 0)) publishPing()
                refreshPeerCount()
                val rx = now - lastRxAt < 350
                val tx = talking && now - lastTxAt < 350
                if (AppState.rxActive != rx || AppState.txActive != tx) {
                    AppState.ui {
                        AppState.rxActive = rx
                        AppState.txActive = tx
                    }
                }
                tick++
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "intercom-hb").apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        talking = false
        rxHoldUntil = 0L
        txGuardUntil = 0L
        mqtt?.stop()
        mqtt = null
        playQueue.clear()
        try {
            capThread?.interrupt()
        } catch (_: Exception) {
        }
        try {
            playThread?.interrupt()
        } catch (_: Exception) {
        }
        capThread = null
        playThread = null
        synchronized(peerLock) { peers.clear() }
        AppState.ui {
            AppState.mqttActive = false
            AppState.mqttConnected = false
            AppState.mqttStatus = "未连接"
            AppState.talking = false
            AppState.onlineNodes = 1
            AppState.rxActive = false
            AppState.txActive = false
        }
    }

    private fun publishPing() {
        mqtt?.publish(prefix + "ping/" + phoneId, "PING".toByteArray(Charsets.UTF_8))
    }

    private fun refreshPeerCount() {
        val now = System.currentTimeMillis()
        val count: Int
        synchronized(peerLock) {
            val it = peers.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value > 8000) it.remove()
            }
            count = 1 + peers.size
        }
        if (AppState.onlineNodes != count) {
            AppState.ui { AppState.onlineNodes = count }
        }
    }

    private fun handleMessage(topic: String, payload: ByteArray) {
        if (!topic.startsWith(prefix)) return
        val rest = topic.substring(prefix.length)
        val slash = rest.indexOf('/')
        if (slash <= 0) return
        val type = rest.substring(0, slash)
        val sender = rest.substring(slash + 1)
        if (sender.isEmpty() || sender == phoneId) return
        if (type != "ping" && type != "audio" && type != "cmd" && type != "msg") return

        synchronized(peerLock) { peers[sender] = System.currentTimeMillis() }

        when (type) {
            "audio" -> {
                // 单工：本端正在发话（或松手保护期）时不接收远端音频——直接丢弃，不解码、不播放、不刷新 rxActive
                if (talking || System.currentTimeMillis() < txGuardUntil) return
                // 固件 WSS 上行将最多 4 帧 ADPCM 合并为一条 publish，按 256B 逐帧拆包解码
                if (payload.size < Adpcm.BLOCK_BYTES) return
                if (AppState.muted) return
                for (off in 0..(payload.size - Adpcm.BLOCK_BYTES) step Adpcm.BLOCK_BYTES) {
                    val pcm = try {
                        Adpcm.decode(payload, off, Adpcm.BLOCK_BYTES)
                    } catch (e: Exception) {
                        AppState.log("ADPCM 解码失败: ${e.message}")
                        break
                    }
                    val now = System.currentTimeMillis()
                    lastRxAt = now
                    rxHoldUntil = now + RX_BUSY_MS
                    enqueuePcm(pcm)
                }
            }
            "cmd" -> AppState.log("收到命令事件 $sender: ${String(payload, Charsets.UTF_8)}")
            "msg" -> AppState.log("收到消息 $sender: ${String(payload, Charsets.UTF_8)}")
        }
    }

    // ==================== 播放 ====================

    private fun enqueuePcm(pcm: ShortArray) {
        if (!playQueue.offer(pcm)) {
            playQueue.poll()
            playQueue.offer(pcm)
        }
    }

    private fun startPlayback() {
        val minBuf = AudioTrack.getMinBufferSize(
            16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        playThread = Thread({
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(16000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, 8192))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: Exception) {
                AppState.log("播放器初始化失败: ${e.message}")
                null
            } ?: return@Thread

            try {
                track.play()
                var wasTalking = false
                while (running.get()) {
                    // 单工：本端发话期间不播放任何远端音频，并清掉 AudioTrack 内部已缓冲的残余声音
                    if (talking) {
                        if (!wasTalking) {
                            try {
                                track.pause()
                                track.flush()
                            } catch (_: Exception) {
                            }
                            wasTalking = true
                        }
                        playQueue.clear()
                        Thread.sleep(20)
                        continue
                    }
                    if (wasTalking) {
                        wasTalking = false
                        try {
                            track.play()
                        } catch (_: Exception) {
                        }
                    }
                    val pcm = try {
                        playQueue.poll(200, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue
                    if (talking || AppState.muted) continue
                    try {
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                        track.write(pcm, 0, pcm.size)
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                } catch (_: Exception) {
                }
                track.release()
            }
        }, "intercom-play").apply {
            isDaemon = true
            start()
        }
    }

    // ==================== 采集（按住说话） ====================

    /** 单工：是否正处于“接收/播放对方声音”期间（含 380ms 尾音窗口） */
    fun isRxBusy(): Boolean =
        System.currentTimeMillis() < rxHoldUntil || playQueue.isNotEmpty()

    /** 返回 true 表示已进入发话状态；false 表示被单工互斥或连接检查拒绝 */
    fun setTalking(on: Boolean): Boolean {
        if (on) {
            if (!running.get() || mqtt?.isConnected() != true) {
                AppState.log("请先连接 MQTT 再说话")
                return false
            }
            if (talking) return true
            if (isRxBusy()) {
                AppState.log("单工：正在接收对方音频，暂不发送（请对方说完后再按住说话）")
                return false
            }
            // 进入发话前先清掉播放队列中未播的远端残余
            playQueue.clear()
            talking = true
            AppState.ui { AppState.talking = true }
            startCapture()
            return true
        } else {
            if (!talking) return false
            talking = false
            txGuardUntil = System.currentTimeMillis() + TX_GUARD_MS
            AppState.ui { AppState.talking = false }
            return true
        }
    }

    private fun startCapture() {
        if (capThread?.isAlive == true) return
        capThread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(1010 * 2)
            val rec = try {
                @Suppress("MissingPermission")
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 1010 * 4)
                )
            } catch (e: Exception) {
                AppState.log("麦克风初始化失败: ${e.message}")
                talking = false
                AppState.ui { AppState.talking = false }
                return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                AppState.log("麦克风不可用（缺少录音权限？）")
                rec.release()
                talking = false
                AppState.ui { AppState.talking = false }
                return@Thread
            }
            try {
                rec.startRecording()
                val frame = ShortArray(Adpcm.BLOCK_SAMPLES)
                val out = ByteArray(Adpcm.BLOCK_BYTES)
                var fill = 0
                var encIdx = 0
                while (talking && running.get()) {
                    val n = rec.read(frame, fill, Adpcm.BLOCK_SAMPLES - fill)
                    if (n <= 0) {
                        Thread.sleep(5)
                        continue
                    }
                    fill += n
                    if (fill == Adpcm.BLOCK_SAMPLES) {
                        encIdx = Adpcm.encode(frame, encIdx, out)
                        if (!AppState.muted && System.currentTimeMillis() >= rxHoldUntil) {
                            if (mqtt?.publish(prefix + "audio/" + phoneId, out.copyOf()) == true) {
                                lastTxAt = System.currentTimeMillis()
                            }
                        }
                        fill = 0
                    }
                }
            } catch (e: Exception) {
                AppState.log("录音异常: ${e.message}")
            } finally {
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.release()
                if (talking) {
                    talking = false
                    AppState.ui { AppState.talking = false }
                }
            }
        }, "intercom-cap").apply {
            isDaemon = true
            start()
        }
    }
}
