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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.model.PlaylistItem
import com.algermusic.player.model.SongItem
import com.algermusic.player.ui.components.AlgerEmptyState
import com.algermusic.player.ui.components.AlgerSearchInputPill
import com.algermusic.player.ui.components.AlgerSectionHeader
import com.algermusic.player.ui.components.AlgerSegmentedTabs
import com.algermusic.player.ui.components.AlgerTopBar
import com.algermusic.player.ui.components.CoverArtImage
import com.algermusic.player.ui.components.KugouLoginDialog
import com.algermusic.player.ui.components.OfficialMusicPlatform
import com.algermusic.player.ui.components.PlatformAccountAvatar
import com.algermusic.player.ui.components.SongRowItem
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.viewmodel.KugouZoneUiState
import com.kyant.shapes.RoundedRectangle

private val KugouBlue = Color(0xFF0C8BFF)

@Composable
fun KugouZoneScreen(
    state: KugouZoneUiState,
    currentSongId: String?,
    isPlaying: Boolean,
    isFavorite: (String) -> Boolean,
    onBack: () -> Unit,
    onLoadZone: () -> Unit,
    onRefreshAccount: () -> Unit,
    onStartQr: () -> Unit,
    onCancelQr: () -> Unit,
    onSendSms: (String, (Boolean, String) -> Unit) -> Unit,
    onLoginSms: (String, String, String?, (Boolean, String) -> Unit) -> Unit,
    onLoginManual: (String, (Boolean, String) -> Unit) -> Unit,
    onClearMultiAccounts: () -> Unit,
    onLogout: () -> Unit,
    onOpenPlaylist: (PlaylistItem) -> Unit,
    onSearch: (String) -> Unit,
    onPlaySong: (SongItem, List<SongItem>) -> Unit,
    onToggleFavorite: (SongItem) -> Unit,
    onAddToQueueNext: (SongItem) -> Unit,
    onDownloadSong: (SongItem) -> Unit,
    onSwitchSource: (SongItem) -> Unit,
    onShowToast: (String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var searchDraft by remember(state.searchQuery) { mutableStateOf(state.searchQuery) }
    var showLoginDialog by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        onLoadZone()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
    ) {
        AlgerTopBar(
            title = "酷狗音乐专区",
            onBack = onBack,
            actions = {
                if (state.profile != null) {
                    IconButton(onClick = onRefreshAccount, enabled = !state.isRefreshingAccount) {
                        if (state.isRefreshingAccount) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = KugouBlue)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新酷狗云歌单")
                        }
                    }
                }
            }
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 140.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 顶部：酷狗官方账号状态卡
            item(key = "kugou_account_card") {
                val prof = state.profile
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .border(0.6.dp, KugouBlue.copy(alpha = 0.25f), RoundedCornerShape(18.dp))
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        PlatformAccountAvatar(
                            platform = OfficialMusicPlatform.KUGOU,
                            isLoggedIn = prof != null,
                            avatarUrl = prof?.avatarUrl,
                            size = 46.dp,
                            badgeSize = 18.dp,
                            borderColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = prof?.nickname?.ifBlank { "酷狗用户" } ?: "未登录酷狗音乐",
                                    fontSize = 15.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (prof?.isVip == true) {
                                    Surface(
                                        color = Color(0xFFF59E0B).copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            text = "VIP",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFF59E0B),
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            Text(
                                text = if (prof != null) {
                                    "自建 ${state.createdPlaylists.size} 个 · 收藏 ${state.collectedPlaylists.size} 个云歌单"
                                } else {
                                    "支持酷狗 App 扫码 / 原生短信验证码 / Token，同步「我喜欢」与云歌单"
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (prof == null) {
                            Button(
                                onClick = { showLoginDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = KugouBlue),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Login, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("去登录", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            IconButton(onClick = { showLogoutConfirm = true }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Logout,
                                    contentDescription = "退出酷狗",
                                    tint = Color(0xFFEF4444),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 我的酷狗歌单（置顶「我喜欢」）
            if (state.createdPlaylists.isNotEmpty()) {
                item(key = "kugou_created_header") {
                    AlgerSectionHeader(
                        title = "我的酷狗歌单",
                        subtitle = "${state.createdPlaylists.size} 个"
                    )
                }
                item(key = "kugou_created_row") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(state.createdPlaylists, key = { "kg_c_${it.thirdPartyId}_${it.id}" }) { pl ->
                            KugouHorizontalPlaylistCard(playlist = pl, onClick = { onOpenPlaylist(pl) })
                        }
                    }
                }
            }

            // 收藏的酷狗歌单
            if (state.collectedPlaylists.isNotEmpty()) {
                item(key = "kugou_collected_header") {
                    AlgerSectionHeader(
                        title = "收藏的酷狗歌单",
                        subtitle = "${state.collectedPlaylists.size} 个"
                    )
                }
                item(key = "kugou_collected_row") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(state.collectedPlaylists, key = { "kg_f_${it.thirdPartyId}_${it.id}" }) { pl ->
                            KugouHorizontalPlaylistCard(playlist = pl, onClick = { onOpenPlaylist(pl) })
                        }
                    }
                }
            }

            // 分段：精选歌单 / 热门榜单 / 曲库搜索
            item(key = "kugou_tabs") {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    AlgerSegmentedTabs(
                        tabs = listOf("精选歌单", "热门榜单", "曲库搜索"),
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it }
                    )
                }
            }

            when (selectedTab) {
                0 -> {
                    if (state.isLoading && state.featuredPlaylists.isEmpty()) {
                        item(key = "kg_loading_feat") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = KugouBlue)
                            }
                        }
                    } else if (state.featuredPlaylists.isEmpty()) {
                        item(key = "kg_empty_feat") {
                            AlgerEmptyState(icon = Icons.Filled.MusicNote, title = "暂无酷狗精选歌单", subtitle = "请检查网络后稍候重试")
                        }
                    } else {
                        val rows = state.featuredPlaylists.chunked(2)
                        itemsIndexed(rows, key = { idx, _ -> "kg_feat_row_$idx" }) { _, pair ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                pair.forEach { pl ->
                                    KugouGridPlaylistCard(
                                        playlist = pl,
                                        onClick = { onOpenPlaylist(pl) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                1 -> {
                    if (state.isLoading && state.charts.isEmpty()) {
                        item(key = "kg_loading_chart") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = KugouBlue)
                            }
                        }
                    } else if (state.charts.isEmpty()) {
                        item(key = "kg_empty_chart") {
                            AlgerEmptyState(icon = Icons.Filled.MusicNote, title = "暂无酷狗榜单数据", subtitle = "请稍后重试")
                        }
                    } else {
                        val rows = state.charts.chunked(2)
                        itemsIndexed(rows, key = { idx, _ -> "kg_chart_row_$idx" }) { _, pair ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                pair.forEach { pl ->
                                    KugouGridPlaylistCard(
                                        playlist = pl,
                                        onClick = { onOpenPlaylist(pl) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                else -> {
                    item(key = "kg_search_bar") {
                        Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                            AlgerSearchInputPill(
                                query = searchDraft,
                                onQueryChange = { searchDraft = it },
                                onSearch = {
                                    keyboard?.hide()
                                    onSearch(searchDraft)
                                },
                                placeholder = "搜索酷狗曲库歌曲、歌手..."
                            )
                        }
                    }
                    if (state.isSearching) {
                        item(key = "kg_searching") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = KugouBlue)
                            }
                        }
                    } else if (state.searchResults.isEmpty()) {
                        item(key = "kg_search_empty") {
                            AlgerEmptyState(
                                icon = Icons.Filled.MusicNote,
                                title = if (state.searchQuery.isBlank()) "输入关键词搜索酷狗曲库" else "未找到相关曲目",
                                subtitle = "支持按歌名、歌手、专辑快速检索"
                            )
                        }
                    } else {
                        itemsIndexed(state.searchResults, key = { idx, s -> "kg_s_${s.id}_$idx" }) { idx, song ->
                            SongRowItem(
                                song = song,
                                index = idx,
                                isPlaying = song.id == currentSongId && isPlaying,
                                isCurrent = song.id == currentSongId,
                                isLiked = isFavorite(song.id),
                                onClick = { onPlaySong(song, state.searchResults) },
                                onToggleLike = { onToggleFavorite(song) },
                                onAddToQueueNext = { onAddToQueueNext(song) },
                                onDownload = { onDownloadSong(song) },
                                onSwitchSource = { onSwitchSource(song) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showLoginDialog) {
        KugouLoginDialog(
            state = state,
            onDismiss = { showLoginDialog = false },
            onStartQr = onStartQr,
            onCancelQr = onCancelQr,
            onSendSmsCode = onSendSms,
            onLoginSms = onLoginSms,
            onLoginManual = onLoginManual,
            onClearMultiAccounts = onClearMultiAccounts,
            onShowToast = onShowToast
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            shape = RoundedRectangle(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            title = { Text("退出酷狗账号？", fontWeight = FontWeight.Bold) },
            text = { Text("退出后将清除酷狗登录凭证，不再同步酷狗个人云歌单。", fontSize = 13.sp) },
            confirmButton = {
                Button(
                    onClick = {
                        onLogout()
                        showLogoutConfirm = false
                        onShowToast("已退出酷狗账号")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("确认退出") }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
fun KugouPlaylistDetailScreen(
    playlist: PlaylistItem?,
    songs: List<SongItem>,
    isLoading: Boolean,
    currentSongId: String?,
    isPlaying: Boolean,
    isFavorite: (String) -> Boolean,
    onBack: () -> Unit,
    onPlaySong: (SongItem, List<SongItem>) -> Unit,
    onToggleFavorite: (SongItem) -> Unit,
    onAddToQueueNext: (SongItem) -> Unit,
    onDownloadSong: (SongItem) -> Unit,
    onSwitchSource: (SongItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
    ) {
        AlgerTopBar(
            title = playlist?.name?.ifBlank { "酷狗歌单" } ?: "酷狗歌单",
            onBack = onBack
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 140.dp)
        ) {
            if (playlist != null) {
                item(key = "kg_pl_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CoverArtImage(
                            model = playlist.safeCoverImgUrl,
                            contentDescription = playlist.name,
                            modifier = Modifier.size(96.dp),
                            cornerRadius = 16.dp
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = playlist.name,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${playlist.creatorName.ifBlank { "酷狗音乐" }} · ${if (songs.isNotEmpty()) songs.size else playlist.trackCount} 首",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (songs.isNotEmpty()) {
                                Button(
                                    onClick = { onPlaySong(songs.first(), songs) },
                                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("播放全部", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }

            if (isLoading && songs.isEmpty()) {
                item(key = "kg_pl_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = KugouBlue)
                    }
                }
            } else if (songs.isEmpty()) {
                item(key = "kg_pl_empty") {
                    AlgerEmptyState(icon = Icons.Filled.MusicNote, title = "歌单暂无曲目", subtitle = "可返回刷新酷狗云歌单重试")
                }
            } else {
                itemsIndexed(songs, key = { idx, s -> "kg_tr_${s.id}_$idx" }) { idx, song ->
                    SongRowItem(
                        song = song,
                        index = idx,
                        isPlaying = song.id == currentSongId && isPlaying,
                        isCurrent = song.id == currentSongId,
                        isLiked = isFavorite(song.id),
                        onClick = { onPlaySong(song, songs) },
                        onToggleLike = { onToggleFavorite(song) },
                        onAddToQueueNext = { onAddToQueueNext(song) },
                        onDownload = { onDownloadSong(song) },
                        onSwitchSource = { onSwitchSource(song) }
                    )
                }
            }
        }
    }
}

@Composable
private fun KugouHorizontalPlaylistCard(
    playlist: PlaylistItem,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(126.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        CoverArtImage(
            model = playlist.safeCoverImgUrl,
            contentDescription = playlist.name,
            modifier = Modifier.size(126.dp),
            cornerRadius = 14.dp
        )
        Text(
            text = playlist.name,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 17.sp
        )
        if (playlist.trackCount > 0) {
            Text(
                text = "${playlist.trackCount} 首",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun KugouGridPlaylistCard(
    playlist: PlaylistItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(14.dp))
        ) {
            CoverArtImage(
                model = playlist.safeCoverImgUrl,
                contentDescription = playlist.name,
                modifier = Modifier.fillMaxSize(),
                cornerRadius = 14.dp
            )
        }
        Text(
            text = playlist.name,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 17.sp
        )
    }
}
