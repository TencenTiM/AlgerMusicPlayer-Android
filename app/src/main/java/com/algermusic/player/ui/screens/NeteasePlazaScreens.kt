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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.data.api.NeteaseApiClient
import com.algermusic.player.model.AlbumItem
import com.algermusic.player.model.ArtistItem
import com.algermusic.player.model.PlaylistItem
import com.algermusic.player.model.RadioItem
import com.algermusic.player.model.SongItem
import com.algermusic.player.ui.components.AlgerEmptyState
import com.algermusic.player.ui.components.AlgerSegmentedTabs
import com.algermusic.player.ui.components.AlgerTopBar
import com.algermusic.player.ui.components.CoverArtImage
import com.algermusic.player.ui.components.SongRowItem
import com.algermusic.player.ui.theme.EmeraldAccent
import com.algermusic.player.ui.theme.EmeraldDark
import com.algermusic.player.ui.theme.LocalIsDarkTheme
import com.algermusic.player.ui.viewmodel.NeteaseAlbumPlazaUiState
import com.algermusic.player.ui.viewmodel.NeteaseArtistPlazaUiState
import com.algermusic.player.ui.viewmodel.NeteaseNewSongsUiState
import com.algermusic.player.ui.viewmodel.NeteasePlaylistPlazaUiState
import com.algermusic.player.ui.viewmodel.NeteaseRadioDetailUiState
import com.algermusic.player.ui.viewmodel.NeteaseRadioPlazaUiState

