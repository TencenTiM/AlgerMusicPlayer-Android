package com.algermusic.player.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.data.unblock.LxScriptHostService
import com.algermusic.player.data.unblock.LxScriptProbeStatus
import com.algermusic.player.data.unblock.LxScriptUpdateAlert
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.ui.components.AlgerEmptyState
import com.algermusic.player.ui.components.AlgerGlassCard
import com.algermusic.player.ui.components.AlgerTopBar
import com.algermusic.player.ui.theme.CyanPlayHighlight
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.viewmodel.LxScriptsUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LxScriptsScreen(
    scripts: List<LxScriptItem>,
    activeScriptId: String,
    state: LxScriptsUiState,
    scriptLatencies: Map<String, Long> = emptyMap(),
    probeStatuses: Map<String, LxScriptProbeStatus> = emptyMap(),
    updateAlerts: Map<String, LxScriptUpdateAlert> = emptyMap(),
    onBack: () -> Unit,
    onImportUri: (Uri) -> Unit,
    onImportUrl: (String, String) -> Unit,
    onImportText: (String) -> Unit,
    onToggleEnabled: (String) -> Unit,
    onSetPrimary: (String) -> Unit,
    onDelete: (String) -> Unit,
    onTestScript: (LxScriptItem) -> Unit,
    onSaveApiKey: (LxScriptItem, String) -> Unit = { _, _ -> },
    onUpdateScript: (LxScriptItem) -> Unit = {},
    onUpdateAllScripts: () -> Unit = {},
    onOverwriteUri: (LxScriptItem, Uri) -> Unit = { _, _ -> },
    onOverwriteText: (LxScriptItem, String) -> Unit = { _, _ -> },
    onBindUpdateUrl: (LxScriptItem, String) -> Unit = { _, _ -> },
    onDismissUpdateAlert: (String) -> Unit = {},
    onDismissBrowserFallback: () -> Unit = {}
) {
    val context = LocalContext.current
    var showUrlDialog by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var editingApiKeyScript by remember { mutableStateOf<LxScriptItem?>(null) }
    var bindingUrlScript by remember { mutableStateOf<LxScriptItem?>(null) }
    var pasteOverwriteScript by remember { mutableStateOf<LxScriptItem?>(null) }
    var pendingOverwriteTarget by remember { mutableStateOf<LxScriptItem?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) onImportUri(uri)
    }

    val overwriteFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val target = pendingOverwriteTarget
        pendingOverwriteTarget = null
        if (uri != null && target != null) {
            onOverwriteUri(target, uri)
        }
    }

    val hasAnyUpdatable = remember(scripts, updateAlerts) {
        scripts.any { s ->
            LxScriptHostService.effectiveUpdateURL(s.sourceUrl, s.scriptContent, updateAlerts[s.id]).isNotBlank()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(
            title = "落雪 (LX) JS 音源脚本",
            badgeText = "${scripts.size} 个",
            badgeColor = CyanPlayHighlight,
            onBack = onBack,
            actions = {
                if (scripts.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = CyanPlayHighlight.copy(alpha = if (hasAnyUpdatable) 0.16f else 0.08f),
                        modifier = Modifier
                            .padding(end = 10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(enabled = !state.isUpdatingAll && hasAnyUpdatable) {
                                onUpdateAllScripts()
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (state.isUpdatingAll) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 2.dp,
                                    color = CyanPlayHighlight
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.SystemUpdateAlt,
                                    contentDescription = null,
                                    tint = if (hasAnyUpdatable) CyanPlayHighlight else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            Text(
                                text = if (state.isUpdatingAll) "更新中" else "全部更新",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                color = if (hasAnyUpdatable) CyanPlayHighlight else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 116.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                AlgerGlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 18.dp,
                    accentTint = CyanPlayHighlight
                ) {
                    Text(
                        text = "兼容 LX Music v2 自定义音源 .js 脚本，支持直连在线更新、SAF 原地覆盖与卡密自动保留。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("本地 .js", fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = { showUrlDialog = true },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("URL 导入", fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = { showPasteDialog = true },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Filled.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("粘贴代码", fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                    }
                    if (state.isBusy || state.isUpdatingAll) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = EmeraldAccent)
                            Text(
                                if (state.isUpdatingAll) "正在批量更新落雪音源..." else "正在下载并解析脚本...",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    state.statusMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = EmeraldAccent)
                    }
                }
            }

            if (scripts.isEmpty()) {
                item {
                    AlgerEmptyState(
                        icon = Icons.Filled.Code,
                        title = "尚未导入落雪音源脚本",
                        subtitle = "点击上方按钮导入 .js 文件、远程 URL 或直接粘贴脚本源码",
                        accent = CyanPlayHighlight
                    )
                }
            } else {
                items(scripts, key = { it.id }) { script ->
                    val isPrimary = script.id == activeScriptId
                    val isTesting = state.testingScriptId == script.id
                    val isUpdating = state.updatingScriptId == script.id
                    val cap = state.capabilities[script.id]
                    val testInfo = state.testResults[script.id]
                    val probeStatus = probeStatuses[script.id]
                    val probeFailReason = (probeStatus as? LxScriptProbeStatus.Failed)?.reason
                    val updateAlert = updateAlerts[script.id]
                    val effectiveUrl = remember(script.sourceUrl, script.scriptContent, updateAlert) {
                        LxScriptHostService.effectiveUpdateURL(script.sourceUrl, script.scriptContent, updateAlert)
                    }
                    val hasOnlineUrl = effectiveUrl.isNotBlank()
                    val showApiKeyAction = remember(script.scriptContent, script.sourceUrl, probeFailReason) {
                        LxScriptHostService.scriptSupportsOrNeedsApiKey(script, probeFailReason)
                    }
                    var menuExpanded by remember(script.id) { mutableStateOf(false) }

                    AlgerGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 18.dp,
                        accentTint = if (isPrimary) EmeraldAccent else null
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = script.name.ifBlank { "未命名音源" },
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (isPrimary) {
                                        Surface(color = EmeraldAccent.copy(alpha = 0.18f), shape = RoundedCornerShape(6.dp)) {
                                            Text(
                                                "首选",
                                                fontSize = 10.sp,
                                                color = EmeraldAccent,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    val latencyMs = scriptLatencies[script.id]
                                    if (probeStatus is LxScriptProbeStatus.Failed) {
                                        Surface(color = Color(0xFFEF4444).copy(alpha = 0.15f), shape = RoundedCornerShape(6.dp)) {
                                            Text(
                                                text = "异常",
                                                fontSize = 10.sp,
                                                color = Color(0xFFEF4444),
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    } else if (latencyMs != null) {
                                        val isTimeout = latencyMs < 0L
                                        val latColor = when {
                                            isTimeout -> Color(0xFFEF4444)
                                            latencyMs < 350L -> EmeraldAccent
                                            latencyMs < 1000L -> Color(0xFFF59E0B)
                                            else -> Color(0xFFEF4444)
                                        }
                                        Surface(color = latColor.copy(alpha = 0.15f), shape = RoundedCornerShape(6.dp)) {
                                            Text(
                                                text = if (isTimeout) "超时" else "${latencyMs}ms",
                                                fontSize = 10.sp,
                                                color = latColor,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = script.displayMeta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = script.enabled,
                                onCheckedChange = { onToggleEnabled(script.id) },
                                colors = SwitchDefaults.colors(checkedTrackColor = EmeraldAccent)
                            )
                        }

                        if (script.description.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = script.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (updateAlert != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                color = Color(0xFF38BDF8).copy(alpha = 0.14f),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "发现新版音源",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF38BDF8)
                                        )
                                        Text(
                                            text = updateAlert.log,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Surface(
                                        color = Color(0xFF38BDF8).copy(alpha = 0.22f),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(enabled = !isUpdating) {
                                                onUpdateScript(script)
                                            }
                                    ) {
                                        Text(
                                            text = if (isUpdating) "更新中" else "立即更新",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false,
                                            color = Color(0xFF38BDF8),
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDismissUpdateAlert(script.id) },
                                        modifier = Modifier.size(22.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.Close,
                                            contentDescription = "关闭提示",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }

                        if (cap != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                cap.first.forEach { plat ->
                                    Surface(color = CyanPlayHighlight.copy(alpha = 0.14f), shape = RoundedCornerShape(6.dp)) {
                                        Text(
                                            text = LxScriptHostService.formatPlatformDisplayName(plat),
                                            fontSize = 10.sp,
                                            color = CyanPlayHighlight,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Surface(color = Color.Gray.copy(alpha = 0.18f), shape = RoundedCornerShape(6.dp)) {
                                    Text(
                                        text = cap.second,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        testInfo?.let { info ->
                            Spacer(modifier = Modifier.height(6.dp))
                            val isFail = info.contains("失败")
                            Text(
                                text = info,
                                fontSize = 11.sp,
                                color = if (isFail) Color(0xFFEF4444) else EmeraldAccent
                            )
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        // 紧凑单行操作栏：统一 12.sp SemiBold + maxLines = 1, softWrap = false，360dp 屏幕不折行
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompactCardAction(
                                label = if (isTesting) "测速中" else "测速",
                                tint = MaterialTheme.colorScheme.primary,
                                enabled = !isTesting,
                                isBusy = isTesting,
                                onClick = { onTestScript(script) }
                            )
                            if (showApiKeyAction) {
                                CompactCardAction(
                                    label = "卡密",
                                    tint = Color(0xFFF59E0B),
                                    onClick = { editingApiKeyScript = script }
                                )
                            }
                            Box {
                                CompactCardAction(
                                    label = if (isUpdating) "更新中" else "更新",
                                    tint = CyanPlayHighlight,
                                    enabled = !isUpdating,
                                    isBusy = isUpdating,
                                    onClick = {
                                        if (hasOnlineUrl) {
                                            onUpdateScript(script)
                                        } else {
                                            menuExpanded = true
                                        }
                                    }
                                )
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false }
                                ) {
                                    if (hasOnlineUrl) {
                                        DropdownMenuItem(
                                            text = { Text("立即在线更新") },
                                            onClick = {
                                                menuExpanded = false
                                                onUpdateScript(script)
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(if (hasOnlineUrl) "修改更新链接" else "绑定在线更新链接") },
                                        onClick = {
                                            menuExpanded = false
                                            bindingUrlScript = script
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("从新 .js 文件覆盖更新") },
                                        onClick = {
                                            menuExpanded = false
                                            pendingOverwriteTarget = script
                                            overwriteFilePicker.launch(arrayOf("*/*"))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("粘贴新版脚本覆盖") },
                                        onClick = {
                                            menuExpanded = false
                                            pasteOverwriteScript = script
                                        }
                                    )
                                }
                            }
                            if (hasOnlineUrl) {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.MoreVert,
                                        contentDescription = "更多更新选项",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            if (!isPrimary) {
                                CompactCardAction(
                                    label = "首选",
                                    tint = EmeraldAccent,
                                    onClick = { onSetPrimary(script.id) }
                                )
                            }
                            IconButton(
                                onClick = { onDelete(script.id) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "删除",
                                    tint = Color(0xFFEF4444),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showUrlDialog) {
        var urlInput by remember { mutableStateOf("") }
        var keyInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showUrlDialog = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("从 URL 导入落雪脚本", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("脚本直链 (http/https)") },
                        placeholder = { Text("https://.../source.js") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text("卡密 / API Key（选填）") },
                        placeholder = { Text("若脚本需要鉴权可在此填写") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onImportUrl(urlInput, keyInput)
                        showUrlDialog = false
                    },
                    enabled = urlInput.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("导入") }
            },
            dismissButton = {
                TextButton(onClick = { showUrlDialog = false }) { Text("取消") }
            }
        )
    }

    editingApiKeyScript?.let { targetScript ->
        var keyInput by remember(targetScript.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { editingApiKeyScript = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("配置卡密 / API Key", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "为「${targetScript.name.ifBlank { "未命名音源" }}」填写或更新卡密，保存后将自动重新拉取/写入并验证播放链路。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text("卡密 / API Key") },
                        placeholder = { Text("请输入有效卡密") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onSaveApiKey(targetScript, keyInput)
                        editingApiKeyScript = null
                    },
                    enabled = keyInput.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("保存并检测") }
            },
            dismissButton = {
                TextButton(onClick = { editingApiKeyScript = null }) { Text("取消") }
            }
        )
    }

    bindingUrlScript?.let { targetScript ->
        var urlInput by remember(targetScript.id) { mutableStateOf(targetScript.sourceUrl) }
        AlertDialog(
            onDismissRequest = { bindingUrlScript = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("绑定/修改在线更新链接", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "为「${targetScript.name.ifBlank { "未命名音源" }}」绑定直链后即可一键在线更新，更新时会自动保留原有卡密和首选设置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("脚本更新链接 (http/https)") },
                        placeholder = { Text("https://.../source.js") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onBindUpdateUrl(targetScript, urlInput)
                        bindingUrlScript = null
                    },
                    enabled = urlInput.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("保存并更新") }
            },
            dismissButton = {
                TextButton(onClick = { bindingUrlScript = null }) { Text("取消") }
            }
        )
    }

    pasteOverwriteScript?.let { targetScript ->
        var codeInput by remember(targetScript.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pasteOverwriteScript = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("粘贴新版脚本覆盖", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "原地覆盖「${targetScript.name.ifBlank { "未命名音源" }}」，自动保留原 ID、首选状态与内联卡密。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = { codeInput = it },
                        label = { Text("新版 JS 源码") },
                        maxLines = 10,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onOverwriteText(targetScript, codeInput)
                        pasteOverwriteScript = null
                    },
                    enabled = codeInput.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("覆盖更新") }
            },
            dismissButton = {
                TextButton(onClick = { pasteOverwriteScript = null }) { Text("取消") }
            }
        )
    }

    state.browserFallbackUpdate?.let { (scriptName, webUrl) ->
        AlertDialog(
            onDismissRequest = onDismissBrowserFallback,
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("需在浏览器下载新版", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "「$scriptName」的更新地址返回了网页页面（如网盘/Release/发卡页），无法直接拉取 JS 源码。\n\n请前往浏览器下载新版 .js 后，回到此页面点击「更新 → 从新 .js 文件覆盖更新」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
                        }
                        onDismissBrowserFallback()
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanPlayHighlight)
                ) { Text("前往浏览器下载") }
            },
            dismissButton = {
                TextButton(onClick = onDismissBrowserFallback) { Text("取消") }
            }
        )
    }

    if (showPasteDialog) {
        var codeInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("粘贴落雪 JS 音源脚本", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it },
                    label = { Text("JS 源码 (@name / @version ...)") },
                    maxLines = 10,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onImportText(codeInput)
                        showPasteDialog = false
                    },
                    enabled = codeInput.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent)
                ) { Text("导入") }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CompactCardAction(
    label: String,
    tint: Color,
    enabled: Boolean = true,
    isBusy: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        color = tint.copy(alpha = if (enabled) 0.13f else 0.06f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(11.dp),
                    strokeWidth = 1.6.dp,
                    color = tint
                )
            }
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                color = if (enabled) tint else tint.copy(alpha = 0.5f)
            )
        }
    }
}
