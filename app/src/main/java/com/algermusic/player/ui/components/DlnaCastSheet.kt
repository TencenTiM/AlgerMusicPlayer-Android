package com.algermusic.player.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.algermusic.player.player.DlnaCastUiState
import com.algermusic.player.player.DlnaRendererDevice
import com.algermusic.player.ui.theme.CyanPlayHighlight
import com.algermusic.player.ui.theme.EmeraldAccent

@Composable
fun DlnaCastDialog(
    state: DlnaCastUiState,
    currentSongName: String?,
    onDismiss: () -> Unit,
    onScan: () -> Unit,
    onCastToDevice: (DlnaRendererDevice) -> Unit,
    onToggleRemotePlayPause: () -> Unit,
    onStopCasting: () -> Unit,
    onVolumeChange: (Int) -> Unit
) {
    LaunchedEffect(Unit) {
        if (state.devices.isEmpty() && !state.isScanning) {
            onScan()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 620.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isCasting) Icons.Filled.CastConnected else Icons.Filled.Cast,
                            contentDescription = null,
                            tint = if (state.isCasting) EmeraldAccent else CyanPlayHighlight
                        )
                        Column {
                            Text(
                                text = "局域网 UPnP / DLNA 投屏",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = currentSongName?.let { "当前曲目：$it" } ?: "请先播放一首歌曲再选择投屏设备",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = onScan, enabled = !state.isScanning) {
                        if (state.isScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = EmeraldAccent)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "重新扫描")
                        }
                    }
                }

                // 正在投屏控制卡
                if (state.isCasting && state.activeDevice != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = EmeraldAccent.copy(alpha = 0.12f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "已连接：${state.activeDevice.friendlyName}",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = EmeraldAccent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${state.castingSongTitle} · ${formatDlnaTime(state.remotePositionMs)} / ${formatDlnaTime(state.remoteDurationMs)}",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    IconButton(onClick = onToggleRemotePlayPause, modifier = Modifier.size(34.dp)) {
                                        Icon(
                                            imageVector = if (state.isRemotePlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                            contentDescription = "播放/暂停",
                                            tint = EmeraldAccent
                                        )
                                    }
                                    IconButton(onClick = onStopCasting, modifier = Modifier.size(34.dp)) {
                                        Icon(
                                            imageVector = Icons.Filled.Stop,
                                            contentDescription = "停止投屏",
                                            tint = Color(0xFFEF4444)
                                        )
                                    }
                                }
                            }
                            if (state.activeDevice.renderingControlUrl != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp), tint = EmeraldAccent)
                                    Slider(
                                        value = state.remoteVolume.toFloat(),
                                        onValueChange = { onVolumeChange(it.toInt()) },
                                        valueRange = 0f..100f,
                                        colors = SliderDefaults.colors(
                                            thumbColor = EmeraldAccent,
                                            activeTrackColor = EmeraldAccent
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text("${state.remoteVolume}%", fontSize = 11.sp, modifier = Modifier.width(34.dp))
                                }
                            }
                        }
                    }
                }

                state.errorMessage?.let { err ->
                    Text(err, fontSize = 12.sp, color = Color(0xFFEF4444))
                }
                state.statusMessage?.let { msg ->
                    Text(msg, fontSize = 12.sp, color = EmeraldAccent)
                }

                if (state.isScanning && state.devices.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(color = EmeraldAccent)
                            Text("正在通过 SSDP 搜索局域网音箱 / 电视...", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else if (state.devices.isEmpty()) {
                    OutlinedButton(
                        onClick = onScan,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重新扫描局域网 DLNA 设备")
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                    ) {
                        items(state.devices, key = { it.udn }) { dev ->
                            val isSelected = state.activeDevice?.udn == dev.udn
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = !currentSongName.isNullOrBlank()) {
                                        onCastToDevice(dev)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Speaker,
                                    contentDescription = null,
                                    tint = if (isSelected) EmeraldAccent else CyanPlayHighlight,
                                    modifier = Modifier.size(22.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dev.friendlyName,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = listOf(dev.manufacturer, dev.hostIp).filter { it.isNotBlank() }.joinToString(" · "),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                Button(
                                    onClick = { onCastToDevice(dev) },
                                    enabled = !currentSongName.isNullOrBlank(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (isSelected) EmeraldAccent else CyanPlayHighlight
                                    ),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(if (isSelected) "已投送" else "投屏", fontSize = 11.5.sp)
                                }
                            }
                            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

private fun formatDlnaTime(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000L
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format("%02d:%02d", min, sec)
}
