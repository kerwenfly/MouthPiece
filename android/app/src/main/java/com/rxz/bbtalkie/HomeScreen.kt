package com.rxz.bbtalkie

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.PressGestureScope
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 主界面：只显示连接状态、在线设备数量、眼神动画和按住说话，其余功能在设置页。
 */
@Composable
fun HomeScreen(prefs: Prefs, intercom: Intercom, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    var hint by remember { mutableStateOf("") }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hint = if (granted) "" else "需要麦克风权限"
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val connected = AppState.mqttConnected
    val talking = AppState.talking

    // 连接状态变化后清掉旧提示
    LaunchedEffect(connected) { hint = "" }

    // 表情随对讲状态切换：说话 / 聆听 / 等待连接 / 待机
    val faceMood = when {
        talking -> FaceMood.SPEAKING
        AppState.rxActive -> FaceMood.LISTENING
        AppState.mqttActive && !connected -> FaceMood.WAITING
        else -> FaceMood.IDLE
    }
    val statusLine = when {
        hint.isNotEmpty() -> hint
        talking -> "正在发送（单工：暂不接收）"
        AppState.rxActive -> "正在接收（单工：请先听对方说完）"
        else -> ""
    }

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
                .padding(start = 20.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("传声筒", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = MonoBlack)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = "设置", tint = MonoBlack)
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            InfoTile(
                label = "连接",
                value = when {
                    connected -> "已连接"
                    AppState.mqttActive -> "连接中"
                    else -> "未连接"
                },
                indicator = connected,
                modifier = Modifier.weight(1f)
            )
            InfoTile(
                label = "在线设备",
                value = "${AppState.onlineNodes} 台",
                modifier = Modifier.weight(1f)
            )
        }

        FaceView(mood = faceMood, modifier = Modifier.fillMaxWidth().weight(1f))

        // 固定高度的一行提示，避免按钮上下跳动
        Text(
            text = statusLine,
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp),
            fontSize = 12.sp,
            color = MonoGray,
            textAlign = TextAlign.Center
        )

        // 两侧按钮各占一半剩余空间并居中，窄屏也不会与中间的对讲按钮挤压
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                PillButton(
                    text = if (AppState.mqttActive) "断开" else "连接",
                    filled = AppState.mqttActive,
                    onClick = {
                        persist(prefs)
                        when {
                            AppState.mqttActive -> intercom.stop()
                            AppState.mqttHost.isBlank() -> hint = "请先在设置中填写服务器地址"
                            else -> {
                                hint = ""
                                intercom.start()
                            }
                        }
                    }
                )
            }
            PttButton(
                talking = talking,
                enabled = connected,
                label = when {
                    AppState.muted -> "已静音"
                    AppState.rxActive -> "对方讲话中"
                    else -> "按住说话"
                },
                onPress = {
                    when {
                        !hasMicPermission() -> {
                            hint = "需要麦克风权限"
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        !connected -> hint = "请先连接"
                        AppState.rxActive -> hint = "对方讲话中，请等对方说完再按住说话"
                        else -> {
                            if (intercom.setTalking(true)) {
                                hint = ""
                                tryAwaitRelease()
                                intercom.setTalking(false)
                            } else {
                                hint = "对方讲话中，请等对方说完再按住说话"
                            }
                        }
                    }
                }
            )
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                PillButton(
                    text = if (AppState.muted) "已静音" else "静音",
                    filled = AppState.muted,
                    onClick = { AppState.muted = !AppState.muted }
                )
            }
        }
    }
}

/** 信息块：标题 + 数值；indicator 为 true 实心点、false 空心点、null 不显示 */
@Composable
private fun InfoTile(label: String, value: String, modifier: Modifier = Modifier, indicator: Boolean? = null) {
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MonoLight)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(label, fontSize = 12.sp, color = MonoGray)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (indicator != null) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .then(
                            if (indicator) Modifier.background(MonoBlack)
                            else Modifier.border(1.dp, MonoGray, CircleShape)
                        )
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(value, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MonoBlack)
        }
    }
}

