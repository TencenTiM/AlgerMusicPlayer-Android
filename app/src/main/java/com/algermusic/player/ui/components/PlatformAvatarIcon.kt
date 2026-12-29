package com.algermusic.player.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.algermusic.player.R

enum class OfficialMusicPlatform(@param:DrawableRes val iconRes: Int, val displayName: String, val accentColor: Color) {
    NETEASE(R.drawable.ic_platform_netease, "网易云音乐", Color(0xFFE60026)),
    QQ(R.drawable.ic_platform_qq, "QQ 音乐", Color(0xFF22C55E)),
    KUGOU(R.drawable.ic_platform_kugou, "酷狗音乐", Color(0xFF0C8BFF)),
    BILIBILI(R.drawable.ic_platform_bilibili, "B 站音频", Color(0xFFFB7299))
}

/**
 * 统一账号平台纯净官方图标组件（严格遵循规范）：
 * - 未登录：44dp 圆角矩形纯净官方图标
 * - 已登录：44dp 用户头像 + 右下角 17dp 官方小角标（带 1.5dp 背景色描边）
 */
@Composable
fun PlatformAccountAvatar(
    platform: OfficialMusicPlatform,
    isLoggedIn: Boolean,
    avatarUrl: String?,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    badgeSize: Dp = 17.dp,
    borderColor: Color = MaterialTheme.colorScheme.surfaceContainerLow
) {
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        if (isLoggedIn && !avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = avatarUrl,
                contentDescription = platform.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(12.dp))
                    .background(platform.accentColor.copy(alpha = 0.14f))
            )
            Image(
                painter = painterResource(platform.iconRes),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 2.dp, y = 2.dp)
                    .size(badgeSize)
                    .clip(CircleShape)
                    .border(1.5.dp, borderColor, CircleShape)
            )
        } else {
            Image(
                painter = painterResource(platform.iconRes),
                contentDescription = platform.displayName,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(12.dp))
            )
        }
    }
}
