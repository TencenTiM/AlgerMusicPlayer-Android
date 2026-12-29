package com.algermusic.player.ui.components

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.viewmodel.KugouZoneUiState
import com.kyant.shapes.RoundedRectangle
import kotlinx.coroutines.delay

@Composable
fun KugouLoginDialog(
    state: KugouZoneUiState,
    onDismiss: () -> Unit,
    onStartQr: () -> Unit,
    onCancelQr: () -> Unit,
    onSendSmsCode: (String, (Boolean, String) -> Unit) -> Unit,
    onLoginSms: (String, String, String?, (Boolean, String) -> Unit) -> Unit,
    onLoginManual: (String, (Boolean, String) -> Unit) -> Unit,
    onClearMultiAccounts: () -> Unit,
    onShowToast: (String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var mobileInput by remember { mutableStateOf("") }
    var smsCodeInput by remember { mutableStateOf("") }
    var smsCooldownSec by remember { mutableIntStateOf(0) }
    var manualInput by remember { mutableStateOf("") }

    LaunchedEffect(smsCooldownSec) {
        if (smsCooldownSec > 0) {
            delay(1_000L)
            smsCooldownSec -= 1
        }
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 0 && state.qrImageBase64.isNullOrBlank() && !state.isLoggingIn) {
            onStartQr()
        } else if (selectedTab != 0) {
            onCancelQr()
        }
    }

    DisposableEffect(Unit) {
        onDispose { onCancelQr() }
    }

    LaunchedEffect(state.profile?.userId) {
        if (state.profile != null) {
            onShowToast("酷狗账号登录成功：${state.profile.nickname}")
            onDismiss()
        }
    }

    val qrBitmap = remember(state.qrImageBase64) {
        val raw = state.qrImageBase64?.trim().orEmpty()
        if (raw.isBlank()) null
        else runCatching {
            val base64Part = raw.substringAfter("base64,", raw)
            val bytes = Base64.decode(base64Part, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }

    val kugouBlue = Color(0xFF0C8BFF)

    AlertDialog(
        onDismissRequest = {
            onCancelQr()
            onClearMultiAccounts()
            onDismiss()
        },
        shape = RoundedRectangle(24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PlatformAccountAvatar(
                    platform = OfficialMusicPlatform.KUGOU,
                    isLoggedIn = false,
                    avatarUrl = null,
                    size = 32.dp
                )
                Text(
                    text = "登录酷狗音乐",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AlgerSegmentedTabs(
                    tabs = listOf("扫码登录", "短信验证码", "Token/Cookie"),
                    selectedIndex = selectedTab,
                    onSelect = {
                        selectedTab = it
                        onClearMultiAccounts()
                    }
                )

                when (selectedTab) {
                    0 -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(196.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White)
                                    .border(1.dp, kugouBlue.copy(alpha = 0.25f), RoundedCornerShape(16.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                when {
                                    qrBitmap != null -> {
                                        Image(
                                            bitmap = qrBitmap,
                                            contentDescription = "酷狗扫码登录二维码",
                                            modifier = Modifier
                                                .size(176.dp)
                                                .padding(4.dp)
                                        )
                                    }
                                    state.isLoggingIn -> {
                                        CircularProgressIndicator(color = kugouBlue)
                                    }
                                    else -> {
                                        Text(
                                            text = "点击下方刷新二维码",
                                            fontSize = 12.sp,
                                            color = Color.Gray
                                        )
                                    }
                                }
                            }
                            Text(
                                text = state.qrStatusText.ifBlank { "请使用酷狗音乐 App 扫码登录" },
                                fontSize = 12.5.sp,
                                color = if (state.qrPendingNickname.isNotBlank()) EmeraldAccent
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (state.qrPendingNickname.isNotBlank()) {
                                Text(
                                    text = "待确认账号：${state.qrPendingNickname}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = kugouBlue
                                )
                            }
                            OutlinedButton(onClick = onStartQr, shape = RoundedCornerShape(12.dp)) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("刷新二维码")
                            }
                        }
                    }

                    1 -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = mobileInput,
                                onValueChange = { mobileInput = it.filter { ch -> ch.isDigit() }.take(11) },
                                label = { Text("11 位手机号") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = smsCodeInput,
                                    onValueChange = { smsCodeInput = it.filter { ch -> ch.isDigit() }.take(6) },
                                    label = { Text("短信验证码") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                )
                                OutlinedButton(
                                    onClick = {
                                        onSendSmsCode(mobileInput) { ok, msg ->
                                            onShowToast(msg)
                                            if (ok) smsCooldownSec = 60
                                        }
                                    },
                                    enabled = mobileInput.length == 11 && smsCooldownSec == 0 && !state.smsSending,
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Text(
                                        when {
                                            state.smsSending -> "发送中"
                                            smsCooldownSec > 0 -> "${smsCooldownSec}s"
                                            else -> "获取验证码"
                                        },
                                        fontSize = 12.sp
                                    )
                                }
                            }

                            if (state.multiAccounts.isNotEmpty()) {
                                Text(
                                    text = "该手机号关联多个酷狗账号，请点击选择：",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = kugouBlue
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    state.multiAccounts.forEach { acc ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(kugouBlue.copy(alpha = 0.08f))
                                                .clickable {
                                                    onLoginSms(mobileInput, smsCodeInput, acc.userId) { ok, msg ->
                                                        onShowToast(msg)
                                                        if (ok) onDismiss()
                                                    }
                                                }
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            AsyncImage(
                                                model = acc.avatarUrl,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .clip(CircleShape)
                                                    .background(kugouBlue.copy(alpha = 0.2f))
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(acc.nickname, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                Text(
                                                    "ID: ${acc.userId}",
                                                    fontSize = 11.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Text("选择", fontSize = 12.sp, color = kugouBlue, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            } else {
                                Button(
                                    onClick = {
                                        onLoginSms(mobileInput, smsCodeInput, null) { ok, msg ->
                                            onShowToast(msg)
                                            if (ok) onDismiss()
                                        }
                                    },
                                    enabled = mobileInput.length == 11 && smsCodeInput.length >= 4 && !state.isLoggingIn,
                                    colors = ButtonDefaults.buttonColors(containerColor = kugouBlue),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (state.isLoggingIn) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = Color.White
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text("验证码登录")
                                }
                            }
                        }
                    }

                    else -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "支持 token=...; userid=...、Kugoo= 嵌套 Cookie、JSON 或 userid:token 快捷格式",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = manualInput,
                                onValueChange = { manualInput = it },
                                label = { Text("粘贴酷狗 Token 或 Cookie") },
                                minLines = 3,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            )
                            Button(
                                onClick = {
                                    onLoginManual(manualInput) { ok, msg ->
                                        onShowToast(msg)
                                        if (ok) onDismiss()
                                    }
                                },
                                enabled = manualInput.isNotBlank() && !state.isLoggingIn,
                                colors = ButtonDefaults.buttonColors(containerColor = kugouBlue),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("验证并保存")
                            }
                        }
                    }
                }

                state.loginError?.let { err ->
                    Text(err, fontSize = 12.sp, color = Color(0xFFEF4444))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = {
                    onCancelQr()
                    onClearMultiAccounts()
                    onDismiss()
                }
            ) {
                Text("关闭")
            }
        }
    )
}
