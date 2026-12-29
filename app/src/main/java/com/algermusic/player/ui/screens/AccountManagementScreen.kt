package com.algermusic.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.model.AppSettings
import com.algermusic.player.ui.components.AlgerTopBar
import com.algermusic.player.ui.components.KugouLoginDialog
import com.algermusic.player.ui.components.OfficialMusicPlatform
import com.algermusic.player.ui.components.PlatformAccountAvatar
import com.algermusic.player.ui.theme.CyanPlayHighlight
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.viewmodel.AuthUiState
import com.algermusic.player.ui.viewmodel.BilibiliUiState
import com.algermusic.player.ui.viewmodel.KugouZoneUiState
import com.algermusic.player.ui.viewmodel.QqMusicUiState
import com.kyant.shapes.RoundedRectangle

private enum class AccountLogoutTarget(val label: String) {
    NETEASE("网易云音乐"),
    QQ("QQ 音乐"),
    KUGOU("酷狗音乐"),
    BILIBILI("B 站音频"),
    ALL("全部音乐平台")
}

@Composable
fun AccountManagementScreen(
    settings: AppSettings,
    authState: AuthUiState,
    qqState: QqMusicUiState,
    kugouState: KugouZoneUiState,
    bilibiliState: BilibiliUiState,
    onBack: () -> Unit,
    onOpenNeteaseLogin: () -> Unit,
    onRefreshNetease: () -> Unit,
    onLogoutNetease: () -> Unit,
    onOpenQqZoneOrLogin: () -> Unit,
    onOpenQqQuickLogin: () -> Unit,
    onLogoutQq: () -> Unit,
    onStartKugouQr: () -> Unit,
    onCancelKugouQr: () -> Unit,
    onSendKugouSms: (String, (Boolean, String) -> Unit) -> Unit,
    onLoginKugouSms: (String, String, String?, (Boolean, String) -> Unit) -> Unit,
    onLoginKugouManual: (String, (Boolean, String) -> Unit) -> Unit,
    onClearKugouMultiAccounts: () -> Unit,
    onRefreshKugou: () -> Unit,
    onLogoutKugou: () -> Unit,
    onSaveBilibiliCookie: (String) -> Unit,
    onLogoutBilibili: () -> Unit,
    onOpenNasMusic: () -> Unit,
    onOpenWebDavSync: () -> Unit,
    onLogoutAllMusicPlatforms: () -> Unit,
    onShowToast: (String) -> Unit
) {
    var showKugouLoginDialog by remember { mutableStateOf(false) }
    var showBiliCookieDialog by remember { mutableStateOf(false) }
    var biliCookieDraft by remember(settings.bilibiliCookie) { mutableStateOf(settings.bilibiliCookie) }
    var pendingLogoutTarget by remember { mutableStateOf<AccountLogoutTarget?>(null) }

    val neteaseLoggedIn = authState.userProfile != null || settings.neteaseCookie.isNotBlank()
    val qqLoggedIn = qqState.profile != null || settings.qqMusicCookie.isNotBlank() || settings.qqMusicUin.isNotBlank()
    val kugouLoggedIn = kugouState.profile != null || (settings.kugouToken.isNotBlank() && settings.kugouUserId.isNotBlank())
    val biliLoggedIn = bilibiliState.isLoggedIn || settings.bilibiliCookie.isNotBlank()
    val anyMusicLoggedIn = neteaseLoggedIn || qqLoggedIn || kugouLoggedIn || biliLoggedIn

    val activeNasName = settings.nasServers.firstOrNull { it.id == settings.activeNasServerId }?.name
        ?: settings.nasServers.firstOrNull()?.name
    val webDavConfigured = settings.webDavSyncConfig.serverUrl.isNotBlank()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
    ) {
        AlgerTopBar(
            title = "账号管理",
            onBack = onBack
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "section_music") {
                Text(
                    text = "音乐平台账号",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                )
            }

            // 1. 网易云音乐
            item(key = "acc_netease") {
                val prof = authState.userProfile
                PlatformAccountCard(
                    platform = OfficialMusicPlatform.NETEASE,
                    isLoggedIn = neteaseLoggedIn,
                    avatarUrl = prof?.avatarUrl,
                    title = if (neteaseLoggedIn) (prof?.nickname?.ifBlank { "网易云已登录" } ?: "网易云已登录") else "网易云音乐",
                    subtitle = if (neteaseLoggedIn) {
                        val vip = if ((prof?.vipType ?: 0) > 0) "黑胶 VIP" else "普通账号"
                        "$vip · 歌单 ${authState.userPlaylists.size} 个"
                    } else {
                        "扫码 / 短信 / Cookie 登录，同步每日推荐与个人歌单"
                    },
                    badgeText = if ((prof?.vipType ?: 0) > 0) "VIP" else null,
                    isRefreshing = authState.isLoggingIn,
                    onPrimaryAction = {
                        if (neteaseLoggedIn) onRefreshNetease() else onOpenNeteaseLogin()
                    },
                    primaryActionLabel = if (neteaseLoggedIn) "刷新" else "去登录",
                    onSecondaryAction = if (neteaseLoggedIn) ({ pendingLogoutTarget = AccountLogoutTarget.NETEASE }) else null,
                    secondaryActionLabel = "退出"
                )
            }

            // 2. QQ 音乐
            item(key = "acc_qq") {
                val prof = qqState.profile
                val playlistCount = qqState.createdPlaylists.size + qqState.collectedPlaylists.size
                PlatformAccountCard(
                    platform = OfficialMusicPlatform.QQ,
                    isLoggedIn = qqLoggedIn,
                    avatarUrl = prof?.displayAvatarUrl,
                    title = if (qqLoggedIn) {
                        prof?.nickname?.ifBlank { settings.qqMusicNickname.ifBlank { "QQ 音乐已登录" } }
                            ?: settings.qqMusicNickname.ifBlank { "QQ 音乐已登录" }
                    } else {
                        "QQ 音乐"
                    },
                    subtitle = if (qqLoggedIn) {
                        val uin = prof?.uin?.ifBlank { settings.qqMusicUin } ?: settings.qqMusicUin
                        "QQ ${uin.ifBlank { "已绑定" }} · 歌单 $playlistCount 个"
                    } else {
                        "QQ 扫码 / 网页 OAuth / Cookie，绿钻直连与同步歌单"
                    },
                    badgeText = if (qqLoggedIn) "已连接" else null,
                    isRefreshing = qqState.isLoading,
                    onPrimaryAction = {
                        if (qqLoggedIn) onOpenQqZoneOrLogin() else onOpenQqQuickLogin()
                    },
                    primaryActionLabel = if (qqLoggedIn) "进入专区" else "快捷登录",
                    onSecondaryAction = if (qqLoggedIn) ({ pendingLogoutTarget = AccountLogoutTarget.QQ }) else onOpenQqZoneOrLogin,
                    secondaryActionLabel = if (qqLoggedIn) "退出" else "扫码/Cookie"
                )
            }

            // 3. 酷狗音乐
            item(key = "acc_kugou") {
                val prof = kugouState.profile
                val playlistCount = kugouState.createdPlaylists.size + kugouState.collectedPlaylists.size
                PlatformAccountCard(
                    platform = OfficialMusicPlatform.KUGOU,
                    isLoggedIn = kugouLoggedIn,
                    avatarUrl = prof?.avatarUrl ?: settings.kugouAvatarUrl,
                    title = if (kugouLoggedIn) {
                        prof?.nickname?.ifBlank { settings.kugouNickname.ifBlank { "酷狗用户" } }
                            ?: settings.kugouNickname.ifBlank { "酷狗已登录" }
                    } else {
                        "酷狗音乐"
                    },
                    subtitle = if (kugouLoggedIn) {
                        val vip = if (prof?.isVip == true || settings.kugouIsVip) "VIP" else "普通账号"
                        "$vip · 云歌单 $playlistCount 个"
                    } else {
                        "官方 App 扫码 / 原生短信验证码 / Token，同步我喜欢与云歌单"
                    },
                    badgeText = if (prof?.isVip == true || settings.kugouIsVip) "VIP" else null,
                    isRefreshing = kugouState.isRefreshingAccount,
                    onPrimaryAction = {
                        if (kugouLoggedIn) onRefreshKugou() else showKugouLoginDialog = true
                    },
                    primaryActionLabel = if (kugouLoggedIn) "刷新" else "去登录",
                    onSecondaryAction = if (kugouLoggedIn) ({ pendingLogoutTarget = AccountLogoutTarget.KUGOU }) else null,
                    secondaryActionLabel = "退出"
                )
            }

            // 4. B 站音频
            item(key = "acc_bilibili") {
                PlatformAccountCard(
                    platform = OfficialMusicPlatform.BILIBILI,
                    isLoggedIn = biliLoggedIn,
                    avatarUrl = null,
                    title = if (biliLoggedIn) {
                        bilibiliState.nickname.ifBlank { "B 站已配置 Cookie" }
                    } else {
                        "B 站音频"
                    },
                    subtitle = if (biliLoggedIn) {
                        "已配置 SESSDATA，自动解锁大会员 Hi-Res / 高码率 DASH 音频"
                    } else {
                        "配置 SESSDATA Cookie 解锁高码率 / 无损 DASH 音频流"
                    },
                    badgeText = if (biliLoggedIn) "DASH" else null,
                    isRefreshing = false,
                    onPrimaryAction = { showBiliCookieDialog = true },
                    primaryActionLabel = if (biliLoggedIn) "修改 Cookie" else "配置 Cookie",
                    onSecondaryAction = if (biliLoggedIn) ({ pendingLogoutTarget = AccountLogoutTarget.BILIBILI }) else null,
                    secondaryActionLabel = "清除"
                )
            }

            item(key = "section_private") {
                Text(
                    text = "私有曲库与云同步",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp)
                )
            }

            // 5. 私有 NAS
            item(key = "acc_nas") {
                ServiceBridgeCard(
                    icon = Icons.Filled.Dns,
                    accent = CyanPlayHighlight,
                    title = "私有 NAS 音乐服务器",
                    subtitle = if (activeNasName != null) {
                        "当前服务器：$activeNasName（共 ${settings.nasServers.size} 台）"
                    } else {
                        "支持飞牛 fnOS / Subsonic / Navidrome / Jellyfin / WebDAV"
                    },
                    statusText = if (settings.nasServers.isNotEmpty()) "已配置" else "未配置",
                    onClick = onOpenNasMusic
                )
            }

            // 6. WebDAV 云同步
            item(key = "acc_webdav") {
                ServiceBridgeCard(
                    icon = Icons.Filled.CloudSync,
                    accent = EmeraldAccent,
                    title = "WebDAV 增量云同步",
                    subtitle = if (webDavConfigured) {
                        settings.webDavSyncConfig.serverUrl
                    } else {
                        "跨设备增量同步收藏、歌单、听歌统计、设置与自定义音源"
                    },
                    statusText = if (webDavConfigured && settings.webDavSyncConfig.enabled) "自动同步" else if (webDavConfigured) "已连接" else "未配置",
                    onClick = onOpenWebDavSync
                )
            }

            // 一键退出全部音乐平台
            if (anyMusicLoggedIn) {
                item(key = "logout_all") {
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { pendingLogoutTarget = AccountLogoutTarget.ALL },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEF4444)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("一键退出全部音乐平台", fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = "仅清除网易云、QQ、酷狗与 B 站登录凭证，完整保留本地曲库、自建歌单与 NAS / WebDAV 配置",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }

    if (showKugouLoginDialog) {
        KugouLoginDialog(
            state = kugouState,
            onDismiss = { showKugouLoginDialog = false },
            onStartQr = onStartKugouQr,
            onCancelQr = onCancelKugouQr,
            onSendSmsCode = onSendKugouSms,
            onLoginSms = onLoginKugouSms,
            onLoginManual = onLoginKugouManual,
            onClearMultiAccounts = onClearKugouMultiAccounts,
            onShowToast = onShowToast
        )
    }

    if (showBiliCookieDialog) {
        AlertDialog(
            onDismissRequest = { showBiliCookieDialog = false },
            shape = RoundedRectangle(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("配置 B 站 Cookie (SESSDATA)", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "粘贴完整的 B 站浏览器 Cookie 或 SESSDATA=...，用于解锁大会员 Hi-Res 与高码率 DASH 音频流。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = biliCookieDraft,
                        onValueChange = { biliCookieDraft = it },
                        label = { Text("Bilibili Cookie") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = biliCookieDraft.trim()
                        val normalized = if (trimmed.isNotBlank() && !trimmed.contains("=")) "SESSDATA=$trimmed" else trimmed
                        onSaveBilibiliCookie(normalized)
                        showBiliCookieDialog = false
                        onShowToast(if (normalized.isNotBlank()) "B 站 Cookie 已保存并刷新" else "已清除 B 站 Cookie")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = OfficialMusicPlatform.BILIBILI.accentColor),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBiliCookieDialog = false }) { Text("取消") }
            }
        )
    }

    // 居中原生二次确认弹窗（严格遵循规范：禁止在滚动列表内使用偏移气泡）
    pendingLogoutTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingLogoutTarget = null },
            shape = RoundedRectangle(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = {
                Text(
                    text = if (target == AccountLogoutTarget.ALL) "退出全部音乐平台？" else "退出${target.label}？",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = if (target == AccountLogoutTarget.ALL) {
                        "将清除网易云、QQ、酷狗与 B 站的登录会话及对应 WebView Cookie；本地曲库、自建歌单与 NAS / WebDAV 配置将被完整保留。"
                    } else {
                        "确定退出当前${target.label}账号并清除本地登录凭证吗？"
                    },
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        when (target) {
                            AccountLogoutTarget.NETEASE -> onLogoutNetease()
                            AccountLogoutTarget.QQ -> onLogoutQq()
                            AccountLogoutTarget.KUGOU -> onLogoutKugou()
                            AccountLogoutTarget.BILIBILI -> onLogoutBilibili()
                            AccountLogoutTarget.ALL -> onLogoutAllMusicPlatforms()
                        }
                        onShowToast(
                            if (target == AccountLogoutTarget.ALL) "已退出全部音乐平台账号" else "已退出${target.label}"
                        )
                        pendingLogoutTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("确认退出")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingLogoutTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PlatformAccountCard(
    platform: OfficialMusicPlatform,
    isLoggedIn: Boolean,
    avatarUrl: String?,
    title: String,
    subtitle: String,
    badgeText: String?,
    isRefreshing: Boolean,
    onPrimaryAction: () -> Unit,
    primaryActionLabel: String,
    onSecondaryAction: (() -> Unit)?,
    secondaryActionLabel: String
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.6.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PlatformAccountAvatar(
                    platform = platform,
                    isLoggedIn = isLoggedIn,
                    avatarUrl = avatarUrl,
                    size = 44.dp,
                    badgeSize = 17.dp,
                    borderColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = title,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!badgeText.isNullOrBlank()) {
                            Surface(
                                color = platform.accentColor.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = badgeText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = platform.accentColor,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onSecondaryAction != null) {
                    TextButton(onClick = onSecondaryAction) {
                        Text(
                            text = secondaryActionLabel,
                            color = if (isLoggedIn) Color(0xFFEF4444) else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                }
                Button(
                    onClick = onPrimaryAction,
                    enabled = !isRefreshing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isLoggedIn) platform.accentColor.copy(alpha = 0.15f) else platform.accentColor,
                        contentColor = if (isLoggedIn) platform.accentColor else Color.White
                    ),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    } else if (isLoggedIn && primaryActionLabel == "刷新") {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(primaryActionLabel, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ServiceBridgeCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Color,
    title: String,
    subtitle: String,
    statusText: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.6.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = statusText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent
            )
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
