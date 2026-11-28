package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.data.DeletedRecord
import com.yuhuo.shengqiao.data.Recording
import com.yuhuo.shengqiao.data.TranscriptSource
import com.yuhuo.shengqiao.data.TranscriptionConfig
import com.yuhuo.shengqiao.data.TranscriptionProvider
import com.yuhuo.shengqiao.sync.AudioChunk
import com.yuhuo.shengqiao.sync.AudioSegmenter
import com.yuhuo.shengqiao.sync.MarkdownExport
import com.yuhuo.shengqiao.sync.RemoteTranscriber
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

class RemoteTranscriberTest {
    private val sampleId = "a".repeat(40)

    @Test fun `provider config enforces minimax single default model and validates custom http guard`() {
        val minimaxEmpty = TranscriptionConfig(providerId = "minimax", apiKey = "")
        assertFalse(minimaxEmpty.configured)
        assertEquals("https://api.minimax.cn/v1/speech_to_text", minimaxEmpty.effectiveEndpoint)
        assertEquals("asr-1.0", minimaxEmpty.effectiveModel)

        val minimaxReady = TranscriptionConfig(providerId = "minimax", apiKey = "sk-test", model = "ignored-other")
        assertTrue(minimaxReady.configured)
        assertEquals("asr-1.0", minimaxReady.effectiveModel)
        assertEquals("remote:minimax", minimaxReady.sourceTag)

        val silicon = TranscriptionConfig(providerId = "siliconflow", apiKey = "sf-key", model = "TeleAI/TeleSpeechASR")
        assertTrue(silicon.configured)
        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions", silicon.effectiveEndpoint)
        assertEquals("TeleAI/TeleSpeechASR", silicon.effectiveModel)

        val groqDefault = TranscriptionConfig(providerId = "groq", apiKey = "gsk-key", model = "unknown-model")
        assertEquals("whisper-large-v3-turbo", groqDefault.effectiveModel)

        val customHttpBlocked = TranscriptionConfig(
            providerId = "custom", endpoint = "http://127.0.0.1:8000/v1/audio/transcriptions",
            apiKey = "", model = "whisper-1", allowHttp = false
        )
        assertThrows(IllegalArgumentException::class.java) { RemoteTranscriber(customHttpBlocked) }

        val customHttpAllowed = customHttpBlocked.copy(allowHttp = true)
        assertTrue(customHttpAllowed.configured)
        RemoteTranscriber(customHttpAllowed)

        assertFalse(TranscriptSource.isRemote(""))
        assertEquals("小米录音机", TranscriptSource.label(""))
        assertTrue(TranscriptSource.isRemote("remote:minimax"))
        assertEquals("远程 API（MiniMax）", TranscriptSource.label("remote:minimax"))
        assertEquals("API·MiniMax", TranscriptSource.shortLabel("remote:minimax"))
        assertEquals("远程 API（硅基流动）", TranscriptSource.label("remote:siliconflow"))
        assertEquals("API·Groq", TranscriptSource.shortLabel("remote:groq"))
    }

