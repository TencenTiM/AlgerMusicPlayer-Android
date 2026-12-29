package com.algermusic.player.data.local

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 跨端 WebDAV 无损增量合并器（对齐 iOS v1.8.50 WebDavSyncMerger）：
 * - 7 类键值集合按 updatedAtMs 与 30 天软删除墓碑逐 key 合并，支持删除后重新添加“复活”；
 * - 过期超过 30 天的墓碑自动清理；
 * - 听歌统计单调并集合并（playCount / totalSeconds / lastPlayedAtMs / hourlySeconds / sourceSeconds / totalSessions 均取 max）。
 */
object WebDavSyncMerger {
    const val TOMBSTONE_RETENTION_MS: Long = 30L * 24 * 3600 * 1000L

    data class CollectionMergeResult<T>(
        val items: Map<String, T>,
        val tombstones: Map<String, Long>
    )

    fun <T> mergeCollection(
        localItems: Map<String, T>,
        localTombs: Map<String, Long>,
        remoteItems: Map<String, T>,
        remoteTombs: Map<String, Long>,
        timestampOf: (T) -> Long,
        nowMs: Long = System.currentTimeMillis()
    ): CollectionMergeResult<T> {
        val allKeys = LinkedHashSet<String>(localItems.size + remoteItems.size + localTombs.size + remoteTombs.size)
        allKeys.addAll(localItems.keys)
        allKeys.addAll(remoteItems.keys)
        allKeys.addAll(localTombs.keys)
        allKeys.addAll(remoteTombs.keys)

        val outItems = linkedMapOf<String, T>()
        val outTombs = linkedMapOf<String, Long>()

        for (key in allKeys) {
            val bestTomb = maxOf(localTombs[key] ?: 0L, remoteTombs[key] ?: 0L)
            val lItem = localItems[key]
            val rItem = remoteItems[key]

            val winner: T? = when {
                lItem != null && rItem != null -> {
                    val lTs = timestampOf(lItem)
                    val rTs = timestampOf(rItem)
                    if (rTs > lTs) rItem else lItem // 相等保留本地
                }
                lItem != null -> lItem
                else -> rItem
            }

            if (winner != null && timestampOf(winner) >= bestTomb) {
                outItems[key] = winner
            } else if (bestTomb > 0L && (nowMs - bestTomb) <= TOMBSTONE_RETENTION_MS) {
                outTombs[key] = bestTomb
            }
        }
        return CollectionMergeResult(outItems, outTombs)
    }

    private fun extractJsonUpdatedAt(el: JsonElement): Long {
        val obj = el as? JsonObject ?: return 0L
        return (obj["updatedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
    }

    fun mergeListeningStats(
        local: WebDavListeningStats,
        remote: WebDavListeningStats
    ): WebDavListeningStats {
        val mergedRecords = linkedMapOf<String, WebDavListeningStatRecord>()
        val allSongIds = LinkedHashSet<String>(local.records.size + remote.records.size)
        allSongIds.addAll(local.records.keys)
        allSongIds.addAll(remote.records.keys)
        for (sid in allSongIds) {
            val l = local.records[sid]
            val r = remote.records[sid]
            mergedRecords[sid] = when {
                l != null && r != null -> WebDavListeningStatRecord(
                    song = if (r.lastPlayedAtMs > l.lastPlayedAtMs && r.song != null) r.song else (l.song ?: r.song),
                    playCount = maxOf(l.playCount, r.playCount),
                    totalSeconds = maxOf(l.totalSeconds, r.totalSeconds),
                    lastPlayedAtMs = maxOf(l.lastPlayedAtMs, r.lastPlayedAtMs)
                )
                l != null -> l
                else -> r!!
            }
        }

        val mergedHourly = linkedMapOf<Int, Double>()
        for (h in (local.hourlySeconds.keys + remote.hourlySeconds.keys)) {
            mergedHourly[h] = maxOf(local.hourlySeconds[h] ?: 0.0, remote.hourlySeconds[h] ?: 0.0)
        }

        val mergedSource = linkedMapOf<String, Double>()
        for (src in (local.sourceSeconds.keys + remote.sourceSeconds.keys)) {
            mergedSource[src] = maxOf(local.sourceSeconds[src] ?: 0.0, remote.sourceSeconds[src] ?: 0.0)
        }

        return WebDavListeningStats(
            records = mergedRecords,
            hourlySeconds = mergedHourly,
            sourceSeconds = mergedSource,
            totalSessions = maxOf(local.totalSessions, remote.totalSessions)
        )
    }

    fun merge(
        local: WebDavSyncDocument,
        remote: WebDavSyncDocument?,
        deviceId: String,
        nowMs: Long = System.currentTimeMillis()
    ): WebDavSyncDocument {
        if (remote == null) {
            // 无远端时仍执行一次 30 天过期墓碑清理
            val empty = WebDavSyncDocument()
            return merge(local, empty, deviceId, nowMs)
        }

        val favs = mergeCollection(
            local.favorites, local.favoriteTombstones,
            remote.favorites, remote.favoriteTombstones,
            { it.updatedAtMs }, nowMs
        )
        val playlists = mergeCollection(
            local.localPlaylists, local.localPlaylistTombstones,
            remote.localPlaylists, remote.localPlaylistTombstones,
            { it.updatedAtMs }, nowMs
        )
        val smart = mergeCollection(
            local.customSmartPlaylists, local.smartPlaylistTombstones,
            remote.customSmartPlaylists, remote.smartPlaylistTombstones,
            ::extractJsonUpdatedAt, nowMs
        )
        val devEq = mergeCollection(
            local.deviceEQProfiles, local.deviceEQTombstones,
            remote.deviceEQProfiles, remote.deviceEQTombstones,
            ::extractJsonUpdatedAt, nowMs
        )
        val autoEq = mergeCollection(
            local.customAutoEQProfiles, local.autoEQTombstones,
            remote.customAutoEQProfiles, remote.autoEQTombstones,
            ::extractJsonUpdatedAt, nowMs
        )
        val lx = mergeCollection(
            local.lxScripts, local.lxScriptTombstones,
            remote.lxScripts, remote.lxScriptTombstones,
            { it.updatedAtMs }, nowMs
        )
        val bookmarks = mergeCollection(
            local.trackBookmarks, local.bookmarkTombstones,
            remote.trackBookmarks, remote.bookmarkTombstones,
            ::extractJsonUpdatedAt, nowMs
        )
        val stats = mergeListeningStats(local.listeningStats, remote.listeningStats)

        return WebDavSyncDocument(
            schemaVersion = 1,
            deviceId = deviceId,
            updatedAtMs = nowMs,
            favorites = favs.items,
            favoriteTombstones = favs.tombstones,
            localPlaylists = playlists.items,
            localPlaylistTombstones = playlists.tombstones,
            customSmartPlaylists = smart.items,
            smartPlaylistTombstones = smart.tombstones,
            deviceEQProfiles = devEq.items,
            deviceEQTombstones = devEq.tombstones,
            customAutoEQProfiles = autoEq.items,
            autoEQTombstones = autoEq.tombstones,
            lxScripts = lx.items,
            lxScriptTombstones = lx.tombstones,
            trackBookmarks = bookmarks.items,
            bookmarkTombstones = bookmarks.tombstones,
            listeningStats = stats
        )
    }
}
