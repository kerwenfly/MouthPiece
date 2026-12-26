package com.rxz.bbtalkie

import android.content.Context
import java.util.UUID

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("bbtalkie", Context.MODE_PRIVATE)

    var wifiSsid: String
        get() = sp.getString("wifi_ssid", "") ?: ""
        set(v) = sp.edit().putString("wifi_ssid", v).apply()

    var wifiPass: String
        get() = sp.getString("wifi_pass", "") ?: ""
        set(v) = sp.edit().putString("wifi_pass", v).apply()

    var mqttHost: String
        get() = sp.getString("mqtt_host", "") ?: ""
        set(v) = sp.edit().putString("mqtt_host", v).apply()

    var mqttPort: Int
        get() = sp.getInt("mqtt_port", 8084)
        set(v) = sp.edit().putInt("mqtt_port", v).apply()

    var mqttTls: Boolean
        get() = sp.getBoolean("mqtt_tls", true)
        set(v) = sp.edit().putBoolean("mqtt_tls", v).apply()

    /** true = 设备走 ESP-NOW（不经 WiFi/MQTT），false = MQTT(WSS 8084；无 WiFi 自动回退 ESP-NOW) */
    var espNow: Boolean
        get() = sp.getBoolean("esp_now", false)
        set(v) = sp.edit().putBoolean("esp_now", v).apply()

    /** true = MQTT over WebSocket（8084/wss），false = 原生 MQTT/TLS（8883） */
    var mqttWs: Boolean
        get() = sp.getBoolean("mqtt_ws", true)
        set(v) = sp.edit().putBoolean("mqtt_ws", v).apply()

    var mqttUser: String
        get() = sp.getString("mqtt_user", "rxz") ?: "rxz"
        set(v) = sp.edit().putString("mqtt_user", v).apply()

    var mqttPass: String
        get() = sp.getString("mqtt_pass", "123") ?: "123"
        set(v) = sp.edit().putString("mqtt_pass", v).apply()

    var group: String
        get() = sp.getString("group", "default") ?: "default"
        set(v) = sp.edit().putString("group", v).apply()

    val phoneId: String
        get() {
            var id = sp.getString("phone_id", null)
            if (id.isNullOrEmpty()) {
                id = "phone-" + UUID.randomUUID().toString().replace("-", "").take(8)
                sp.edit().putString("phone_id", id).apply()
            }
            return id
        }

    /** 发给设备 BluFi 自定义数据的 MQTT 配置 JSON */
    fun mqttJson(): String {
        val o = org.json.JSONObject()
        o.put("host", mqttHost.trim())
        o.put("port", mqttPort)
        o.put("tls", mqttTls)
        o.put("ws", mqttWs)
        o.put("transport", if (espNow) "espnow" else "mqtt")
        o.put("user", mqttUser)
        o.put("pass", mqttPass)
        o.put("group", group.trim().ifEmpty { "default" })
        return o.toString()
    }
}
