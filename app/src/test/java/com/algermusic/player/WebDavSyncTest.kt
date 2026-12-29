package com.algermusic.player

import com.algermusic.player.data.local.SyncedLxScriptEntry
import com.algermusic.player.data.local.SyncedSongEntry
import com.algermusic.player.data.local.WebDavAutoSyncManager
import com.algermusic.player.data.local.WebDavDecodeResult
import com.algermusic.player.data.local.WebDavListeningStatRecord
import com.algermusic.player.data.local.WebDavListeningStats
import com.algermusic.player.data.local.WebDavSyncCodec
import com.algermusic.player.data.local.WebDavSyncDocument
import com.algermusic.player.data.local.WebDavSyncMerger
import com.algermusic.player.model.CustomPlaylist
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.model.SongItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class WebDavSyncTest {

    @Test
    fun `AGZ1 raw-DEFLATE codec compresses payloads above 64KB and round-trips cleanly`() {
        val smallDoc = WebDavSyncDocument(
            schemaVersion = 1,
            deviceId = "dev-a",
            updatedAtMs = 1_798_500_000_000L
        )
        val (smallBytes, smallCompressed) = WebDavSyncCodec.encodeDocument(smallDoc)
        assertFalse(smallCompressed)
        assertFalse(WebDavSyncCodec.hasAgz1Magic(smallBytes))

        // Build > 64KB payload (e.g. multiple LX scripts)
        val bigContent = "console.log('alger_webdav_sync_payload');\n".repeat(2500)
        val largeDoc = smallDoc.copy(
            lxScripts = mapOf(
                "s1" to SyncedLxScriptEntry(
                    script = LxScriptItem(id = "s1", name = "BigScript", scriptContent = bigContent),
                    updatedAtMs = 1_798_500_000_000L
                )
            )
        )
        val (framedBytes, wasCompressed) = WebDavSyncCodec.encodeDocument(largeDoc)
        assertTrue(wasCompressed)
        assertTrue(WebDavSyncCodec.hasAgz1Magic(framedBytes))
        assertTrue(framedBytes.size < bigContent.length)

        val decoded = WebDavSyncCodec.decodeDocument(framedBytes)
        assertTrue(decoded is WebDavDecodeResult.Parsed)
        val parsed = (decoded as WebDavDecodeResult.Parsed)
        assertTrue(parsed.wasCompressed)
        assertEquals("BigScript", parsed.document.lxScripts["s1"]?.script?.name)
        assertEquals(bigContent, parsed.document.lxScripts["s1"]?.script?.scriptContent)
    }

    @Test
    fun `decodeDocument parses Swift alternating array hourlySeconds and handles HTML or corrupted JSON`() {
        val iosJson = """
            {
              "schemaVersion": 1,
              "deviceId": "ios-iphone-16",
              "updatedAtMs": 1798500000000,
              "listeningStats": {
                "records": {},
                "hourlySeconds": [0, 120.5, 22, 600.0],
                "sourceSeconds": { "nas": 1800.0, "online": 400.0 },
                "totalSessions": 25
              }
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val parsed = WebDavSyncCodec.decodeDocument(iosJson) as WebDavDecodeResult.Parsed
        assertEquals(120.5, parsed.document.listeningStats.hourlySeconds[0]!!, 0.001)
        assertEquals(600.0, parsed.document.listeningStats.hourlySeconds[22]!!, 0.001)
        assertEquals(25, parsed.document.listeningStats.totalSessions)

        // Truncated / corrupted JSON from interrupted transfer -> self-heal
        val corrupted = """{"schemaVersion":1,"favorites":{"123":{"song":{"id":"123"""".toByteArray(StandardCharsets.UTF_8)
        assertTrue(WebDavSyncCodec.decodeDocument(corrupted) is WebDavDecodeResult.EmptyOrCorruptedSelfHeal)

        // Login HTML page -> explicit auth error
        val loginHtml = "<!DOCTYPE html><html><head><title>Sign In</title></head><body>Login</body></html>"
            .toByteArray(StandardCharsets.UTF_8)
        assertTrue(WebDavSyncCodec.decodeDocument(loginHtml) is WebDavDecodeResult.HtmlAuthError)

        // 404 HTML page -> self-heal
        val notFoundHtml = "<html><head><title>404 Not Found</title></head><body>404 Not Found</body></html>"
            .toByteArray(StandardCharsets.UTF_8)
        assertTrue(WebDavSyncCodec.decodeDocument(notFoundHtml) is WebDavDecodeResult.EmptyOrCorruptedSelfHeal)
    }

    @Test
    fun `WebDavSyncMerger handles LWW timestamps, 30-day tombstones, resurrection, passthrough buckets and stats`() {
        val now = 2_000_000_000_000L
        val oldExpiredTomb = now - WebDavSyncMerger.TOMBSTONE_RETENTION_MS - 10_000L
        val recentTomb = now - 3_600_000L

        val song1 = SongItem(id = "1", name = "Song 1")
        val song2 = SongItem(id = "2", name = "Song 2")
        val song3 = SongItem(id = "3", name = "Song 3 Resurrected")

        val local = WebDavSyncDocument(
            schemaVersion = 1,
            deviceId = "android-1",
            updatedAtMs = now,
            favorites = mapOf(
                "1" to SyncedSongEntry(song1, updatedAtMs = now - 5_000_000L), // older than remote tomb -> deleted
                "3" to SyncedSongEntry(song3, updatedAtMs = now - 1_000L) // newer than remote tomb -> resurrected!
            ),
            favoriteTombstones = mapOf(
                "expired_song" to oldExpiredTomb // > 30 days -> pruned
            ),
            localPlaylists = mapOf(
                "p1" to CustomPlaylist(id = "p1", name = "Local Old", updatedAtMs = now - 10_000L)
            ),
            listeningStats = WebDavListeningStats(
                records = mapOf("1" to WebDavListeningStatRecord(song1, playCount = 5, totalSeconds = 600.0, lastPlayedAtMs = now - 2000)),
                hourlySeconds = mapOf(22 to 300.0),
                sourceSeconds = mapOf("nas" to 1000.0),
                totalSessions = 10
            )
        )

        val remote = WebDavSyncDocument(
            schemaVersion = 1,
            deviceId = "ios-1",
            updatedAtMs = now,
            favorites = mapOf(
                "2" to SyncedSongEntry(song2, updatedAtMs = now - 2_000L)
            ),
            favoriteTombstones = mapOf(
                "1" to recentTomb,
                "3" to recentTomb
            ),
            localPlaylists = mapOf(
                "p1" to CustomPlaylist(id = "p1", name = "iOS Newer", updatedAtMs = now - 1_000L)
            ),
            customSmartPlaylists = mapOf(
                "sp1" to buildJsonObject {
                    put("id", "sp1")
                    put("name", "iOS Smart Playlist")
                    put("updatedAtMs", now - 500L)
                }
            ),
            listeningStats = WebDavListeningStats(
                records = mapOf("1" to WebDavListeningStatRecord(song1, playCount = 12, totalSeconds = 1800.0, lastPlayedAtMs = now - 500)),
                hourlySeconds = mapOf(22 to 600.0, 9 to 120.0),
                sourceSeconds = mapOf("nas" to 1800.0, "online" to 200.0),
                totalSessions = 25
            )
        )

        val merged = WebDavSyncMerger.merge(local, remote, deviceId = "android-1", nowMs = now)

        // Song 1 deleted by newer remote tombstone, tombstone retained (< 30d)
        assertFalse(merged.favorites.containsKey("1"))
        assertEquals(recentTomb, merged.favoriteTombstones["1"])

        // Song 2 pulled from remote
        assertTrue(merged.favorites.containsKey("2"))

        // Song 3 resurrected because local updatedAtMs >= remote tombstone, tombstone dropped
        assertTrue(merged.favorites.containsKey("3"))
        assertFalse(merged.favoriteTombstones.containsKey("3"))

        // Expired tombstone > 30 days pruned
        assertFalse(merged.favoriteTombstones.containsKey("expired_song"))

        // Playlist LWW winner is iOS Newer
        assertEquals("iOS Newer", merged.localPlaylists["p1"]?.name)

        // iOS Smart Playlist preserved losslessly
        assertTrue(merged.customSmartPlaylists.containsKey("sp1"))

        // Listening stats merged monotonically
        assertEquals(12, merged.listeningStats.records["1"]?.playCount)
        assertEquals(1800.0, merged.listeningStats.records["1"]?.totalSeconds ?: 0.0, 0.001)
        assertEquals(600.0, merged.listeningStats.hourlySeconds[22] ?: 0.0, 0.001)
        assertEquals(120.0, merged.listeningStats.hourlySeconds[9] ?: 0.0, 0.001)
        assertEquals(25, merged.listeningStats.totalSessions)
    }

    @Test
    fun `buildRemoteUrl safely percent-encodes Chinese directory names and preserves subpath`() {
        val url = WebDavAutoSyncManager.buildRemoteUrl(
            serverUrl = "https://192.168.10.6:5006/dav",
            relativePath = "/备份目录/我的音乐/AlgerMusicPlayer_IncrementalSync_v1.json",
            trailingSlash = false
        )
        assertTrue(url.startsWith("https://192.168.10.6:5006/dav/"))
        assertTrue(url.endsWith("/AlgerMusicPlayer_IncrementalSync_v1.json"))
        assertFalse(url.contains("/dav/dav/"))
        assertFalse(url.contains("备份目录")) // must be percent-encoded
    }
}
