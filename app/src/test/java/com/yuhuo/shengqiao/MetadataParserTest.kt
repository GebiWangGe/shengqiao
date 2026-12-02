package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.data.MetadataParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class MetadataParserTest {
    private val id = "a".repeat(40)
    private fun record(key: String = id, name: String = "会议") = JSONObject()
        .put("sha1", key).put("displayName", name).put("filePath", "/storage/emulated/0/Android/data/com.android.soundrecorder/files/$name.mp3")
        .put("duration", 80).put("createTime", 1000).put("size", 100)
    private fun sentence(start: Long, content: String, key: String = id) = JSONObject()
        .put("recordSha1", key).put("content", content).put("timeLine", "[$start,${start + 500}]")
        .put("speaker", "说话人1").put("speakerId", 0).put("lyric", "[\"$content\"]")

    @Test fun `out of order segments stay linked and sorted with Unicode intact`() {
        val root = JSONObject().put("mRecordFileList", JSONArray().put(record()))
            .put("sentenceList", JSONArray().put(sentence(2000, "第二句"))
                .put(sentence(0, "第一句")).put(sentence(4, "游离文字", "b".repeat(40))))
        val result = MetadataParser.parse(root)
        assertEquals(1, result.recordings.size)
        assertEquals(1, result.orphanSentences)
        val r = result.recordings.single()
        assertTrue(r.transcript.indexOf("第一句") < r.transcript.indexOf("第二句"))
        assertEquals(0, JSONObject(r.transcriptJson).getJSONArray("sentences").getJSONObject(0).getLong("startMs"))
        assertTrue(r.transcript.contains("[00:00:02]"))
    }
    @Test fun `deleted and trash recordings are not resurrected by synchronization`() {
        val second = "b".repeat(40)
        val third = "c".repeat(40)
        val root = JSONObject().put("mRecordFileList", JSONArray().put(record()).put(record(second))
            .put(record(third).put("filePath", "/storage/emulated/0/Android/data/com.android.soundrecorder/files/.trash/x.mp3")))
            .put("mDeleteLocalRecordList", JSONArray().put(JSONObject().put("sha1", second)))
        assertEquals(listOf(id), MetadataParser.parse(root).recordings.map { it.id })
    }
    @Test fun `later transcription changes receipt while unchanged snapshot is stable`() {
        val root = JSONObject().put("mRecordFileList", JSONArray().put(record()))
        val first = MetadataParser.parse(root).recordings.single()
        assertEquals("", first.transcriptHash)
        root.put("sentenceList", JSONArray().put(sentence(0, "已转写")))
        val transcribed = MetadataParser.parse(root).recordings.single()
        assertNotEquals("", transcribed.transcriptHash)
        assertEquals(transcribed.transcriptHash, MetadataParser.parse(JSONObject(root.toString())).recordings.single().transcriptHash)
        root.getJSONArray("sentenceList").getJSONObject(0).put("content", "人工修订")
        assertNotEquals(transcribed.transcriptHash, MetadataParser.parse(root).recordings.single().transcriptHash)
        assertEquals(first.metadataHash, transcribed.metadataHash)
    }
    @Test fun `unexpected export format does not erase the previous local snapshot`() {
        assertThrows(IllegalArgumentException::class.java) { MetadataParser.parse(JSONObject()) }
    }

    @Test fun `streaming file parse matches DOM parse byte for byte with deletes escapes and nested noise`() {
        val second = "b".repeat(40)
        val deletedId = "c".repeat(40)
        val trashId = "d".repeat(40)
        val root = JSONObject()
            .put("ignoredNested", JSONObject().put("arr", JSONArray().put(1).put(true).put(JSONObject.NULL).put(JSONObject().put("k", "v"))))
            .put("sentenceList", JSONArray()
                .put(sentence(5000, "带引号\"反斜杠\\换行\n和表情\uD83C\uDF99\uFE0F", id).put("segId", 2).put("id", 9))
                .put(sentence(1000, "先说这句/斜杠", id).put("segId", 1).put("id", 3))
                .put(sentence(0, "", id).put("lyric", "[\"仅\",\"词\",\"组\"]").put("speaker", "").put("speakerId", 1))
                .put(sentence(0, "已删除录音残留转写", deletedId))
                .put(sentence(0, "孤立片段", "e".repeat(40))))
            .put("mSumaryList", JSONArray()
                .put(JSONObject().put("sha1", id).put("summaryResult", "摘要：\"重点\"\n第二行"))
                .put(JSONObject().put("sha1", deletedId).put("summaryResult", "已删摘要")))
            .put("mDeleteLocalRecordList", JSONArray().put(JSONObject().put("sha1", deletedId)))
            .put("mRecordFileList", JSONArray()
                .put(record(id, "会议/记录 \"1\"").put("createTime", 2000).put("size", 12345))
                .put(record(second, "无转写录音").put("createTime", 1500))
                .put(record(deletedId, "被删录音").put("createTime", 1800))
                .put(record(trashId, "回收站").put("filePath", "/storage/emulated/0/Android/data/com.android.soundrecorder/files/.trash/t.mp3")))
        val workDir = Files.createTempDirectory("shengqiao-stream-test").toFile()
        try {
            val file = File(workDir, "backup.json").apply { writeText("\uFEFF" + root.toString()) }
            assertTrue(MetadataParser.hasRequiredKeys(file))
            val expected = MetadataParser.parse(root)
            val actual = MetadataParser.parseFile(file, workDir)
            assertEquals(expected.orphanSentences, actual.orphanSentences)
            assertEquals(expected.deleted, actual.deleted)
            assertEquals(expected.recordings.size, actual.recordings.size)
            for (i in expected.recordings.indices) {
                val e = expected.recordings[i]
                val a = actual.recordings[i]
                assertEquals(e, a)
                assertEquals(e.transcriptHash, a.transcriptHash)
                assertEquals(e.metadataHash, a.metadataHash)
                assertEquals(e.summaryHash, a.summaryHash)
            }
            // No temporary bucket directory should remain after parsing finishes.
            assertEquals(listOf("backup.json"), workDir.listFiles()?.map { it.name })
        } finally { workDir.deleteRecursively() }
    }

    @Test fun `streaming parser handles empty list after deleting all recordings and multi-bucket large payload`() {
        val workDir = Files.createTempDirectory("shengqiao-buckets-test").toFile()
        try {
            val emptyFile = File(workDir, "empty.json").apply {
                writeText("{\"mRecordFileList\":[],\"sentenceList\":[],\"mDeleteLocalRecordList\":[{\"sha1\":\"$id\"}]}")
            }
            assertTrue(MetadataParser.hasRequiredKeys(emptyFile))
            val emptySnapshot = MetadataParser.parseFile(emptyFile, workDir)
            assertTrue(emptySnapshot.recordings.isEmpty())
            assertEquals(1, emptySnapshot.deleted)
            assertEquals(0, emptySnapshot.orphanSentences)

            // Build 80 recordings across all 32 buckets with a >20KB string crossing the 16KB reader buffer boundary.
            val records = JSONArray()
            val sentences = JSONArray()
            val longContent = "长转写段落，包含中文与标点。".repeat(1600)
            for (i in 0 until 80) {
                val key = (i + 1).toString(16).padStart(40, '0')
                records.put(record(key, "录音$i").put("createTime", 1000L + i))
                if (i % 2 == 0) {
                    sentences.put(sentence(0, if (i == 0) longContent else "第${i}条正文", key))
                }
            }
            val largeRoot = JSONObject().put("mRecordFileList", records).put("sentenceList", sentences)
            val largeFile = File(workDir, "large.json").apply { writeText(largeRoot.toString()) }
            val parsed = MetadataParser.parseFile(largeFile, workDir)
            assertEquals(80, parsed.recordings.size)
            assertEquals(40, parsed.recordings.count { it.transcript.isNotBlank() })
            val first = parsed.recordings.single { it.id == 1.toString(16).padStart(40, '0') }
            assertTrue(first.transcript.contains(longContent))

            // Cancellation stops staging cleanly and removes bucket directories.
            val cancelled = AtomicBoolean(true)
            assertThrows(InterruptedIOException::class.java) {
                MetadataParser.stage(largeFile, workDir, cancelled).close()
            }
            assertTrue(workDir.listFiles()?.none { it.name.startsWith("scan-buckets-") } == true)

            // Missing required keys fails fast.
            val invalid = File(workDir, "invalid.json").apply { writeText("{\"sentenceList\":[]}") }
            assertFalse(MetadataParser.hasRequiredKeys(invalid))
            assertThrows(IllegalArgumentException::class.java) { MetadataParser.parseFile(invalid, workDir) }
        } finally { workDir.deleteRecursively() }
    }
}
