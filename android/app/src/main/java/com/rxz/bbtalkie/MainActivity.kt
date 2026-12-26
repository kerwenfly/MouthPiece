package com.rxz.bbtalkie

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

// 黑白配色：全应用只用黑、白、灰
val MonoBlack = Color(0xFF000000)
val MonoWhite = Color(0xFFFFFFFF)
val MonoGray = Color(0xFF8C8C8C)   // 次要文字
val MonoLight = Color(0xFFF2F2F2)  // 卡片 / 输入区底色
val MonoLine = Color(0xFFDDDDDD)   // 描边 / 分隔线

private val MonoColors = lightColorScheme(
    primary = MonoBlack,
    onPrimary = MonoWhite,
    secondary = MonoBlack,
    onSecondary = MonoWhite,
    background = MonoWhite,
    onBackground = MonoBlack,
    surface = MonoWhite,
    onSurface = MonoBlack,
    surfaceVariant = MonoLight,
    onSurfaceVariant = MonoGray,
    outline = MonoLine,
    error = MonoBlack
)

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var blufi: BlufiClient
    private lateinit var intercom: Intercom

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        blufi = BlufiClient(this)
        intercom = Intercom(prefs)
        loadPrefs()
        blufi.onReady = {
            blufi.provision(AppState.wifiSsid.trim(), AppState.wifiPass, prefs.mqttJson(), AppState.espNow)
        }
        // 白底界面：系统栏透明并使用深色图标，窗口底色也设为白色避免启动闪黑
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.WHITE, AndroidColor.WHITE),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.WHITE, AndroidColor.WHITE)
        )
        window.setBackgroundDrawable(ColorDrawable(AndroidColor.WHITE))
        setContent {
            MaterialTheme(colorScheme = MonoColors) {
                AppRoot(prefs, blufi, intercom)
            }
        }
    }

    private fun loadPrefs() {
        AppState.wifiSsid = prefs.wifiSsid
        AppState.wifiPass = prefs.wifiPass
        AppState.mqttHost = prefs.mqttHost
        AppState.mqttPort = prefs.mqttPort.toString()
        AppState.mqttTls = prefs.mqttTls
        AppState.mqttWs = prefs.mqttWs
        AppState.espNow = prefs.espNow
        AppState.mqttUser = prefs.mqttUser
        AppState.mqttPass = prefs.mqttPass
        AppState.group = prefs.group
    }

    override fun onDestroy() {
        intercom.stop()
        blufi.release()
        super.onDestroy()
    }
}

internal fun persist(prefs: Prefs) {
    prefs.wifiSsid = AppState.wifiSsid
    prefs.wifiPass = AppState.wifiPass
    prefs.mqttHost = AppState.mqttHost.trim()
    prefs.mqttPort = AppState.mqttPort.toIntOrNull()?.coerceIn(1, 65535) ?: 8084
    prefs.mqttTls = AppState.mqttTls
    prefs.mqttWs = AppState.mqttWs
    prefs.espNow = AppState.espNow
    prefs.mqttUser = AppState.mqttUser
    prefs.mqttPass = AppState.mqttPass
    prefs.group = AppState.group.trim().ifEmpty { "default" }
}

/** 页面切换：主界面 ↔ 设置页（设置页由主界面右上角按钮进入） */
@Composable
private fun AppRoot(prefs: Prefs, blufi: BlufiClient, intercom: Intercom) {
    val context = LocalContext.current
    var showSettings by remember { mutableStateOf(false) }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { !it }.keys
        if (denied.isNotEmpty()) AppState.log("未授权: ${denied.joinToString()}")
    }

    fun hasBlePermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    fun requestBlePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            blePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            )
        } else {
            blePermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }

    DisposableEffect(Unit) {
        onDispose { persist(prefs) }
    }

    if (showSettings) {
        BackHandler { showSettings = false }
        SettingsScreen(
            prefs = prefs,
            blufi = blufi,
            hasBlePermissions = ::hasBlePermissions,
            requestBlePermissions = ::requestBlePermissions,
            onBack = { showSettings = false }
        )
    } else {
        HomeScreen(
            prefs = prefs,
            intercom = intercom,
            onOpenSettings = { showSettings = true }
        )
    }
}
