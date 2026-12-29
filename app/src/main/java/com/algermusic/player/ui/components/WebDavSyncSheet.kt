package com.algermusic.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.algermusic.player.data.local.WebDavAutoSyncManager
import com.algermusic.player.data.local.WebDavSyncConfig
import com.algermusic.player.data.local.WebDavSyncUiState
import com.algermusic.player.model.NasServerConfig
import com.algermusic.player.ui.theme.CyanPlayHighlight
import com.algermusic.player.ui.theme.EmeraldAccent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun WebDavSyncConfigDialog(
    initialConfig: WebDavSyncConfig,
    syncState: WebDavSyncUiState,
    nasWebDavFallback: NasServerConfig?,
    onDismiss: () -> Unit,
    onSaveConfig: (WebDavSyncConfig) -> Unit,
    onTestWriteAccess: (WebDavSyncConfig) -> Unit,
    onSyncNow: (WebDavSyncConfig) -> Unit,
    onBrowseDir: (WebDavSyncConfig, String) -> Unit,
    onCreateDir: (WebDavSyncConfig, String, String) -> Unit
) {
    var enabled by remember(initialConfig) { mutableStateOf(initialConfig.enabled) }
    var serverUrl by remember(initialConfig) { mutableStateOf(initialConfig.serverUrl) }
    var username by remember(initialConfig) { mutableStateOf(initialConfig.username) }
    var password by remember(initialConfig) { mutableStateOf(initialConfig.password) }
    var remoteDirPath by remember(initialConfig) { mutableStateOf(initialConfig.normalizedDirPath) }
    var allowSelfSigned by remember(initialConfig) { mutableStateOf(initialConfig.allowSelfSignedSsl) }
    var passwordVisible by remember { mutableStateOf(false) }

    var showDirBrowser by remember { mutableStateOf(false) }
    var showCreateDirDialog by remember { mutableStateOf(false) }

    fun currentDraft(): WebDavSyncConfig = initialConfig.copy(
        enabled = enabled,
        serverUrl = serverUrl.trim(),
        username = username.trim(),
        password = password,
        remoteDirPath = remoteDirPath.trim().ifBlank { WebDavSyncConfig.DEFAULT_REMOTE_DIR },
        allowSelfSignedSsl = allowSelfSigned
    )

    Dialog(
        onDismissRequest = {
            onSaveConfig(currentDraft())
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 720.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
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
                        Icon(Icons.Filled.CloudSync, contentDescription = null, tint = EmeraldAccent)
                        Column {
                            Text(
                                text = "WebDAV 自动增量云同步",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "iOS ↔ Android 共享目录双向无损合并（AGZ1 压缩 + 30 天墓碑）",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // 自动同步开关
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "开启自动增量云同步",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                            )
                            Text(
                                text = "前台 45 秒防抖拉取 · 变更 30 秒推送 · 退后台补推",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                onSaveConfig(currentDraft().copy(enabled = it))
                            },
                            colors = SwitchDefaults.colors(checkedTrackColor = EmeraldAccent)
                        )
                    }
                }

                // 若 NAS 已配置 WebDAV，支持一键带入参数
                if (nasWebDavFallback != null && serverUrl.isBlank()) {
                    OutlinedButton(
                        onClick = {
                            serverUrl = nasWebDavFallback.serverRootUrl
                            username = nasWebDavFallback.username
                            password = nasWebDavFallback.password
                            allowSelfSigned = nasWebDavFallback.allowSelfSignedSsl
                            if (nasWebDavFallback.rootPath.isNotBlank() && nasWebDavFallback.rootPath != "/") {
                                remoteDirPath = WebDavAutoSyncManager.joinRemotePath(
                                    nasWebDavFallback.rootPath,
                                    "AlgerMusicBackup"
                                )
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("一键导入已配置的 NAS WebDAV（${nasWebDavFallback.name}）", fontSize = 12.sp)
                    }
                }

                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("WebDAV 服务器地址") },
                    placeholder = { Text("https://192.168.10.6:5006 或 https://nas/dav") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("账号") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("密码") },
                        singleLine = true,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }

                // 局域网自签证书开关
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("信任局域网自签 HTTPS 证书", style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium))
                        Text(
                            "兼容飞牛 fnOS / 群晖 / Alist 内网 HTTPS",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = allowSelfSigned,
                        onCheckedChange = { allowSelfSigned = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = EmeraldAccent)
                    )
                }

                // 选定同步目录与云端文件名展示
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(0.6.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = CyanPlayHighlight, modifier = Modifier.size(18.dp))
                                Text(
                                    text = "远程同步目录：${remoteDirPath.ifBlank { "/" }}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(
                                onClick = {
                                    val draft = currentDraft()
                                    if (draft.isConfigured) {
                                        onSaveConfig(draft)
                                        onBrowseDir(draft, "/")
                                        showDirBrowser = true
                                    }
                                },
                                enabled = serverUrl.isNotBlank(),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("浏览选择", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(
                            text = "增量文件：${WebDavSyncConfig.INCREMENTAL_SYNC_FILENAME}\n完整备份：${WebDavSyncConfig.FULL_BACKUP_FILENAME}",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 15.sp
                        )
                    }
                }

                // 探针/同步状态提示条
                syncState.probeMessage?.let { msg ->
                    val ok = syncState.probeSuccess == true
                    val color = when (syncState.probeSuccess) {
                        true -> EmeraldAccent
                        false -> Color(0xFFEF4444)
                        null -> CyanPlayHighlight
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = color.copy(alpha = 0.12f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = color,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(msg, fontSize = 11.5.sp, color = color)
                        }
                    }
                }

                val lastErr = syncState.lastError
                val lastSummary = syncState.statusMessage ?: syncState.lastSyncSummary.takeIf { it.isNotBlank() }
                if (!lastErr.isNullOrBlank() || !lastSummary.isNullOrBlank()) {
                    val isErr = !lastErr.isNullOrBlank()
                    val color = if (isErr) Color(0xFFEF4444) else EmeraldAccent
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = color.copy(alpha = 0.10f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = lastErr ?: lastSummary.orEmpty(),
                                fontSize = 11.5.sp,
                                color = color
                            )
                            if (syncState.lastSyncAtMs > 0L && !isErr) {
                                val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
                                Text(
                                    text = "上次同步：${fmt.format(Date(syncState.lastSyncAtMs))}",
                                    fontSize = 10.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // 操作按钮：测试写入权限 + 立即双向增量同步
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val draft = currentDraft()
                            onSaveConfig(draft)
                            onTestWriteAccess(draft)
                        },
                        enabled = serverUrl.isNotBlank() && !syncState.isTesting && !syncState.isSyncing,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                    ) {
                        if (syncState.isTesting) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.VerifiedUser, contentDescription = null, modifier = Modifier.size(15.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("测试读写", fontSize = 12.sp, maxLines = 1)
                    }
                    Button(
                        onClick = {
                            val draft = currentDraft()
                            onSaveConfig(draft)
                            onSyncNow(draft)
                        },
                        enabled = serverUrl.isNotBlank() && !syncState.isSyncing,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                        modifier = Modifier.weight(1.2f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                    ) {
                        if (syncState.isSyncing) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                        } else {
                            Icon(Icons.Filled.CloudDone, contentDescription = null, modifier = Modifier.size(15.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (syncState.isSyncing) "同步中..." else "立即双向同步", fontSize = 12.sp, maxLines = 1)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = {
                            onSaveConfig(currentDraft())
                            onDismiss()
                        }
                    ) {
                        Text("保存并关闭", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    // 可视化 WebDAV 目录浏览器（PROPFIND Depth: 1 + MKCOL 新建目录）
    if (showDirBrowser) {
        val draft = currentDraft()
        AlertDialog(
            onDismissRequest = { showDirBrowser = false },
            shape = RoundedCornerShape(22.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("选择远程同步目录", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                    Row {
                        IconButton(
                            onClick = { showCreateDirDialog = true },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Filled.CreateNewFolder, contentDescription = "新建目录", tint = EmeraldAccent, modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = { onBrowseDir(draft, syncState.browsingPath) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新", modifier = Modifier.size(19.dp))
                        }
                    }
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 当前路径面包屑 + 返回上级
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (syncState.browsingPath != "/") {
                                IconButton(
                                    onClick = {
                                        onBrowseDir(draft, WebDavAutoSyncManager.parentRemotePath(syncState.browsingPath))
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上级", modifier = Modifier.size(17.dp))
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                            }
                            Text(
                                text = syncState.browsingPath,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (syncState.isBrowsingDirs || syncState.isCreatingDir) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = EmeraldAccent, strokeWidth = 2.5.dp)
                        }
                    } else if (!syncState.browseError.isNullOrBlank()) {
                        Text(
                            text = syncState.browseError,
                            fontSize = 12.sp,
                            color = Color(0xFFEF4444),
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    } else if (syncState.browsingDirs.isEmpty()) {
                        Text(
                            text = "当前目录下暂无子文件夹，可直接选定此目录或点右上角新建「AlgerMusicBackup」文件夹。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 18.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                        ) {
                            items(syncState.browsingDirs, key = { it.path }) { entry ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onBrowseDir(draft, entry.path) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(Icons.Filled.Folder, contentDescription = null, tint = CyanPlayHighlight, modifier = Modifier.size(20.dp))
                                    Text(
                                        text = entry.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        remoteDirPath = syncState.browsingPath
                        onSaveConfig(currentDraft().copy(remoteDirPath = syncState.browsingPath))
                        showDirBrowser = false
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) {
                    Text("选定当前目录")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDirBrowser = false }) { Text("取消") }
            }
        )
    }

    if (showCreateDirDialog) {
        var newFolderName by remember { mutableStateOf("AlgerMusicBackup") }
        AlertDialog(
            onDismissRequest = { showCreateDirDialog = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("新建远程同步目录", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("目录名称") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onCreateDir(currentDraft(), syncState.browsingPath, newFolderName)
                        showCreateDirDialog = false
                    },
                    enabled = newFolderName.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDirDialog = false }) { Text("取消") }
            }
        )
    }
}
