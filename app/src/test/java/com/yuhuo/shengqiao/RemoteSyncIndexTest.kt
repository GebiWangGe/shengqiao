package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.data.DavConfig
import com.yuhuo.shengqiao.data.Recording
import com.yuhuo.shengqiao.data.hash
import com.yuhuo.shengqiao.sync.MarkdownExport
import com.yuhuo.shengqiao.sync.RemoteNames
import com.yuhuo.shengqiao.sync.RemoteSyncIndex
import com.yuhuo.shengqiao.sync.SyncService
import com.yuhuo.shengqiao.sync.WebDav
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

class RemoteSyncIndexTest {
    private val idA = "a".repeat(40)
    private val digestA = "1".repeat(64)
    private val noteSha = "2".repeat(64)

    private fun recording(
        id: String = idA,
        title: String = "周会记录",
        transcript: String = "[00:00:01] 说话人1\n第一句",
        transcriptJson: String = "{\"sentences\":[\"第一句\"]}",
        summary: String = "会议摘要",
        metadata: String = "{\"title\":\"$title\"}",
        modifiedAt: Long = 1_000_000L
    ) = Recording(
        id = id, title = title, path = "/storage/emulated/0/Android/data/com.android.soundrecorder/files/$title.mp3",
        size = 1024, duration = 60, created = Instant.parse("2026-10-13T03:00:00Z").toEpochMilli(),
        transcript = transcript, transcriptJson = transcriptJson, summary = summary, metadata = metadata,
        available = true, sourceId = id, contentSha256 = digestA, modifiedAt = modifiedAt
    )

    private fun entryFor(r: Recording, noteDestination: String): JSONObject {
        val names = JSONObject(RemoteNames.files(r).toString())
            .put("metadata", "metadata.json").put("manifest", "manifest.json")
        val transcriptJsonHash = r.transcriptHash
        val transcriptTextHash = if (transcriptJsonHash.isEmpty()) "" else hash(r.transcript)
        val hasTranscript = r.transcript.isNotBlank()
        val obsidian = if (hasTranscript) {
            JSONObject().put("destination", noteDestination)
                .put("fingerprint", MarkdownExport.fingerprint(r, noteDestination))
                .put("path", MarkdownExport.path(r))
                .put("sha256", noteSha).put("bytes", 128L)
        } else {
            JSONObject().put("destination", noteDestination)
                .put("fingerprint", "").put("path", "").put("sha256", "").put("bytes", 0L)
        }
        return JSONObject().put("schemaVersion", 1).put("recordingId", r.id).put("remoteDirectory", r.id)
            .put("title", r.title).put("sourceSha1", r.sourceId).put("sourceModifiedAt", r.modifiedAt)
            .put("contentSha256", r.contentSha256).put("files", names)
            .put("hashes", JSONObject().put("audio", r.contentSha256)
                .put("transcriptJson", transcriptJsonHash).put("transcriptText", transcriptTextHash)
                .put("summary", r.summaryHash).put("metadata", r.metadataHash))
            .put("bytes", JSONObject().put("audio", r.size)
                .put("transcriptJson", if (transcriptJsonHash.isEmpty()) 0L else r.transcriptJson.toByteArray(Charsets.UTF_8).size.toLong())
                .put("transcriptText", if (transcriptTextHash.isEmpty()) 0L else r.transcript.toByteArray(Charsets.UTF_8).size.toLong())
                .put("summary", if (r.summaryHash.isEmpty()) 0L else r.summary.toByteArray(Charsets.UTF_8).size.toLong())
                .put("metadata", r.metadata.toByteArray(Charsets.UTF_8).size.toLong()))
            .put("obsidian", obsidian).put("completedAt", 2_000_000L)
    }