    @Test fun `silent wav and wav splitter preserve valid headers offsets and total pcm payload`() {
        val wavBytes = AudioSegmenter.silentWav(500)
        assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wavBytes, 8, 4, Charsets.US_ASCII))
        // 16000 Hz * 1 ch * 2 bytes * 0.5s = 16000 bytes PCM + 44 header
        assertEquals(44 + 16000, wavBytes.size)

        val dir = Files.createTempDirectory("wav-split-test").toFile()
        try {
            val threeSec = File(dir, "long.wav")
            threeSec.writeBytes(AudioSegmenter.silentWav(3000))
            val chunks = AudioSegmenter.splitWav(threeSec, maxDurationSeconds = 1, maxBytes = 1024 * 1024, workDir = dir)
            assertEquals(3, chunks.size)
            assertEquals(listOf(0L, 1000L, 2000L), chunks.map { it.offsetMs })
            assertEquals(listOf(1000L, 1000L, 1000L), chunks.map { it.durationMs })
            assertEquals(3 * 32000L, chunks.sumOf { it.file.length() - 44L })
            chunks.forEach {
                val head = it.file.readBytes().copyOfRange(0, 12)
                assertEquals("RIFF", String(head, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(head, 8, 4, Charsets.US_ASCII))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `mp3 frame splitter skips id3v2 splits cleanly on frame boundaries and reuses short files`() {
        val dir = Files.createTempDirectory("mp3-split-test").toFile()
        try {
            // MPEG1 Layer III, 128 kbps, 44100 Hz, no padding: 417 bytes/frame, 1152 samples (~26.122 ms/frame).
            val frame = ByteArray(417) { 0x55 }
            frame[0] = 0xFF.toByte()
            frame[1] = 0xFB.toByte()
            frame[2] = 0x90.toByte()
            frame[3] = 0x00.toByte()
            val id3 = ByteArray(20)
            id3[0] = 'I'.code.toByte(); id3[1] = 'D'.code.toByte(); id3[2] = '3'.code.toByte()
            id3[3] = 3; id3[9] = 10 // 10-byte payload after 10-byte header

            val mp3 = File(dir, "sample.mp3")
            val frameCount = 120 // ~3.13 seconds, 50,040 bytes of audio frames
            FileOutputStream(mp3).use { out ->
                out.write(id3)
                repeat(frameCount) { out.write(frame) }
            }

            // Split by duration: maxDurationSeconds = 1 (~38 frames per chunk -> 4 chunks).
            val byDuration = AudioSegmenter.splitMp3(mp3, maxDurationSeconds = 1, maxBytes = 10 * 1024 * 1024, workDir = dir)
            assertEquals(4, byDuration.size)
            assertEquals(frameCount * 417L, byDuration.sumOf { it.file.length() })
            assertEquals(0L, byDuration[0].offsetMs)
            assertTrue(byDuration[1].offsetMs in 980L..1010L)
            assertTrue(byDuration[2].offsetMs > byDuration[1].offsetMs)
            byDuration.forEach {
                assertTrue(it.file.length() % 417L == 0L)
                val first = it.file.readBytes()
                assertEquals(0xFF.toByte(), first[0])
                assertEquals(0xFB.toByte(), first[1])
                it.file.delete()
            }

            // When file fits inside both limits, original file is reused without leaving temp chunk files.
            val single = AudioSegmenter.splitMp3(mp3, maxDurationSeconds = 60, maxBytes = 10 * 1024 * 1024, workDir = dir)
            assertEquals(1, single.size)
            assertFalse(single.single().temporary)
            assertEquals(mp3, single.single().file)
            assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("chunk-") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `parseResponse and assembleResult avoid speaker zero collision and merge chunk offsets`() {
        val chunk1 = JSONObject().put(
            "segments", JSONArray()
                .put(JSONObject().put("start", 1.2).put("end", 4.5).put("speaker", 0).put("text", "你好，今天开始评审。"))
                .put(JSONObject().put("start", 5.0).put("end", 8.0).put("speaker", 1).put("text", "好的，我先汇报进度。"))
        )
        val chunk2 = JSONObject().put(
            "segments", JSONArray()
                .put(JSONObject().put("start", 2.0).put("end", 6.5).put("speaker", "SPEAKER_00").put("text", "第二段继续讨论。"))
        )
        val parsed = RemoteTranscriber.parseResponse(chunk1, offsetMs = 0L, chunkDurationMs = 450_000L) +
            RemoteTranscriber.parseResponse(chunk2, offsetMs = 450_000L, chunkDurationMs = 120_000L)
        assertEquals(3, parsed.size)
        assertEquals("说话人1", parsed[0].speaker)
        assertEquals("说话人2", parsed[1].speaker)
        assertEquals(0, parsed[0].speakerId)
        assertEquals(1, parsed[1].speakerId)
        assertEquals(452_000L, parsed[2].startMs)

        val assembled = RemoteTranscriber.assembleResult(sampleId, parsed, "remote:minimax", "asr-1.0")
        assertTrue(assembled.transcript.contains("[00:00:01] 说话人1\n你好，今天开始评审。"))
        assertTrue(assembled.transcript.contains("[00:00:05] 说话人2\n好的，我先汇报进度。"))
        assertTrue(assembled.transcript.contains("[00:07:32] 说话人1\n第二段继续讨论。"))
        val json = JSONObject(assembled.transcriptJson)
        assertEquals(1, json.getInt("schemaVersion"))
        assertEquals("remote:minimax", json.getString("transcriptSource"))
        assertEquals("asr-1.0", json.getString("model"))
        assertEquals(3, json.getJSONArray("sentences").length())

        // Plain-text response (SiliconFlow style)
        val plain = RemoteTranscriber.parseResponse(JSONObject().put("text", "纯文本识别结果"), 0L, 10_000L)
        val plainRes = RemoteTranscriber.assembleResult(sampleId, plain, "remote:siliconflow", "FunAudioLLM/SenseVoiceSmall")
        assertEquals("纯文本识别结果", plainRes.transcript)

        // Empty transcript fails fast instead of silently overwriting with blank.
        assertThrows(IllegalStateException::class.java) {
            RemoteTranscriber.assembleResult(sampleId, emptyList(), "remote:groq", "whisper-large-v3-turbo")
        }
    }

    @Test fun `transcribeChunks uploads multipart merges chunks falls back from verbose and detects api errors`() {
        val dir = Files.createTempDirectory("transcriber-http-test").toFile()
        MockWebServer().use { server ->
            try {
                // 1) testConnection succeeds and sends Bearer auth + WAV multipart
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":""}"""))
                val cfg = TranscriptionConfig(
                    providerId = "custom",
                    endpoint = server.url("/v1/audio/transcriptions").toString(),
                    apiKey = "secret-key-123",
                    model = "whisper-1",
                    allowHttp = true
                )
                RemoteTranscriber(cfg).testConnection(dir)
                val testReq = server.takeRequest()
                assertEquals("Bearer secret-key-123", testReq.getHeader("Authorization"))
                val testBody = testReq.body.readUtf8()
                assertTrue(testBody.contains("name=\"model\""))
                assertTrue(testBody.contains("whisper-1"))
                assertTrue(testBody.contains("filename=\"audio.wav\""))

                // 2) Two-chunk transcription: chunk 1 gets 400 on verbose_json -> falls back to json; chunk 2 returns verbose_json
                val c1 = File(dir, "c1.wav").apply { writeBytes(AudioSegmenter.silentWav(1000)) }
                val c2 = File(dir, "c2.wav").apply { writeBytes(AudioSegmenter.silentWav(1000)) }
                server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unsupported response_format verbose_json"}}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"第一段内容"}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody(
                    """{"segments":[{"start":1.0,"end":3.0,"text":"第二段内容"}]}"""
                ))
                val res = RemoteTranscriber(cfg).transcribeChunks(
                    listOf(
                        AudioChunk(c1, 0L, 60_000L, "audio/wav", "wav", true),
                        AudioChunk(c2, 60_000L, 60_000L, "audio/wav", "wav", true)
                    ),
                    sampleId
                )
                assertTrue(res.transcript.contains("第一段内容"))
                assertTrue(res.transcript.contains("[00:01:01]\n第二段内容"))
                assertEquals(3, server.requestCount - 1) // 1 fallback retry + 2 ok responses

                // 3) MiniMax-style HTTP 200 application error fails fast
                server.enqueue(MockResponse().setResponseCode(200).setBody(
                    """{"base_resp":{"status_code":1004,"status_msg":"invalid api key"}}"""
                ))
                val err = assertThrows(IllegalStateException::class.java) {
                    RemoteTranscriber(cfg).transcribeChunks(listOf(AudioChunk(c1, 0L, 1000L, "audio/wav", "wav", true)), sampleId)
                }
                assertTrue(err.message!!.contains("invalid api key"))

                // 4) HTTP 401 surfaces clear key error
                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad token"}}"""))
                val authErr = assertThrows(IllegalStateException::class.java) {
                    RemoteTranscriber(cfg).transcribeChunks(listOf(AudioChunk(c1, 0L, 1000L, "audio/wav", "wav", true)), sampleId)
                }
                assertTrue(authErr.message!!.contains("HTTP 401"))

                // 5) Pre-cancelled client aborts immediately without sending request
                val cancelToken = AtomicBoolean(true)
                assertThrows(java.io.InterruptedIOException::class.java) {
                    RemoteTranscriber(cfg, cancelToken).transcribeChunks(
                        listOf(AudioChunk(c1, 0L, 1000L, "audio/wav", "wav", true)), sampleId
                    )
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun `markdown export preserves legacy xiaomi format and tags remote transcripts`() {
        val base = Recording(
            id = sampleId, title = "产品讨论", path = "/rec/产品讨论.mp3", size = 2048, duration = 65,
            created = Instant.parse("2026-10-13T03:00:00Z").toEpochMilli(),
            transcript = "[00:00:01] 说话人1\n正文", transcriptJson = "{\"sentences\":[]}",
            summary = "", metadata = "{}"
        )
        val xiaomiMd = MarkdownExport.render(base)
        assertFalse(xiaomiMd.contains("transcript_source"))
        assertFalse(xiaomiMd.contains("转写来源"))

        val remote = base.copy(transcriptSource = "remote:minimax")
        val remoteMd = MarkdownExport.render(remote)
        assertTrue(remoteMd.contains("transcript_source: \"remote:minimax\""))
        assertTrue(remoteMd.contains("- 转写来源：远程 API（MiniMax）"))
        assertNotEquals(
            MarkdownExport.fingerprint(base, "dest"),
            MarkdownExport.fingerprint(remote, "dest")
        )
    }

    @Test fun `deleted remote transcript tombstone keeps unchanged xiaomi recording hidden`() {
        val original = Recording(
            id = sampleId, title = "会议", path = "/rec/会议.mp3", size = 1024, duration = 30, created = 1000,
            transcript = "小米自带转写", transcriptJson = "{\"sentences\":[\"小米自带转写\"]}",
            summary = "", metadata = "{\"title\":\"会议\"}", contentSha256 = "1".repeat(64)
        )
        val tombstone = DeletedRecord(
            id = original.id, sourceId = original.sourceId, path = original.path,
            size = original.size, modifiedAt = original.modifiedAt, contentSha256 = original.contentSha256,
            title = original.title, transcriptHash = DeletedRecord.REMOTE_TRANSCRIPT_SENTINEL,
            summaryHash = original.summaryHash, metadataHash = original.metadataHash
        )
        assertTrue(tombstone.matchesUnchanged(original))
        assertTrue(tombstone.matchesUnchanged(original.copy(transcript = "", transcriptJson = "{}")))
        assertFalse(tombstone.matchesUnchanged(original.copy(title = "改名后的会议")))
        assertFalse(tombstone.matchesUnchanged(original.copy(contentSha256 = "2".repeat(64))))
    }
}