// 1. 网易云分类歌单广场（热门 / 精品双模式 + 18 分类 + 双列分页）
@Composable
fun NeteasePlaylistPlazaScreen(
    state: NeteasePlaylistPlazaUiState,
    onBack: () -> Unit,
    onSelectMode: (String) -> Unit,
    onSelectCategory: (String) -> Unit,
    onLoadMore: () -> Unit,
    onOpenPlaylist: (Long) -> Unit
) {
    LaunchedEffect(Unit) {
        if (state.playlists.isEmpty() && !state.isLoading) {
            onSelectCategory(state.category)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(
            title = "歌单广场",
            badgeText = if (state.mode == "highquality") "精品" else "热门",
            badgeColor = EmeraldAccent,
            onBack = onBack
        )

        AlgerSegmentedTabs(
            tabs = listOf("热门歌单", "精品歌单"),
            selectedIndex = if (state.mode == "highquality") 1 else 0,
            onSelect = { idx -> onSelectMode(if (idx == 1) "highquality" else "hot") },
            accent = EmeraldAccent,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.PLAYLIST_CATEGORIES, key = { it }) { cat ->
                FilterChip(
                    selected = state.category == cat,
                    onClick = { onSelectCategory(cat) },
                    label = { Text(cat) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        if (state.isLoading && state.playlists.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else {
            val rows = state.playlists.chunked(2)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                items(rows.size) { rowIdx ->
                    val pair = rows[rowIdx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        pair.forEach { pl ->
                            NeteaseGridCard(
                                coverUrl = pl.safeCoverImgUrl,
                                title = pl.name,
                                subtitle = pl.creatorName.ifBlank { formatCompactCount(pl.playCount) + " 播放" },
                                badgeText = if (pl.playCount > 0L) formatCompactCount(pl.playCount) else null,
                                modifier = Modifier.weight(1f),
                                onClick = { onOpenPlaylist(pl.id) }
                            )
                        }
                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
                if (state.hasMore && state.playlists.isNotEmpty()) {
                    item(key = "load_more") {
                        PlazaLoadMoreFooter(isLoading = state.isLoading, onLoadMore = onLoadMore)
                    }
                }
            }
        }
    }
}

// 2. 网易云新歌速递（5 语种分区）
@Composable
fun NeteaseNewSongsPlazaScreen(
    state: NeteaseNewSongsUiState,
    currentSongId: String?,
    isPlaying: Boolean,
    isFavorite: (String) -> Boolean,
    onBack: () -> Unit,
    onSelectArea: (Int) -> Unit,
    onPlaySong: (SongItem, List<SongItem>) -> Unit,
    onToggleFavorite: (SongItem) -> Unit,
    onAddToQueueNext: (SongItem) -> Unit,
    onDownloadSong: (SongItem) -> Unit,
    onSwitchSource: (SongItem) -> Unit,
    onShowComments: (SongItem) -> Unit,
    onOpenMv: (Long) -> Unit
) {
    val isDark = LocalIsDarkTheme.current
    LaunchedEffect(Unit) {
        if (state.songs.isEmpty() && !state.isLoading) {
            onSelectArea(state.areaType)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(title = "新歌速递", badgeText = "实时更新", badgeColor = EmeraldAccent, onBack = onBack)

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.NEW_SONG_AREAS, key = { it.first }) { (type, label) ->
                FilterChip(
                    selected = state.areaType == type,
                    onClick = { onSelectArea(type) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        if (state.songs.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { onPlaySong(state.songs.first(), state.songs) },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("播放全部 (${state.songs.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = {
                        val shuffled = state.songs.shuffled()
                        shuffled.firstOrNull()?.let { onPlaySong(it, shuffled) }
                    },
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Filled.Shuffle,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (isDark) EmeraldAccent else EmeraldDark
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("随机播放", fontSize = 12.sp, color = if (isDark) EmeraldAccent else EmeraldDark)
                }
            }
        }

        if (state.isLoading && state.songs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                itemsIndexed(state.songs, key = { idx, s -> "ns_${idx}_${s.id}" }) { idx, song ->
                    SongRowItem(
                        song = song,
                        index = idx + 1,
                        isCurrent = song.id == currentSongId,
                        isPlaying = isPlaying,
                        isLiked = isFavorite(song.id),
                        onClick = { onPlaySong(song, state.songs) },
                        onToggleLike = { onToggleFavorite(song) },
                        onAddToQueueNext = { onAddToQueueNext(song) },
                        onDownload = { onDownloadSong(song) },
                        onSwitchSource = { onSwitchSource(song) },
                        onShowComments = { onShowComments(song) },
                        onOpenMv = if (song.mvId > 0L) ({ onOpenMv(song.mvId) }) else null
                    )
                }
            }
        }
    }
}

// 3. 网易云歌手分类广场（语种 × 类型 双筛选 + 3 列圆形头像网格）
@Composable
fun NeteaseArtistPlazaScreen(
    state: NeteaseArtistPlazaUiState,
    onBack: () -> Unit,
    onSelectArea: (Int) -> Unit,
    onSelectType: (Int) -> Unit,
    onLoadMore: () -> Unit,
    onOpenArtist: (Long) -> Unit
) {
    LaunchedEffect(Unit) {
        if (state.artists.isEmpty() && !state.isLoading) {
            onSelectArea(state.area)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(title = "歌手分类", badgeText = "云音乐", badgeColor = EmeraldAccent, onBack = onBack)

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.ARTIST_AREAS, key = { it.first }) { (area, label) ->
                FilterChip(
                    selected = state.area == area,
                    onClick = { onSelectArea(area) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.ARTIST_TYPES, key = { it.first }) { (type, label) ->
                FilterChip(
                    selected = state.type == type,
                    onClick = { onSelectType(type) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        if (state.isLoading && state.artists.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else {
            val rows = state.artists.chunked(3)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 8.dp, bottom = 116.dp)
            ) {
                items(rows.size) { rowIdx ->
                    val trio = rows[rowIdx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        trio.forEach { artist ->
                            ArtistAvatarGridTile(
                                artist = artist,
                                modifier = Modifier.weight(1f),
                                onClick = { onOpenArtist(artist.id) }
                            )
                        }
                        repeat(3 - trio.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
                if (state.hasMore && state.artists.isNotEmpty()) {
                    item(key = "load_more") {
                        PlazaLoadMoreFooter(isLoading = state.isLoading, onLoadMore = onLoadMore)
                    }
                }
            }
        }
    }
}

// 4. 网易云新碟上架广场（5 语种分页）
@Composable
fun NeteaseAlbumPlazaScreen(
    state: NeteaseAlbumPlazaUiState,
    onBack: () -> Unit,
    onSelectArea: (String) -> Unit,
    onLoadMore: () -> Unit,
    onOpenAlbum: (Long) -> Unit
) {
    LaunchedEffect(Unit) {
        if (state.albums.isEmpty() && !state.isLoading) {
            onSelectArea(state.area)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(title = "新碟上架", badgeText = "全球新专", badgeColor = EmeraldAccent, onBack = onBack)

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.ALBUM_AREAS, key = { it.first }) { (area, label) ->
                FilterChip(
                    selected = state.area == area,
                    onClick = { onSelectArea(area) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        if (state.isLoading && state.albums.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else {
            val rows = state.albums.chunked(2)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                items(rows.size) { rowIdx ->
                    val pair = rows[rowIdx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        pair.forEach { album ->
                            NeteaseGridCard(
                                coverUrl = album.safePicUrl,
                                title = album.name,
                                subtitle = album.artistName.ifBlank { "最新发行" },
                                badgeText = null,
                                modifier = Modifier.weight(1f),
                                onClick = { onOpenAlbum(album.id) }
                            )
                        }
                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
                if (state.hasMore && state.albums.isNotEmpty()) {
                    item(key = "load_more") {
                        PlazaLoadMoreFooter(isLoading = state.isLoading, onLoadMore = onLoadMore)
                    }
                }
            }
        }
    }
}

// 5. 网易云播客 / 电台分类广场（14 分类）
@Composable
fun NeteaseRadioPlazaScreen(
    state: NeteaseRadioPlazaUiState,
    onBack: () -> Unit,
    onSelectCategory: (Int) -> Unit,
    onLoadMore: () -> Unit,
    onOpenRadio: (RadioItem) -> Unit
) {
    LaunchedEffect(Unit) {
        if (state.radios.isEmpty() && !state.isLoading) {
            onSelectCategory(state.selectedCategoryId)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(title = "播客与电台", badgeText = "有声节目", badgeColor = EmeraldAccent, onBack = onBack)

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(NeteaseApiClient.DJ_CATEGORIES, key = { it.first }) { (catId, label) ->
                FilterChip(
                    selected = state.selectedCategoryId == catId,
                    onClick = { onSelectCategory(catId) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldAccent.copy(alpha = 0.20f),
                        selectedLabelColor = EmeraldAccent
                    )
                )
            }
        }

        if (state.isLoading && state.radios.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else if (state.radios.isEmpty()) {
            AlgerEmptyState(
                icon = Icons.Filled.Radio,
                title = "暂无电台内容",
                subtitle = "请尝试切换其他播客分类",
                accent = EmeraldAccent
            )
        } else {
            val rows = state.radios.chunked(2)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                items(rows.size) { rowIdx ->
                    val pair = rows[rowIdx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        pair.forEach { radio ->
                            NeteaseGridCard(
                                coverUrl = radio.safePicUrl,
                                title = radio.name,
                                subtitle = radio.djName.ifBlank { radio.category.ifBlank { "播客电台" } },
                                badgeText = if (radio.programCount > 0) "${radio.programCount}期" else null,
                                modifier = Modifier.weight(1f),
                                onClick = { onOpenRadio(radio) }
                            )
                        }
                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
                if (state.hasMore && state.radios.isNotEmpty()) {
                    item(key = "load_more") {
                        PlazaLoadMoreFooter(isLoading = state.isLoading, onLoadMore = onLoadMore)
                    }
                }
            }
        }
    }
}

// 6. 网易云电台节目详情页
@Composable
fun NeteaseRadioDetailScreen(
    state: NeteaseRadioDetailUiState,
    currentSongId: String?,
    isPlaying: Boolean,
    isFavorite: (String) -> Boolean,
    onBack: () -> Unit,
    onLoadMore: () -> Unit,
    onPlaySong: (SongItem, List<SongItem>) -> Unit,
    onToggleFavorite: (SongItem) -> Unit,
    onAddToQueueNext: (SongItem) -> Unit,
    onDownloadSong: (SongItem) -> Unit,
    onSwitchSource: (SongItem) -> Unit
) {
    val radio = state.radio
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(
            title = radio?.name ?: "电台详情",
            badgeText = radio?.category?.takeIf { it.isNotBlank() },
            badgeColor = EmeraldAccent,
            onBack = onBack
        )

        if (state.isLoading && state.programs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldAccent)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                if (radio != null) {
                    item(key = "radio_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CoverArtImage(
                                model = radio.safePicUrl,
                                contentDescription = radio.name,
                                modifier = Modifier.size(92.dp),
                                cornerRadius = 16.dp
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = radio.name,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (radio.djName.isNotBlank()) {
                                    Text(
                                        text = "主播 · ${radio.djName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                if (radio.description.isNotBlank()) {
                                    Text(
                                        text = radio.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (state.programs.isNotEmpty()) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { onPlaySong(state.programs.first(), state.programs) },
                                            colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                                            shape = RoundedCornerShape(16.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text("播放全部", fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                itemsIndexed(state.programs, key = { idx, s -> "rp_${idx}_${s.id}" }) { idx, song ->
                    SongRowItem(
                        song = song,
                        index = idx + 1,
                        isCurrent = song.id == currentSongId,
                        isPlaying = isPlaying,
                        isLiked = isFavorite(song.id),
                        onClick = { onPlaySong(song, state.programs) },
                        onToggleLike = { onToggleFavorite(song) },
                        onAddToQueueNext = { onAddToQueueNext(song) },
                        onDownload = { onDownloadSong(song) },
                        onSwitchSource = { onSwitchSource(song) }
                    )
                }

                if (state.hasMore && state.programs.isNotEmpty()) {
                    item(key = "load_more") {
                        PlazaLoadMoreFooter(isLoading = state.isLoading, onLoadMore = onLoadMore)
                    }
                }
            }
        }
    }
}

@Composable
internal fun NeteaseGridCard(
    coverUrl: String,
    title: String,
    subtitle: String,
    badgeText: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(0.6.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(12.dp))
        ) {
            CoverArtImage(
                model = coverUrl,
                contentDescription = title,
                modifier = Modifier.fillMaxSize(),
                cornerRadius = 12.dp
            )
            if (!badgeText.isNullOrBlank()) {
                Text(
                    text = badgeText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.56f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun ArtistAvatarGridTile(
    artist: ArtistItem,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        CoverArtImage(
            model = artist.safePicUrl,
            contentDescription = artist.name,
            modifier = Modifier
                .size(76.dp)
                .clip(CircleShape)
                .border(0.8.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            cornerRadius = 38.dp
        )
        Text(
            text = artist.name,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
internal fun PlazaLoadMoreFooter(
    isLoading: Boolean,
    accent: Color = EmeraldAccent,
    onLoadMore: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp, color = accent)
        } else {
            OutlinedButton(
                onClick = onLoadMore,
                shape = RoundedCornerShape(18.dp)
            ) {
                Text("加载更多", color = accent, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun formatCompactCount(count: Long): String {
    return when {
        count >= 100_000_000L -> String.format("%.1f亿", count / 100_000_000.0)
        count >= 10_000L -> String.format("%.1f万", count / 10_000.0)
        else -> count.toString()
    }
}
