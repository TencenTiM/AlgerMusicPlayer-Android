package com.algermusic.player.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.delay

enum class GlobalToastType {
    INFO,
    SUCCESS,
    ERROR,
    NETWORK_GUIDE
}

@Immutable
data class GlobalToastMessage(
    val id: Long = System.nanoTime(),
    val text: String,
    val type: GlobalToastType = GlobalToastType.INFO,
    val durationMs: Long = defaultDurationFor(text, type)
) {
    companion object {
        /**
         * 停留时长严格对齐跨端规范：
         * - 短确认提示：3.5s
         * - 长文案 / 登录 / 刷新 / 错误提示：4.2s
         * - 网络设置引导：6.0s
         */
        fun defaultDurationFor(text: String, type: GlobalToastType): Long {
            return when {
                type == GlobalToastType.NETWORK_GUIDE -> 6_000L
                type == GlobalToastType.ERROR -> 4_200L
                text.length >= 16 ||
                    text.contains("登录") ||
                    text.contains("刷新") ||
                    text.contains("失败") ||
                    text.contains("异常") ||
                    text.contains("同步") -> 4_200L
                else -> 3_500L
            }
        }
    }
}

class GlobalTopToastState {
    var current by mutableStateOf<GlobalToastMessage?>(null)
        private set

    fun show(
        text: String,
        type: GlobalToastType = inferType(text),
        durationMs: Long? = null
    ) {
        if (text.isBlank()) return
        current = GlobalToastMessage(
            text = text.trim(),
            type = type,
            durationMs = durationMs ?: GlobalToastMessage.defaultDurationFor(text, type)
        )
    }

    fun dismiss() {
        current = null
    }

    companion object {
        private fun inferType(text: String): GlobalToastType = when {
            text.contains("网络设置") || text.contains("代理") -> GlobalToastType.NETWORK_GUIDE
            text.contains("失败") || text.contains("出错") || text.contains("异常") || text.contains("不可用") || text.contains("错误") ->
                GlobalToastType.ERROR
            text.contains("成功") || text.contains("已保存") || text.contains("已复制") || text.contains("已收藏") || text.contains("已添加") || text.contains("已导出") || text.contains("已退出") ->
                GlobalToastType.SUCCESS
            else -> GlobalToastType.INFO
        }
    }
}

@Composable
fun rememberGlobalTopToastState(): GlobalTopToastState = remember { GlobalTopToastState() }

/**
 * 全局最顶层悬浮 Toast（通过非聚焦 Popup 挂载在 Window 顶层）：
 * - 绝不被账号管理、设置、登录弹窗或 BottomSheet 遮挡
 * - 外部区域完全点击穿透
 * - 支持点击或上滑立即关闭
 */
@Composable
fun GlobalTopToastHost(state: GlobalTopToastState) {
    val active = state.current
    val isDark = LocalIsDarkTheme.current

    LaunchedEffect(active?.id) {
        if (active != null) {
            delay(active.durationMs)
            if (state.current?.id == active.id) {
                state.dismiss()
            }
        }
    }

    if (active != null) {
        Popup(
            alignment = Alignment.TopCenter,
            properties = PopupProperties(
                focusable = false,
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                clippingEnabled = false
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                AnimatedVisibility(
                    visible = true,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 }
                ) {
                    val accent = when (active.type) {
                        GlobalToastType.SUCCESS -> EmeraldAccent
                        GlobalToastType.ERROR -> Color(0xFFEF4444)
                        GlobalToastType.NETWORK_GUIDE -> Color(0xFFF59E0B)
                        GlobalToastType.INFO -> MaterialTheme.colorScheme.primary
                    }
                    val icon = when (active.type) {
                        GlobalToastType.SUCCESS -> Icons.Filled.CheckCircle
                        GlobalToastType.ERROR -> Icons.Filled.ErrorOutline
                        else -> Icons.Filled.Info
                    }
                    val bgColor = if (isDark) Color(0xF21A1F29) else Color(0xF7FFFFFF)
                    val borderColor = accent.copy(alpha = if (isDark) 0.45f else 0.35f)
                    val textColor = if (isDark) Color(0xFFF1F5F9) else Color(0xFF0F172A)

                    Row(
                        modifier = Modifier
                            .widthIn(min = 120.dp, max = 380.dp)
                            .shadow(10.dp, RoundedCornerShape(22.dp), ambientColor = Color.Black.copy(alpha = 0.22f))
                            .clip(RoundedCornerShape(22.dp))
                            .background(bgColor)
                            .border(0.8.dp, borderColor, RoundedCornerShape(22.dp))
                            .clickable { state.dismiss() }
                            .pointerInput(active.id) {
                                detectVerticalDragGestures { _, dragAmount ->
                                    if (dragAmount < -18f) {
                                        state.dismiss()
                                    }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = active.text,
                            color = textColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
