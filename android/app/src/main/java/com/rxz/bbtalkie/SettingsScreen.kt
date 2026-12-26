package com.rxz.bbtalkie

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设置页：传输方式、WiFi / MQTT 配置、蓝牙配网与日志。
 */
@Composable
fun SettingsScreen(
    prefs: Prefs,
    blufi: BlufiClient,
    hasBlePermissions: () -> Boolean,
    requestBlePermissions: () -> Unit,
    onBack: () -> Unit
) {
    var bleHint by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxSize()
            .background(MonoWhite)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 16.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = MonoBlack)
            }
            Text("设置", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MonoBlack)
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            SettingsSection("传输方式") {
                SwitchRow(
                    title = "ESP-NOW",
                    desc = if (AppState.espNow) "不经 WiFi / MQTT" else "经 WiFi + MQTT",
                    checked = AppState.espNow,
                    onCheckedChange = { AppState.espNow = it }
                )
            }

            // 打开 ESP-NOW 时隐藏 WiFi 与 MQTT 配置项
            if (!AppState.espNow) {
            SettingsSection("WiFi") {
                MonoField("SSID", AppState.wifiSsid) { AppState.wifiSsid = it }
                MonoField("密码", AppState.wifiPass, password = true) { AppState.wifiPass = it }
            }

            SettingsSection("MQTT") {
                MonoField("服务器地址", AppState.mqttHost) { AppState.mqttHost = it }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MonoField("端口", AppState.mqttPort, Modifier.weight(1f), number = true) {
                        AppState.mqttPort = it.filter { c -> c.isDigit() }
                    }
                    MonoField("分组（同组互通）", AppState.group, Modifier.weight(1f)) { AppState.group = it }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    MiniSwitch("TLS", AppState.mqttTls) { AppState.mqttTls = it }
                    MiniSwitch("WebSocket", AppState.mqttWs) { on ->
                        AppState.mqttWs = on
                        // 切换传输方式时自动切默认端口（WSS 8084 / MQTTS 8883）
                        if (on && AppState.mqttPort.trim() == "8883") AppState.mqttPort = "8084"
                        if (!on && AppState.mqttPort.trim() == "8084") AppState.mqttPort = "8883"
                    }
                }
                Text(
                    text = if (AppState.mqttWs) "WebSocket /mqtt，建议端口 8084" else "原生 TLS，建议端口 8883",
                    fontSize = 11.sp,
                    color = MonoGray
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MonoField("用户名", AppState.mqttUser, Modifier.weight(1f)) { AppState.mqttUser = it }
                    MonoField("密码", AppState.mqttPass, Modifier.weight(1f), password = true) { AppState.mqttPass = it }
                }
            }
            }

            SettingsSection("蓝牙配网") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (AppState.bleReady) MonoBlack else MonoGray)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(AppState.bleStatus, fontSize = 12.sp, color = MonoGray)
                }
                if (AppState.wifiStatus.isNotEmpty()) {
                    Text(AppState.wifiStatus, fontSize = 12.sp, color = MonoBlack)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MonoButton(
                        text = if (AppState.scanning) "扫描中…" else "扫描设备",
                        enabled = !AppState.scanning
                    ) {
                        persist(prefs)
                        when {
                            !AppState.espNow && AppState.mqttHost.isBlank() -> bleHint = "请先填写 MQTT 服务器地址"
                            !hasBlePermissions() -> requestBlePermissions()
                            else -> {
                                bleHint = ""
                                blufi.startScan()
                            }
                        }
                    }
                    MonoOutlineButton("停止", enabled = AppState.scanning) { blufi.stopScan() }
                    if (AppState.bleReady) {
                        MonoOutlineButton("重新下发") {
                            persist(prefs)
                            blufi.provision(AppState.wifiSsid.trim(), AppState.wifiPass, prefs.mqttJson(), AppState.espNow)
                        }
                    }
                }
                Text(
                    text = bleHint.ifEmpty { "设备说「配网模式」后扫描，点击设备下发配置。" },
                    fontSize = 11.sp,
                    color = MonoGray
                )
                AppState.bleDevices.forEach { dev ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MonoLight)
                            .clickable {
                                persist(prefs)
                                if (!hasBlePermissions()) {
                                    requestBlePermissions()
                                } else {
                                    AppState.ui { AppState.bleStatus = "正在连接 ${dev.address}…" }
                                    blufi.connect(dev.device)
                                }
                            }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(dev.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MonoBlack)
                            Text(dev.address, fontSize = 11.sp, color = MonoGray)
                        }
                        Text("${dev.rssi} dBm", fontSize = 11.sp, color = MonoGray)
                    }
                }
                if (AppState.bleDevices.isEmpty() && AppState.scanning) {
                    Text("正在搜索附近的设备…", fontSize = 12.sp, color = MonoGray)
                }
            }

            SettingsSection("日志") {
                LogPanel()
            }

            Text("手机 ID ${prefs.phoneId} · IMA-ADPCM 16kHz", fontSize = 11.sp, color = MonoGray)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MonoBlack)
        content()
    }
}

@Composable
private fun MonoField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    number: Boolean = false,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = MonoBlack,
            unfocusedTextColor = MonoBlack,
            focusedBorderColor = MonoBlack,
            unfocusedBorderColor = MonoLine,
            focusedLabelColor = MonoBlack,
            unfocusedLabelColor = MonoGray,
            cursorColor = MonoBlack,
            focusedContainerColor = MonoWhite,
            unfocusedContainerColor = MonoWhite
        )
    )
}

/** 标题 + 说明 + 开关 */
@Composable
private fun SwitchRow(title: String, desc: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MonoBlack)
            Text(desc, fontSize = 11.sp, color = MonoGray)
        }
        MonoSwitch(checked, onCheckedChange)
    }
}

/** 紧凑开关：文字在左，用于表单行内 */
@Composable
private fun MiniSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(label, fontSize = 12.sp, color = MonoGray)
        MonoSwitch(checked, onCheckedChange)
    }
}

@Composable
private fun MonoSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedThumbColor = MonoWhite,
            checkedTrackColor = MonoBlack,
            checkedBorderColor = MonoBlack,
            uncheckedThumbColor = MonoWhite,
            uncheckedTrackColor = MonoLight,
            uncheckedBorderColor = MonoGray
        )
    )
}

/** 主按钮：黑底白字 */
@Composable
private fun MonoButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MonoBlack,
            contentColor = MonoWhite,
            disabledContainerColor = MonoLight,
            disabledContentColor = MonoGray
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 14.sp)
    }
}

/** 次按钮：白底黑字描边 */
@Composable
private fun MonoOutlineButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MonoBlack,
            disabledContentColor = MonoGray
        ),
        border = BorderStroke(1.dp, if (enabled) MonoBlack else MonoLine),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 14.sp)
    }
}

@Composable
private fun LogPanel() {
    val scroll = rememberScrollState()
    LaunchedEffect(AppState.logs.size) {
        if (AppState.logs.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue)
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Text(
            text = "清空",
            fontSize = 12.sp,
            color = MonoBlack,
            modifier = Modifier
                .clickable { AppState.logs.clear() }
                .padding(4.dp)
        )
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 240.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MonoLight)
                .padding(12.dp)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (AppState.logs.isEmpty()) {
                Text("暂无日志", fontSize = 11.sp, color = MonoGray)
            }
            AppState.logs.takeLast(80).forEach { line ->
                Text(line, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace, color = MonoGray)
            }
        }
    }
}
