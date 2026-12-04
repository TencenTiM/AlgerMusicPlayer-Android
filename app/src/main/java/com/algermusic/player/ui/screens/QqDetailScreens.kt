package com.algermusic.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.model.SongItem
import com.algermusic.player.ui.components.AlgerTopBar
import com.algermusic.player.ui.components.CoverArtImage
import com.algermusic.player.ui.components.SongRowItem
import com.algermusic.player.ui.theme.QqGreen
import com.algermusic.player.ui.viewmodel.QqAlbumDetailUiState
import com.algermusic.player.ui.viewmodel.QqArtistDetailUiState
import com.algermusic.player.ui.viewmodel.QqRadioDetailUiState

@Composable
fun QqArtistDetailScreen(
    state: QqArtistDetailUiState,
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
    val artist = state.artist
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(
            title = artist?.name ?: "QQ 歌手详情",
            badgeText = "QQ音乐",
            badgeColor = QqGreen,
            onBack = onBack
        )

        if (state.isLoading && state.songs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = QqGreen)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                if (artist != null) {
                    item(key = "qq_artist_hdr") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CoverArtImage(
                                model = artist.safePicUrl,
                                contentDescription = artist.name,
                                modifier = Modifier
                                    .size(84.dp)
                                    .clip(CircleShape)
                                    .border(1.dp, QqGreen.copy(alpha = 0.35f), CircleShape),
                                cornerRadius = 42.dp
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = artist.name,
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "热门单曲 · ${state.songs.size} 首",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (state.songs.isNotEmpty()) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { onPlaySong(state.songs.first(), state.songs) },
                                            colors = ButtonDefaults.buttonColors(containerColor = QqGreen),
                                            shape = RoundedCornerShape(16.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text("播放全部", fontSize = 12.sp)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val shuffled = state.songs.shuffled()
                                                shuffled.firstOrNull()?.let { onPlaySong(it, shuffled) }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Icon(Icons.Filled.Shuffle, contentDescription = null, tint = QqGreen, modifier = Modifier.size(15.dp))
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text("随机", fontSize = 12.sp, color = QqGreen)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                itemsIndexed(state.songs, key = { idx, s -> "qa_${idx}_${s.id}" }) { idx, song ->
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
                        onSwitchSource = { onSwitchSource(song) }
                    )
                }
            }
        }
    }
}

@Composable
fun QqAlbumDetailScreen(
    state: QqAlbumDetailUiState,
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
    val album = state.album
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AlgerTopBar(
            title = album?.name ?: "QQ 专辑详情",
            badgeText = "QQ专辑",
            badgeColor = QqGreen,
            onBack = onBack
        )

        if (state.isLoading && state.songs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = QqGreen)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                if (album != null) {
                    item(key = "qq_album_hdr") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CoverArtImage(
                                model = album.safePicUrl,
                                contentDescription = album.name,
                                modifier = Modifier.size(92.dp),
                                cornerRadius = 16.dp
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = album.name,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (album.artistName.isNotBlank()) {
                                    Text(
                                        text = album.artistName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    text = "共 ${state.songs.size} 首曲目",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (state.songs.isNotEmpty()) {
                                    Button(
                                        onClick = { onPlaySong(state.songs.first(), state.songs) },
                                        colors = ButtonDefaults.buttonColors(containerColor = QqGreen),
                                        shape = RoundedCornerShape(16.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text("播放整张专辑", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                itemsIndexed(state.songs, key = { idx, s -> "qal_${idx}_${s.id}" }) { idx, song ->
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
                        onSwitchSource = { onSwitchSource(song) }
                    )
                }
            }
        }
    }
}

@Composable
fun QqRadioDetailScreen(
    state: QqRadioDetailUiState,
    currentSongId: String?,
    isPlaying: Boolean,
    isFavorite: (String) -> Boolean,
    onBack: () -> Unit,
    onRefreshBatch: () -> Unit,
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
            title = radio?.name ?: "场景电台",
            badgeText = radio?.category?.takeIf { it.isNotBlank() } ?: "电台",
            badgeColor = QqGreen,
            onBack = onBack,
            actions = {
                IconButton(onClick = onRefreshBatch) {
                    Icon(Icons.Filled.Refresh, contentDescription = "换一批", tint = QqGreen)
                }
            }
        )

        if (state.isLoading && state.songs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = QqGreen)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 116.dp)
            ) {
                if (radio != null) {
                    item(key = "qq_radio_hdr") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CoverArtImage(
                                model = radio.safePicUrl,
                                contentDescription = radio.name,
                                modifier = Modifier.size(88.dp),
                                cornerRadius = 16.dp
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = radio.name,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${radio.category.ifBlank { "QQ 场景电台" }} · ${state.songs.size} 首推荐",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (state.songs.isNotEmpty()) {
                                        Button(
                                            onClick = { onPlaySong(state.songs.first(), state.songs) },
                                            colors = ButtonDefaults.buttonColors(containerColor = QqGreen),
                                            shape = RoundedCornerShape(16.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text("播放电台", fontSize = 12.sp)
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = onRefreshBatch,
                                        shape = RoundedCornerShape(16.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Filled.Refresh, contentDescription = null, tint = QqGreen, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text("换一批", fontSize = 12.sp, color = QqGreen)
                                    }
                                }
                            }
                        }
                    }
                }

                itemsIndexed(state.songs, key = { idx, s -> "qr_${idx}_${s.id}" }) { idx, song ->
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
                        onSwitchSource = { onSwitchSource(song) }
                    )
                }
            }
        }
    }
}