/** 胶囊按钮：filled 为 true 时黑底白字，否则白底黑字描边 */
@Composable
private fun PillButton(text: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .width(76.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(if (filled) MonoBlack else MonoWhite)
            .border(1.dp, MonoBlack, RoundedCornerShape(22.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (filled) MonoWhite else MonoBlack)
    }
}

/** 按住说话：说话中黑底白字，未连接时灰显（按下会给出提示） */
@Composable
private fun PttButton(
    talking: Boolean,
    enabled: Boolean,
    label: String,
    onPress: suspend PressGestureScope.() -> Unit
) {
    val contentColor = when {
        talking -> MonoWhite
        enabled -> MonoBlack
        else -> MonoGray
    }
    Box(
        Modifier
            .size(148.dp)
            .clip(CircleShape)
            .background(
                when {
                    talking -> MonoBlack
                    enabled -> MonoWhite
                    else -> MonoLight
                }
            )
            .border(2.dp, if (enabled) MonoBlack else MonoLine, CircleShape)
            .pointerInput(enabled) { detectTapGestures(onPress = { onPress() }) },
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.Mic, contentDescription = null, tint = contentColor, modifier = Modifier.size(36.dp))
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (talking) "正在说话" else label,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = contentColor
            )
        }
    }
}

/** 表情状态：待机 / 等待连接 / 聆听 / 说话 */
private enum class FaceMood { IDLE, WAITING, LISTENING, SPEAKING }

/**
 * 眼神动画：黑色头部 + 白色眼睛，原生绘制（设备上 WebView 无法显示，改用 Canvas）。
 * 待机时眨眼并缓慢张望；等待连接时两眼打转；聆听时两眼合并；说话时纵向拉伸。
 */
@Composable
private fun FaceView(mood: FaceMood, modifier: Modifier = Modifier) {
    // 连续时间（秒）：眨眼、张望、打转、拉伸等周期动作都由它推导
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { time = (it - start) / 1_000_000_000f }
        }
    }
    // 状态参数平滑过渡
    val speaking by animateFloatAsState(if (mood == FaceMood.SPEAKING) 1f else 0f, tween(300), label = "speaking")
    val listening by animateFloatAsState(if (mood == FaceMood.LISTENING) 1f else 0f, tween(300), label = "listening")
    val waiting by animateFloatAsState(if (mood == FaceMood.WAITING) 1f else 0f, tween(300), label = "waiting")

    Canvas(modifier) {
        // 以 260 单位画布等比缩放并居中（头部 200，天线上方留白）
        val unit = min(size.width, size.height) / 260f
        translate((size.width - 260f * unit) / 2f, (size.height - 260f * unit) / 2f) {
            scale(unit, unit, Offset.Zero) {
                drawCircle(MonoBlack, radius = 13f, center = Offset(130f, 16f))
                drawRoundRect(
                    color = MonoBlack,
                    topLeft = Offset(30f, 30f),
                    size = Size(200f, 200f),
                    cornerRadius = CornerRadius(72f, 72f)
                )
                // 眨眼：约每 4 秒一次
                val blinkPhase = time % 4f
                val blink = if (blinkPhase < 0.14f) 1f - 0.9f * sin(PI.toFloat() * blinkPhase / 0.14f) else 1f
                val calm = (1f - listening) * (1f - waiting)
                val dx = calm * 9f * sin(time * 0.7f) + waiting * 12f * cos(time * 3.2f)
                val dy = calm * 5f * sin(time * 0.45f + 1f) + waiting * 12f * sin(time * 3.2f)
                val gap = 34f * (1f - listening)
                val rx = 27f + 5f * listening
                val ry = max(2f, (29f + 4f * listening + 9f * speaking * sin(time * 9f)) * blink)
                listOf(-1f, 1f).forEach { side ->
                    drawOval(
                        color = MonoWhite,
                        topLeft = Offset(130f + side * gap + dx - rx, 136f + dy - ry),
                        size = Size(rx * 2f, ry * 2f)
                    )
                }
            }
        }
    }
}
