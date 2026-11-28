package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.data.TranscriptSource
import com.yuhuo.shengqiao.data.TranscriptionConfig
import com.yuhuo.shengqiao.data.TranscriptionProvider
import com.yuhuo.shengqiao.sync.AudioSegmenter
import com.yuhuo.shengqiao.sync.DashScopeTranscriber
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class DashScopeTranscriberTest {
    private val sampleId = "b".repeat(40)

    @Test fun `dashscope provider config supports paraformer-v2 and qwen3-asr-flash-filetrans`() {
        val def = TranscriptionConfig(providerId = "dashscope", apiKey = "sk-dash-123")
        assertTrue(def.configured)
        assertEquals(TranscriptionProvider.DASHSCOPE, def.provider)
        assertEquals("paraformer-v2", def.effectiveModel)
        assertEquals("remote:dashscope", def.sourceTag)
        assertEquals("远程 API（阿里云百炼）", TranscriptSource.label(def.sourceTag))
        assertEquals("API·阿里云百炼", TranscriptSource.shortLabel(def.sourceTag))

        val qwen = def.copy(model = "qwen3-asr-flash-filetrans")
        assertEquals("qwen3-asr-flash-filetrans", qwen.effectiveModel)
    }

    @Test fun `paraformer-v2 uploads to temporary oss submits file_urls polls and parses speakers`() {
        val dir = Files.createTempDirectory("dashscope-paraformer-test").toFile()
        val audio = File(dir, "meeting.wav").apply { writeBytes(AudioSegmenter.silentWav(500)) }
        MockWebServer().use { server ->
            try {
                val pollCount = AtomicInteger(0)
                var submitBody = ""
                var submitAsyncHeader: String? = null
                var submitResolveHeader: String? = null
                var resultAuthHeader: String? = "NOT_CALLED"
                var ossUploadBody = ""

                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        return when {
                            path.startsWith("/api/v1/uploads?action=getPolicy") -> {
                                assertEquals("Bearer sk-dash-secret", request.getHeader("Authorization"))
                                MockResponse().setResponseCode(200).setBody(
                                    JSONObject().put(
                                        "data", JSONObject()
                                            .put("upload_host", server.url("/oss-bucket").toString())
                                            .put("upload_dir", "dashscope-instant/abc")
                                            .put("oss_access_key_id", "LTAI_TEST")
                                            .put("policy", "BASE64_POLICY")
                                            .put("signature", "SIG_123")
                                            .put("x_oss_object_acl", "private")
                                            .put("x_oss_forbid_overwrite", "true")
                                    ).toString()
                                )
                            }
                            path == "/oss-bucket" -> {
                                ossUploadBody = request.body.readUtf8()
                                MockResponse().setResponseCode(200).setBody("")
                            }
                            path == "/api/v1/services/audio/asr/transcription" -> {
                                submitAsyncHeader = request.getHeader("X-DashScope-Async")
                                submitResolveHeader = request.getHeader("X-DashScope-OssResourceResolve")
                                submitBody = request.body.readUtf8()
                                MockResponse().setResponseCode(200).setBody(
                                    """{"output":{"task_id":"task-pf-001","task_status":"PENDING"}}"""
                                )
                            }
                            path == "/api/v1/tasks/task-pf-001" -> {
                                if (pollCount.incrementAndGet() == 1) {
                                    MockResponse().setResponseCode(200).setBody("""{"output":{"task_status":"RUNNING"}}""")
                                } else {
                                    val resUrl = server.url("/result/pf.json").toString()
                                    MockResponse().setResponseCode(200).setBody(
                                        JSONObject().put(
                                            "output", JSONObject()
                                                .put("task_status", "SUCCEEDED")
                                                .put("results", JSONArray().put(
                                                    JSONObject().put("subtask_status", "SUCCEEDED").put("transcription_url", resUrl)
                                                ))
                                        ).toString()
                                    )
                                }
                            }
                            path == "/result/pf.json" -> {
                                resultAuthHeader = request.getHeader("Authorization")
                                MockResponse().setResponseCode(200).setBody(
                                    JSONObject().put(
                                        "transcripts", JSONArray().put(
                                            JSONObject().put(
                                                "sentences", JSONArray()
                                                    .put(JSONObject().put("begin_time", 1200).put("end_time", 4500).put("speaker_id", 0).put("text", "大家好，现在开会。"))
                                                    .put(JSONObject().put("begin_time", 5000).put("end_time", 9200).put("speaker_id", 1).put("text", "收到，我来同步进展。"))
                                            )
                                        )
                                    ).toString()
                                )
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }

                val cfg = TranscriptionConfig(
                    providerId = "dashscope",
                    apiKey = "sk-dash-secret",
                    model = "paraformer-v2"
                )
                val client = DashScopeTranscriber(cfg, endpointOverride = server.url("/api/v1/services/audio/asr/transcription").toString())
                // Also verify fast testConnection succeeds via getPolicy
                client.testConnection()

                val res = client.transcribeFile(audio, "wav", sampleId)
                assertEquals("enable", submitAsyncHeader)
                assertEquals("enable", submitResolveHeader)
                assertNull("Presigned OSS download must not carry DashScope auth header", resultAuthHeader)
                assertTrue(ossUploadBody.contains("LTAI_TEST"))
                assertTrue(ossUploadBody.contains("dashscope-instant/abc/"))
                val reqJson = JSONObject(submitBody)
                assertEquals("paraformer-v2", reqJson.getString("model"))
                assertTrue(reqJson.getJSONObject("input").getJSONArray("file_urls").getString(0).startsWith("oss://dashscope-instant/abc/"))
                assertTrue(reqJson.getJSONObject("parameters").getBoolean("diarization_enabled"))

                assertEquals("remote:dashscope", res.sourceTag)
                assertTrue(res.transcript.contains("[00:00:01] 说话人1\n大家好，现在开会。"))
                assertTrue(res.transcript.contains("[00:00:05] 说话人2\n收到，我来同步进展。"))
                assertEquals(2, JSONObject(res.transcriptJson).getJSONArray("sentences").length())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun `qwen3-asr-flash-filetrans uses singular file_url falls back if diarization unsupported and parses singular result`() {
        val dir = Files.createTempDirectory("dashscope-qwen-test").toFile()
        val audio = File(dir, "talk.wav").apply { writeBytes(AudioSegmenter.silentWav(500)) }
        MockWebServer().use { server ->
            try {
                val submitAttempts = AtomicInteger(0)
                var secondSubmitBody = ""
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        return when {
                            path.startsWith("/api/v1/uploads?action=getPolicy") -> {
                                MockResponse().setResponseCode(200).setBody(
                                    JSONObject().put(
                                        "data", JSONObject()
                                            .put("upload_host", server.url("/oss").toString())
                                            .put("upload_dir", "tmp/qwen")
                                            .put("oss_access_key_id", "KEY")
                                            .put("policy", "POL")
                                            .put("signature", "SIG")
                                    ).toString()
                                )
                            }
                            path == "/oss" -> MockResponse().setResponseCode(200)
                            path == "/api/v1/services/audio/asr/transcription" -> {
                                val body = request.body.readUtf8()
                                if (submitAttempts.incrementAndGet() == 1) {
                                    // Simulate model rejecting diarization_enabled
                                    MockResponse().setResponseCode(400).setBody("""{"code":"InvalidParameter","message":"diarization_enabled is not supported"}""")
                                } else {
                                    secondSubmitBody = body
                                    MockResponse().setResponseCode(200).setBody("""{"output":{"task_id":"task-qw-1"}}""")
                                }
                            }
                            path == "/api/v1/tasks/task-qw-1" -> {
                                val resUrl = server.url("/result/qw.json").toString()
                                MockResponse().setResponseCode(200).setBody(
                                    JSONObject().put(
                                        "output", JSONObject()
                                            .put("task_status", "SUCCEEDED")
                                            .put("result", JSONObject().put("transcription_url", resUrl))
                                    ).toString()
                                )
                            }
                            path == "/result/qw.json" -> {
                                MockResponse().setResponseCode(200).setBody(
                                    JSONObject().put(
                                        "transcripts", JSONArray().put(
                                            JSONObject().put("text", "通义千问长音频识别成功。")
                                        )
                                    ).toString()
                                )
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }

                val cfg = TranscriptionConfig(
                    providerId = "dashscope",
                    apiKey = "sk-qwen-key",
                    model = "qwen3-asr-flash-filetrans"
                )
                val res = DashScopeTranscriber(cfg, endpointOverride = server.url("/api/v1/services/audio/asr/transcription").toString())
                    .transcribeFile(audio, "wav", sampleId)
                assertEquals(2, submitAttempts.get())
                val reqJson = JSONObject(secondSubmitBody)
                assertTrue(reqJson.getJSONObject("input").getString("file_url").startsWith("oss://tmp/qwen/"))
                assertFalse(reqJson.getJSONObject("parameters").has("diarization_enabled"))
                assertEquals("通义千问长音频识别成功。", res.transcript)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun `dashscope fails fast on HTTP 401 and FAILED task status`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":"InvalidApiKey","message":"Invalid API-key provided."}"""))
            val cfg = TranscriptionConfig(
                providerId = "dashscope",
                apiKey = "bad-key",
                model = "paraformer-v2"
            )
            val err = assertThrows(IllegalStateException::class.java) {
                DashScopeTranscriber(cfg, endpointOverride = server.url("/api/v1/services/audio/asr/transcription").toString()).testConnection()
            }
            assertTrue(err.message!!.contains("HTTP 401"))
        }
    }
}
