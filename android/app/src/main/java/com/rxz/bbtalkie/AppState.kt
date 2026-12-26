package com.rxz.bbtalkie

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BleDevice(val name: String, val address: String, val rssi: Int, val device: android.bluetooth.BluetoothDevice)

object AppState {
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    var tab by mutableStateOf(0)

    // ---------- 配网表单（与 Prefs 同步） ----------
    var wifiSsid by mutableStateOf("")
    var wifiPass by mutableStateOf("")
    var mqttHost by mutableStateOf("")
    var mqttPort by mutableStateOf("8084")
    var mqttTls by mutableStateOf(true)
    var mqttWs by mutableStateOf(true)
    var espNow by mutableStateOf(false)
    var mqttUser by mutableStateOf("rxz")
    var mqttPass by mutableStateOf("123")
    var group by mutableStateOf("default")

    // ---------- BluFi ----------
    var scanning by mutableStateOf(false)
    var bleConnected by mutableStateOf(false)
    var bleReady by mutableStateOf(false)
    var bleTarget by mutableStateOf("")
    var bleStatus by mutableStateOf("未连接")
    var wifiStatus by mutableStateOf("")
    val bleDevices = mutableStateListOf<BleDevice>()

    // ---------- MQTT 对讲 ----------
    var mqttActive by mutableStateOf(false)
    var mqttConnected by mutableStateOf(false)
    var mqttStatus by mutableStateOf("未连接")
    var onlineNodes by mutableStateOf(1)
    var talking by mutableStateOf(false)
    var muted by mutableStateOf(false)
    var rxActive by mutableStateOf(false)
    var txActive by mutableStateOf(false)

    val logs = mutableStateListOf<String>()

    fun log(msg: String) {
        val line = fmt.format(Date()) + "  " + msg
        ui {
            logs.add(line)
            while (logs.size > 150) logs.removeAt(0)
        }
    }
}
