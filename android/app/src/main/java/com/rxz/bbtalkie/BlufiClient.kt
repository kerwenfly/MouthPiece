package com.rxz.bbtalkie

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * ESP-BlueFi BLE 客户端（明文安全模式 0，不启用 DH/AES 协商）。
 *
 * 帧格式：type | frame_ctrl | seq | len | data
 *   type = (subtype << 2) | frame_type   (frame_type: 0=control, 1=data)
 */
class BlufiClient(private val context: Context) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000ffff-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val FRAME_CTRL = 0x00
        private const val FRAME_DATA = 0x01
        private const val CTRL_SET_SEC_MODE = 0x01
        private const val CTRL_SET_WIFI_OPMODE = 0x02
        private const val CTRL_CONN_TO_AP = 0x03
        private const val DATA_STA_SSID = 0x02
        private const val DATA_STA_PASSWD = 0x03
        private const val DATA_WIFI_STATUS = 0x0F
        private const val DATA_ERROR_INFO = 0x12
        private const val DATA_CUSTOM = 0x13
    }

    private val handler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private val found = LinkedHashMap<String, BleDevice>()
    private var scanTimeout: Runnable? = null

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var seq = 0
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false
    private var writeRetries = 0
    private var linkReady = false
    private val rxBuf = ByteArrayOutputStream()

    // ESP -> 手机方向的分片重组
    private var rxAggBuf: ByteArrayOutputStream? = null
    private var rxAggTotal = 0
    private var rxAggType = 0

    /** 是否已连接并完成通知订阅 */
    var isReady: Boolean = false
        private set

    // ==================== 扫描 ====================

    @SuppressLint("MissingPermission")
    fun startScan() {
        try {
            val ad = adapter
            if (ad == null) {
                AppState.log("本机不支持蓝牙 BLE")
                return
            }
            if (!ad.isEnabled) {
                AppState.log("蓝牙未开启，请先打开蓝牙后重试")
                return
            }
            if (scanning) return
            val sc = ad.bluetoothLeScanner
            if (sc == null) {
                AppState.log("获取 BLE 扫描器失败")
                return
            }
            scanner = sc
            found.clear()
            AppState.ui {
                AppState.bleDevices.clear()
                AppState.scanning = true
            }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            sc.startScan(emptyList(), settings, scanCallback)
            scanning = true
            AppState.log("开始扫描 BluFi 设备…")
            scanTimeout?.let { handler.removeCallbacks(it) }
            val timeout = Runnable { stopScan() }
            scanTimeout = timeout
            handler.postDelayed(timeout, 12000)
        } catch (e: SecurityException) {
            scanning = false
            AppState.ui { AppState.scanning = false }
            AppState.log("缺少蓝牙扫描权限（请允许「附近设备」权限后重试）: ${e.message}")
        } catch (e: Throwable) {
            scanning = false
            AppState.ui { AppState.scanning = false }
            AppState.log("扫描启动失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Throwable) {
            AppState.log("停止扫描异常: ${e.javaClass.simpleName}: ${e.message}")
        }
        scanTimeout?.let { handler.removeCallbacks(it) }
        AppState.ui { AppState.scanning = false }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                val dev = result.device ?: return
                val name = try {
                    result.scanRecord?.deviceName ?: dev.name ?: ""
                } catch (_: SecurityException) {
                    ""
                }
                val hasService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(SERVICE_UUID)) == true
                val isBlufiName = name.contains("BLUFI", ignoreCase = true) || name.contains("bbtalkie", ignoreCase = true)
                if (!hasService && !isBlufiName) return
                val key = dev.address
                val shownName = when {
                    name.isNotEmpty() -> name
                    hasService -> "BLUFI_DEVICE"
                    else -> "BLE 设备"
                }
                val item = BleDevice(shownName, key, result.rssi, dev)
                found[key] = item
                AppState.ui {
                    val idx = AppState.bleDevices.indexOfFirst { it.address == key }
                    if (idx >= 0) AppState.bleDevices[idx] = item else AppState.bleDevices.add(item)
                }
            } catch (e: SecurityException) {
                AppState.log("扫描回调权限异常: ${e.message}")
            } catch (e: Throwable) {
                AppState.log("扫描回调异常: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            AppState.ui { AppState.scanning = false }
            AppState.log("BLE 扫描失败 code=$errorCode")
        }
    }

    // ==================== 连接 ====================

    @SuppressLint("MissingPermission")
    fun connect(dev: BluetoothDevice) {
        try {
            stopScan()
            disconnect()
            AppState.ui {
                AppState.bleConnected = false
                AppState.bleReady = false
                AppState.bleStatus = "正在连接 ${dev.address}…"
                AppState.wifiStatus = ""
            }
            AppState.bleTarget = dev.address
            gatt = dev.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) AppState.log("connectGatt 返回 null")
        } catch (e: SecurityException) {
            AppState.log("缺少蓝牙连接权限: ${e.message}")
        } catch (e: Throwable) {
            AppState.log("蓝牙连接失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        isReady = false
        linkReady = false
        writing = false
        writeRetries = 0
        writeQueue.clear()
        rxBuf.reset()
        rxAggBuf = null
        rxAggTotal = 0
        mtu = 23
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
        writeChar = null
        notifyChar = null
        AppState.ui {
            AppState.bleConnected = false
            AppState.bleReady = false
            AppState.bleStatus = "未连接"
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    AppState.ui {
                        AppState.bleConnected = true
                        AppState.bleStatus = "已连接，协商 MTU…"
                    }
                    val mtuOk = try {
                        g.requestMtu(517)
                    } catch (_: SecurityException) {
                        false
                    }
                    if (!mtuOk) {
                        try {
                            g.discoverServices()
                        } catch (_: SecurityException) {
                        }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasReady = isReady
                    isReady = false
                    linkReady = false
                    AppState.ui {
                        AppState.bleConnected = false
                        AppState.bleReady = false
                        if (AppState.wifiStatus.startsWith("成功")) {
                            AppState.bleStatus = "配网完成，设备已断开蓝牙"
                        } else {
                            AppState.bleStatus = "蓝牙连接已断开"
                        }
                    }
                    AppState.log("BLE 断开 status=$status" + if (wasReady) "" else "")
                    try {
                        g.close()
                    } catch (_: Exception) {
                    }
                    if (gatt === g) gatt = null
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newMtu >= 23) mtu = newMtu
            AppState.log("MTU=$mtu（协商值 $newMtu, status=$status），发现服务…")
            try {
                g.discoverServices()
            } catch (_: SecurityException) {
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppState.log("服务发现失败 status=$status")
                return
            }
            val svc = g.getService(SERVICE_UUID)
            if (svc == null) {
                AppState.log("未找到 BluFi 服务 0xFFFF")
                return
            }
            val wc = svc.getCharacteristic(WRITE_UUID)
            val nc = svc.getCharacteristic(NOTIFY_UUID)
            writeChar = wc
            notifyChar = nc
            if (wc == null || nc == null) {
                AppState.log("未找到 BluFi 特征 0xFF01/0xFF02")
                return
            }
            try {
                g.setCharacteristicNotification(nc, true)
                val cccd = nc.getDescriptor(CCCD_UUID)
                if (cccd == null) {
                    AppState.log("未找到 CCCD 描述符")
                    return
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            } catch (e: SecurityException) {
                AppState.log("订阅通知失败: ${e.message}")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CCCD_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppState.log("CCCD 写入失败 status=$status")
                return
            }
            isReady = true
            linkReady = true
            seq = 0
            writeRetries = 0
            rxBuf.reset()
            rxAggBuf = null
            rxAggTotal = 0
            AppState.ui {
                AppState.bleReady = true
                AppState.bleStatus = "蓝牙已就绪，开始下发配置…"
            }
            AppState.log("BluFi 通道就绪")
            onReady?.invoke()
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writing = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppState.log("写特征失败 status=$status")
            }
            handler.postDelayed({ pumpWrite() }, 10)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotify(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotify(value)
        }
    }

    // ==================== 发送帧 ====================

    private fun enqueue(frame: ByteArray) {
        writeQueue.add(frame)
        pumpWrite()
    }

    @SuppressLint("MissingPermission")
    private fun pumpWrite() {
        if (writing) return
        val g = gatt ?: return
        val ch = writeChar ?: return
        if (!linkReady) return
        val frame = writeQueue.removeFirstOrNull() ?: return
        writing = true
        try {
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                ch.value = frame
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            if (!ok) {
                writing = false
                if (writeRetries < 3) {
                    writeRetries++
                    writeQueue.addFirst(frame)
                    AppState.log("写特征忙，重试($writeRetries) len=${frame.size}")
                    handler.postDelayed({ pumpWrite() }, 60)
                } else {
                    writeRetries = 0
                    AppState.log("写特征失败（已丢弃 len=${frame.size}）")
                    handler.postDelayed({ pumpWrite() }, 20)
                }
            } else {
                writeRetries = 0
            }
        } catch (e: Throwable) {
            writing = false
            AppState.log("写 BluFi 帧异常: ${e.javaClass.simpleName}: ${e.message}")
            handler.postDelayed({ pumpWrite() }, 40)
        }
    }

    /** 组装单条 BluFi 帧（调用方保证 data 放得进一个 ATT 包） */
    private fun buildRawFrame(typeByte: Int, fc: Int, data: ByteArray): ByteArray {
        val arr = ByteArray(4 + data.size)
        arr[0] = typeByte.toByte()               // type = (subtype << 2) | frame_type
        arr[1] = fc.toByte()                     // 0x10=分片；手机->ESP 无加密/无校验
        arr[2] = (seq++ and 0xFF).toByte()
        arr[3] = data.size.coerceAtMost(255).toByte()
        System.arraycopy(data, 0, arr, 4, data.size)
        return arr
    }

    /** 当前连接可写的单帧最大 ATT 载荷（MTU-3） */
    private fun maxAttPayload(): Int = (mtu.coerceAtLeast(23) - 3).coerceAtLeast(20)

    /**
     * BluFi 分片：超过单帧上限（默认 MTU 23 时仅 20 字节）的数据拆成多帧。
     * 非末帧：fc=0x10(FRAG)，data=[总长 u16 LE][最多 chunk 字节]
     * 末帧  ：fc=0x00，data=[剩余字节]（无总长前缀）
     * ESP 端 btc_blufi_recv_handler 按同样规则重组。
     */
    private fun buildFrames(typeByte: Int, data: ByteArray): List<ByteArray> {
        val maxFrame = maxAttPayload()
        if (4 + data.size <= maxFrame) {
            return listOf(buildRawFrame(typeByte, 0x00, data))
        }
        val chunk = (maxFrame - 6).coerceIn(1, 12) // 4B 头 + 2B 总长 + chunk
        val out = ArrayList<ByteArray>()
        val total = data.size
        var offset = 0
        while (total - offset > chunk) {
            val payload = ByteArray(2 + chunk)
            payload[0] = (total and 0xFF).toByte()
            payload[1] = ((total ushr 8) and 0xFF).toByte()
            System.arraycopy(data, offset, payload, 2, chunk)
            out.add(buildRawFrame(typeByte, 0x10, payload))
            offset += chunk
        }
        out.add(buildRawFrame(typeByte, 0x00, data.copyOfRange(offset, total)))
        return out
    }

    private fun enqueueCtrl(subtype: Int, data: ByteArray) {
        buildFrames((subtype shl 2) or FRAME_CTRL, data).forEach { enqueue(it) }
    }

    private fun enqueueData(subtype: Int, data: ByteArray) {
        buildFrames((subtype shl 2) or FRAME_DATA, data).forEach { enqueue(it) }
    }

    /**
     * 按 BluFi 标准流程下发配置。
     * espNow=true：只下发 JSON（transport=espnow），设备直接切 ESP-NOW，不发 WiFi 账号/连接 AP；
     * espNow=false：JSON(transport=mqtt) + WiFi 账号密码 + 连接 AP。
     */
    fun provision(ssid: String, password: String, mqttJson: String, espNow: Boolean = false) {
        if (!linkReady) {
            AppState.log("BluFi 尚未就绪")
            return
        }
        seq = 0
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
        val passBytes = password.toByteArray(Charsets.UTF_8)
        val jsonBytes = mqttJson.toByteArray(Charsets.UTF_8)
        if (!espNow && (ssidBytes.isEmpty() || ssidBytes.size > 32)) {
            AppState.log("WiFi SSID 长度不合法")
            return
        }
        if (!espNow && passBytes.size > 64) {
            AppState.log("WiFi 密码过长")
            return
        }
        if (jsonBytes.size > 240) {
            AppState.log("配置 JSON 过长")
            return
        }
        AppState.log("下发蓝牙配网配置（${if (espNow) "ESP-NOW" else "MQTT"}）…（MTU=$mtu，单帧上限=${maxAttPayload()}B）")
        enqueueCtrl(CTRL_SET_SEC_MODE, byteArrayOf(0x00))          // 安全模式 0：无校验/无加密
        enqueueData(DATA_CUSTOM, jsonBytes)                         // 自动分片
        if (!espNow) {
            enqueueCtrl(CTRL_SET_WIFI_OPMODE, byteArrayOf(0x01))   // STA
            enqueueData(DATA_STA_SSID, ssidBytes)
            enqueueData(DATA_STA_PASSWD, passBytes)
            enqueueCtrl(CTRL_CONN_TO_AP, ByteArray(0))
            AppState.ui { AppState.wifiStatus = "已下发，等待设备连接 WiFi…" }
        } else {
            AppState.ui { AppState.wifiStatus = "已下发 ESP-NOW 配置，等待设备确认…" }
        }
    }

    // ==================== 接收帧 ====================

    private fun handleNotify(value: ByteArray) {
        rxBuf.write(value)
        val buf = rxBuf.toByteArray()
        var off = 0
        while (buf.size - off >= 4) {
            val typeByte = buf[off].toInt() and 0xFF
            val fc = buf[off + 1].toInt() and 0xFF
            val dataLen = buf[off + 3].toInt() and 0xFF
            val hasCheck = (fc and 0x02) != 0
            val total = 4 + dataLen + if (hasCheck) 2 else 0
            if (buf.size - off < total) break
            val data = buf.copyOfRange(off + 4, off + 4 + dataLen)
            off += total
            processFrame(typeByte, fc, data)
        }
        rxBuf.reset()
        if (off < buf.size) rxBuf.write(buf, off, buf.size - off)
    }

    /** ESP -> 手机：处理分片重组后派发 */
    private fun processFrame(typeByte: Int, fc: Int, data: ByteArray) {
        val isFrag = (fc and 0x10) != 0
        if (isFrag) {
            if (rxAggBuf == null) {
                if (data.size < 2) return
                rxAggTotal = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                rxAggBuf = ByteArrayOutputStream(maxOf(rxAggTotal, 32))
                rxAggType = typeByte
            }
            val agg = rxAggBuf ?: return
            if (data.size > 2) agg.write(data, 2, data.size - 2)
            if (agg.size() >= rxAggTotal) finishAgg()
        } else if (rxAggBuf != null) {
            rxAggBuf?.write(data)
            finishAgg()
        } else {
            handleFrame(typeByte and 0x03, (typeByte ushr 2) and 0x3F, data)
        }
    }

    private fun finishAgg() {
        val agg = rxAggBuf ?: return
        val bytes = agg.toByteArray()
        val t = rxAggType
        rxAggBuf = null
        rxAggTotal = 0
        handleFrame(t and 0x03, (t ushr 2) and 0x3F, bytes)
    }

    private fun wifiReasonText(reason: Int): String = when (reason) {
        2, 15, 204 -> "密码错误或握手超时（也可能信号太弱）"
        4 -> "关联超时"
        8 -> "关联超时（信号弱）"
        201 -> "找不到该 WiFi（ESP32 仅支持 2.4GHz，不支持 5GHz）"
        202 -> "认证失败（密码错误）"
        203 -> "关联失败（路由器拒绝或信号弱）"
        205 -> "连接失败"
        210 -> "网络信号弱/不稳定"
        else -> "WiFi 错误码 $reason"
    }

    private fun handleFrame(frameType: Int, subtype: Int, data: ByteArray) {
        if (frameType == FRAME_CTRL) {
            return
        }
        when (subtype) {
            DATA_WIFI_STATUS -> {
                if (data.size < 2) return
                val opmode = data[0].toInt() and 0xFF
                val state = data[1].toInt() and 0xFF
                // state 后为 TLV：[subtype][len][value...]
                var reason = -1
                var rssi = 0
                var ssid = ""
                var i = 3
                while (i + 1 < data.size) {
                    val t = data[i].toInt() and 0xFF
                    val l = data[i + 1].toInt() and 0xFF
                    if (i + 2 + l > data.size) break
                    val v = data.copyOfRange(i + 2, i + 2 + l)
                    when (t) {
                        0x02 -> ssid = String(v, Charsets.UTF_8)
                        0x15 -> if (v.isNotEmpty()) reason = v[0].toInt() and 0xFF
                        0x16 -> if (v.isNotEmpty()) rssi = v[0].toInt()
                    }
                    i += 2 + l
                }
                val detail = when (state) {
                    0 -> "成功连接 WiFi" + if (ssid.isNotEmpty()) "（$ssid）" else ""
                    1 -> "WiFi 连接失败" + (if (reason >= 0) "：${wifiReasonText(reason)}" else "")
                    2 -> "正在连接 WiFi…"
                    3 -> "已连接但未获取到 IP"
                    else -> "状态 $state"
                }
                AppState.ui {
                    AppState.wifiStatus = if (state == 0) "成功：$detail" else detail
                    AppState.bleStatus = detail
                }
                AppState.log("BluFi WiFi 状态 opmode=$opmode state=$state reason=$reason rssi=$rssi: $detail")
            }
            DATA_CUSTOM -> {
                val text = String(data, Charsets.UTF_8)
                AppState.log("设备确认配置: $text")
                if (text.contains("\"ok\":true") && AppState.espNow) {
                    AppState.ui {
                        AppState.wifiStatus = "成功：已切换为 ESP-NOW"
                        AppState.bleStatus = "已切换为 ESP-NOW，设备即将断开蓝牙"
                    }
                }
            }
            DATA_ERROR_INFO -> {
                val code = if (data.isNotEmpty()) data[0].toInt() and 0xFF else -1
                AppState.log("设备上报 BluFi 错误 code=$code")
            }
            else -> {
                AppState.log("收到 BluFi 数据帧 subtype=0x${subtype.toString(16)} len=${data.size}")
            }
        }
    }

    var onReady: (() -> Unit)? = null

    fun release() {
        stopScan()
        disconnect()
    }
}
