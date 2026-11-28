package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.data.DavConfig
import com.yuhuo.shengqiao.data.DeletedRecord
import com.yuhuo.shengqiao.data.Recording
import com.yuhuo.shengqiao.data.SyncMark
import com.yuhuo.shengqiao.sync.ObsidianSync
import com.yuhuo.shengqiao.sync.RemoteDelete
import com.yuhuo.shengqiao.sync.RemoteNames
import com.yuhuo.shengqiao.sync.RemoteSyncIndex
import com.yuhuo.shengqiao.sync.WebDav
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class RemoteDeleteTest {
    private val idA = "a".repeat(40)
    private val idB = "b".repeat(40)
    private val digestA = "1".repeat(64)

    private fun recording(
        id: String = idA,
        title: String = "周会记录",
        transcript: String = "[00:00:01] 说话人1\n第一句",
        transcriptJson: String = "{\"sentences\":[\"第一句\"]}",
        summary: String = "会议摘要",
        metadata: String = "{\"title\":\"$title\"}",
        contentSha256: String = digestA
    ) = Recording(
        id = id, title = title, path = "/storage/emulated/0/Android/data/com.android.soundrecorder/files/$title.mp3",
        size = 1024, duration = 60, created = Instant.parse("2026-10-13T03:00:00Z").toEpochMilli(),
        transcript = transcript, transcriptJson = transcriptJson, summary = summary, metadata = metadata,
        available = true, sourceId = id, contentSha256 = contentSha256, modifiedAt = 1_000_000L
    )

    @Test fun `remote delete removes main directory obsidian note and index entry while keeping other records untouched`() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(server.url("/").toString(), folder = "/shengqiao", allowHttp = true, obsidianFolder = "/obsidian/小米录音")
            val mainDav = WebDav(config)
            val obsDav = WebDav(config.obsidianConfig)
            val rA = recording(idA, "周会记录")
            val rB = recording(idB, "保留录音", contentSha256 = "2".repeat(64))

            // Populate main directory files for A and B.
            val namesA = RemoteNames.files(rA)
            disk.put("/shengqiao/$idA/${namesA.getString("audio")}", "audio-a")
            disk.put("/shengqiao/$idA/${namesA.getString("transcriptText")}", rA.transcript)
            disk.put("/shengqiao/$idA/${namesA.getString("transcriptJson")}", rA.transcriptJson)
            disk.put("/shengqiao/$idA/${namesA.getString("summary")}", rA.summary)
            disk.put("/shengqiao/$idA/metadata.json", rA.metadata)
            disk.put("/shengqiao/$idA/manifest.json", JSONObject()
                .put("schemaVersion", 2).put("recordingId", idA).put("files", namesA)
                .put("audio", JSONObject().put("file", namesA.getString("audio"))).toString())

            val namesB = RemoteNames.files(rB)
            disk.put("/shengqiao/$idB/${namesB.getString("audio")}", "audio-b")
            disk.put("/shengqiao/$idB/manifest.json", JSONObject()
                .put("schemaVersion", 2).put("recordingId", idB).put("files", namesB)
                .put("audio", JSONObject().put("file", namesB.getString("audio"))).toString())

            // Populate Obsidian notes: a manual user note + A's synced note (suffixed) + B's synced note.
            disk.put("/obsidian/小米录音/202610/周会记录.md", "用户手写笔记")
            ObsidianSync(obsDav, config.obsidianDestination).upload(rA)
            ObsidianSync(obsDav, config.obsidianDestination).upload(rB)
            assertTrue(disk.has("/obsidian/小米录音/202610/周会记录-$idA.md"))
            assertTrue(disk.has("/obsidian/小米录音/.shengqiao/$idA.json"))

            // Populate remote index containing both A and B.
            val index = RemoteSyncIndex(deferWrites = false)
            index.put(mainDav, idA, JSONObject().put("schemaVersion", 1).put("recordingId", idA))
            index.put(mainDav, idB, JSONObject().put("schemaVersion", 1).put("recordingId", idB))

            RemoteDelete.deleteRecording(rA, SyncMark(audio = digestA, remoteId = idA), mainDav, obsDav, config.obsidianDestination)

            // All files for A in main dir and Obsidian are removed, directory DELETE was issued, and index no longer has A.
            assertTrue(disk.files.keys.none { it.startsWith("/shengqiao/$idA/") })
            assertTrue(disk.requests.any { it.first == "DELETE" && it.second == "/shengqiao/$idA/" })
            assertFalse(disk.has("/obsidian/小米录音/202610/周会记录-$idA.md"))
            assertFalse(disk.has("/obsidian/小米录音/.shengqiao/$idA.json"))
            val updatedIndex = mainDav.readJson(RemoteSyncIndex.PATH)!!
            assertFalse(updatedIndex.getJSONObject("records").has(idA))
            assertTrue(updatedIndex.getJSONObject("records").has(idB))

            // Manual user note and B's synced files remain intact.
            assertEquals("用户手写笔记", String(disk.files["/obsidian/小米录音/202610/周会记录.md"]!!))
            assertTrue(disk.has("/shengqiao/$idB/${namesB.getString("audio")}"))
            assertTrue(disk.has("/obsidian/小米录音/202610/保留录音.md"))
        }
    }

    @Test fun `remote delete aborts when remote directory belongs to another recording`() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(server.url("/").toString(), folder = "/shengqiao", allowHttp = true, obsidianFolder = "/obsidian/小米录音")
            val mainDav = WebDav(config)
            val obsDav = WebDav(config.obsidianConfig)
            val rA = recording(idA)
            disk.put("/shengqiao/$idA/manifest.json", JSONObject().put("recordingId", idB).toString())
            disk.put("/shengqiao/$idA/周会记录.mp3", "do-not-delete")

            assertThrows(IllegalStateException::class.java) {
                RemoteDelete.deleteRecording(rA, SyncMark(remoteId = idA), mainDav, obsDav, config.obsidianDestination)
            }
            assertTrue(disk.has("/shengqiao/$idA/周会记录.mp3"))
            assertTrue(disk.requests.none { it.first == "DELETE" })
        }
    }

    @Test fun `remote delete is idempotent for never-synced records and cleans partial rename journals`() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(server.url("/").toString(), folder = "/shengqiao", allowHttp = true, obsidianFolder = "/obsidian/小米录音")
            val mainDav = WebDav(config)
            val obsDav = WebDav(config.obsidianConfig)
            val rA = recording(idA)

            // Never-synced: all 404, should succeed and never create an empty .shengqiao-index.json.
            RemoteDelete.deleteRecording(rA, SyncMark(), mainDav, obsDav, config.obsidianDestination)
            assertFalse(disk.has("/shengqiao/${RemoteSyncIndex.PATH}"))

            // Interrupted rename journal in both main and Obsidian directories.
            disk.put("/shengqiao/$idA/.rename.json", JSONObject().put("directory", idA)
                .put("moves", JSONArray().put(JSONObject().put("from", "old.mp3").put("to", "new.mp3").put("temporary", ".rename-1-audio"))).toString())
            disk.put("/shengqiao/$idA/.rename-1-audio", "tmp")
            disk.put("/obsidian/小米录音/.shengqiao/$idA.rename.json", JSONObject().put("id", idA)
                .put("from", "202610/old.md").put("to", "202610/new.md").put("temporary", ".shengqiao/$idA.moving").toString())
            disk.put("/obsidian/小米录音/.shengqiao/$idA.moving", "md-tmp")
            disk.put("/obsidian/小米录音/202610/old.md", "md-old")

            RemoteDelete.deleteRecording(rA, SyncMark(remoteId = idA), mainDav, obsDav, config.obsidianDestination)
            assertFalse(disk.has("/shengqiao/$idA/.rename.json"))
            assertFalse(disk.has("/shengqiao/$idA/.rename-1-audio"))
            assertFalse(disk.has("/obsidian/小米录音/.shengqiao/$idA.rename.json"))
            assertFalse(disk.has("/obsidian/小米录音/.shengqiao/$idA.moving"))
            assertFalse(disk.has("/obsidian/小米录音/202610/old.md"))
        }
    }

    @Test fun `deleted tombstone hides identical source and resurrects on rename transcript summary or audio change`() {
        val original = recording()
        val tombstone = DeletedRecord(
            id = original.id, sourceId = original.sourceId, path = original.path,
            size = original.size, modifiedAt = original.modifiedAt, contentSha256 = original.contentSha256,
            title = original.title, transcriptHash = original.transcriptHash,
            summaryHash = original.summaryHash, metadataHash = original.metadataHash
        )

        // Identical recording stays hidden.
        assertTrue(tombstone.matchesUnchanged(original))
        // Unavailable or temporarily deferred recording never resurrects as a broken/zombie entry.
        assertTrue(tombstone.matchesUnchanged(original.copy(available = false, contentSha256 = "")))
        assertTrue(tombstone.matchesUnchanged(original.copy(skipReason = "读取失败", contentSha256 = "")))

        // Renamed recording resurrects as new.
        assertFalse(tombstone.matchesUnchanged(original.copy(title = "周会记录-改名", metadata = "{\"title\":\"周会记录-改名\"}")))
        // Transcript edited or added resurrects as new.
        assertFalse(tombstone.matchesUnchanged(original.copy(transcript = "新转写", transcriptJson = "{\"sentences\":[\"新转写\"]}")))
        // Summary edited or added resurrects as new.
        assertFalse(tombstone.matchesUnchanged(original.copy(summary = "更新后的摘要")))
        // Audio content bytes changed resurrects as new.
        assertFalse(tombstone.matchesUnchanged(original.copy(contentSha256 = "9".repeat(64))))
    }

    @Test fun `batch remote delete shares deferred index and flushes once while keeping live recordings`() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(server.url("/").toString(), folder = "/shengqiao", allowHttp = true, obsidianFolder = "/obsidian/小米录音")
            val mainDav = WebDav(config)
            val obsDav = WebDav(config.obsidianConfig)
            val idC = "c".repeat(40)
            val rA = recording(idA, "失效1")
            val rB = recording(idB, "失效2", contentSha256 = "2".repeat(64))
            val rC = recording(idC, "有效保留", contentSha256 = "3".repeat(64))

            val seedIndex = RemoteSyncIndex(deferWrites = false)
            for (r in listOf(rA, rB, rC)) {
                val names = RemoteNames.files(r)
                disk.put("/shengqiao/${r.id}/${names.getString("audio")}", "audio-${r.id}")
                disk.put("/shengqiao/${r.id}/manifest.json", JSONObject()
                    .put("schemaVersion", 2).put("recordingId", r.id).put("files", names)
                    .put("audio", JSONObject().put("file", names.getString("audio"))).toString())
                ObsidianSync(obsDav, config.obsidianDestination).upload(r)
                seedIndex.put(mainDav, r.id, JSONObject().put("schemaVersion", 1).put("recordingId", r.id))
            }
            disk.requests.clear()

            val batchIndex = RemoteSyncIndex(deferWrites = true)
            RemoteDelete.deleteRecording(rA, SyncMark(remoteId = rA.id), mainDav, obsDav, config.obsidianDestination, batchIndex)
            RemoteDelete.deleteRecording(rB, SyncMark(remoteId = rB.id), mainDav, obsDav, config.obsidianDestination, batchIndex)
            assertTrue(batchIndex.hasPendingChanges())
            batchIndex.flush(mainDav)
            assertFalse(batchIndex.hasPendingChanges())

            // Deferred index should only write once (temporary upload + MOVE) across both deletions.
            val indexMoves = disk.requests.count { it.first == "MOVE" && it.second.contains("/.upload-") }
            assertEquals(1, indexMoves)
            assertTrue(disk.files.keys.none { it.startsWith("/shengqiao/$idA/") || it.startsWith("/shengqiao/$idB/") })
            assertFalse(disk.has("/obsidian/小米录音/202610/失效1.md"))
            assertFalse(disk.has("/obsidian/小米录音/202610/失效2.md"))
            assertTrue(disk.has("/shengqiao/$idC/有效保留.mp3"))
            assertTrue(disk.has("/obsidian/小米录音/202610/有效保留.md"))

            val finalIndex = mainDav.readJson(RemoteSyncIndex.PATH)!!.getJSONObject("records")
            assertFalse(finalIndex.has(idA))
            assertFalse(finalIndex.has(idB))
            assertTrue(finalIndex.has(idC))
        }
    }
}