    @Test fun `formatBatchSummary separates synced count from index hits clearly`() {
        assertEquals(
            "同步结束 · 共 175 条已同步（本次同步 72 条，索引命中 103 条） · 22 条缺少转写",
            SyncService.formatBatchSummary(ok = 175, syncedNow = 72, indexHits = 103, missing = 22, skipped = 0, failures = 0)
        )
        assertEquals(
            "同步结束 · 共 175 条已同步（全部命中远程索引，无需上传） · 22 条缺少转写",
            SyncService.formatBatchSummary(ok = 175, syncedNow = 0, indexHits = 175, missing = 22, skipped = 0, failures = 0)
        )
        assertEquals(
            "同步结束 · 共 175 条已同步（本次同步 175 条）",
            SyncService.formatBatchSummary(ok = 175, syncedNow = 175, indexHits = 0, missing = 0, skipped = 0, failures = 0)
        )
        assertEquals(
            "同步结束 · 共 173 条已同步（本次同步 70 条，索引命中 103 条） · 2 条失败 · 1 条暂缓 · 22 条缺少转写",
            SyncService.formatBatchSummary(ok = 173, syncedNow = 70, indexHits = 103, missing = 22, skipped = 1, failures = 2)
        )
        assertEquals(
            "同步结束 · 共 0 条已同步 · 2 条暂缓",
            SyncService.formatBatchSummary(ok = 0, syncedNow = 0, indexHits = 0, missing = 0, skipped = 2, failures = 0)
        )
    }

    @Test fun `mismatchReason returns null on exact match and identifies diverging field`() {
        val index = RemoteSyncIndex()
        val noteDest = hash("https://nas.example/dav\nuser\nobsidian/小米录音")
        val r = recording()
        val entry = entryFor(r, noteDest)

        assertNull(index.mismatchReason(entry, r, r.id, r.size, r.modifiedAt, r.contentSha256, noteDest))
        assertTrue(index.matches(entry, r, r.id, r.size, r.modifiedAt, r.contentSha256, noteDest))

        val withoutTranscript = recording(transcript = "", transcriptJson = "", summary = "")
        val noTranscriptEntry = entryFor(withoutTranscript, noteDest)
        assertNull(index.mismatchReason(noTranscriptEntry, withoutTranscript, withoutTranscript.id,
            withoutTranscript.size, withoutTranscript.modifiedAt, withoutTranscript.contentSha256, noteDest))

        assertEquals(
            "sourceModifiedAt",
            index.mismatchReason(entry, r, r.id, r.size, r.modifiedAt + 1000L, r.contentSha256, noteDest)
        )
        val alteredMetadata = JSONObject(entry.toString()).apply {
            getJSONObject("hashes").put("metadata", "f".repeat(64))
        }
        assertEquals(
            "hashes.metadata",
            index.mismatchReason(alteredMetadata, r, r.id, r.size, r.modifiedAt, r.contentSha256, noteDest)
        )
        assertFalse(index.matches(alteredMetadata, r, r.id, r.size, r.modifiedAt, r.contentSha256, noteDest))
    }

    @Test fun `deferred index flushes cleanly with fresh WebDav after earlier upload token is cancelled`() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(server.url("/").toString(), folder = "/shengqiao", allowHttp = true, obsidianFolder = "/obsidian/小米录音")
            val r = recording()
            val entry = entryFor(r, config.obsidianDestination)

            val uploadCancel = AtomicBoolean(false)
            val uploadDav = WebDav(config, uploadCancel)
            val index = RemoteSyncIndex(deferWrites = true)
            index.put(uploadDav, r.id, entry)
            uploadCancel.set(true) // Simulate preemption or user stop after an item finished.

            assertTrue(index.hasPendingChanges())
            val flushDav = WebDav(config, AtomicBoolean(false))
            index.flush(flushDav)
            assertFalse(index.hasPendingChanges())

            val reloaded = RemoteSyncIndex(deferWrites = true)
            val persisted = reloaded.entry(WebDav(config), r.id)
            assertNull(reloaded.mismatchReason(persisted!!, r, r.id, r.size, r.modifiedAt, r.contentSha256, config.obsidianDestination))
        }
    }
}
