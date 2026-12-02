package com.yuhuo.shengqiao.sync

import com.yuhuo.shengqiao.data.MetadataParser
import com.yuhuo.shengqiao.data.TranscriptionConfig
import com.yuhuo.shengqiao.data.TranscriptionProvider
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InterruptedIOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class RemoteTranscriptResult(
    val transcript: String,
    val transcriptJson: String,
    val sourceTag: String
)

internal data class ParsedSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val speaker: String,
    val speakerId: Int
)

/** HTTP client for MiniMax, SiliconFlow, Groq, and custom OpenAI-compatible ASR endpoints. */
internal class RemoteTranscriber(
    private val config: TranscriptionConfig,
    private val cancelled: AtomicBoolean = AtomicBoolean(false)
) {
    private val endpoint: String
    private val model: String
    @Volatile private var activeCall: Call? = null

    init {
        val raw = config.effectiveEndpoint
        require(raw.isNotBlank()) { "请先填写远程转写 API 地址" }
        val uri = URI(raw)
        require(uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "请输入有效的远程转写 API 地址"
        }
        require(uri.scheme == "https" || (config.provider == TranscriptionProvider.CUSTOM && config.allowHttp)) {
            "远程转写接口需要使用 HTTPS；如需内网 HTTP，请使用自定义模式并允许 HTTP"
        }
        endpoint = uri.toASCIIString()
        model = config.effectiveModel
        require(model.isNotBlank()) { "请先填写或选择语音转写模型" }
        require(config.provider == TranscriptionProvider.CUSTOM || config.apiKey.isNotBlank()) {
            "请先填写 ${config.provider.shortName} 的 API Key"
        }
    }

    fun abort() {
        cancelled.set(true)
        activeCall?.cancel()
    }

    private fun checkCancelled() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("远程转写已停止")
    }

    /** Send a tiny in-memory silent WAV to validate endpoint, API key, and model without touching user audio. */
    fun testConnection(workDir: File) {
        val sample = File.createTempFile("asr-test-", ".wav", workDir)
        try {
            sample.writeBytes(AudioSegmenter.silentWav(500))
            val chunk = AudioChunk(sample, 0L, 500L, "audio/wav", "wav", temporary = true)
            transcribeSingleChunk(chunk, config.provider.supportsVerbose) { _, _ -> }
        } finally {
            sample.delete()
        }
    }

    fun transcribeChunks(
        chunks: List<AudioChunk>,
        sourceSha1: String,
        alignChunks: ((List<ChunkTranscript>) -> List<ParsedSegment>)? = null,
        progress: (String, Long, Long) -> Unit = { _, _, _ -> }
    ): RemoteTranscriptResult {
        require(chunks.isNotEmpty()) { "没有可转写的音频分段" }
        val chunkTranscripts = mutableListOf<ChunkTranscript>()
        val total = chunks.size
        val providerLabel = config.provider.shortName
        for ((index, chunk) in chunks.withIndex()) {
            checkCancelled()
            val prefix = if (total > 1) "$providerLabel · 第 ${index + 1}/$total 段" else providerLabel
            val size = chunk.file.length()
            val raw = NetworkRetry.run(cancelled, onRetry = { attempt, _ ->
                progress("$prefix · 连接中断，正在第 ${attempt + 1} 次重试…", 0, 0)
            }) {
                try {
                    transcribeSingleChunk(chunk, config.provider.supportsVerbose) { sent, length ->
                        if (sent < length) progress("$prefix · 正在上传音频", sent, length)
                        else progress("$prefix · 音频已上传，等待识别结果…", 0, 0)
                    }
                } catch (e: UnsupportedVerboseException) {
                    // Some custom OpenAI-compatible servers only accept response_format=json.
                    transcribeSingleChunk(chunk, verbose = false) { sent, length ->
                        if (sent < length) progress("$prefix · 正在上传音频", sent, length)
                        else progress("$prefix · 音频已上传，等待识别结果…", 0, 0)
                    }
                }
            }
            val parsed = parseResponse(raw, chunk.offsetMs, chunk.durationMs)
            chunkTranscripts += ChunkTranscript(chunk.offsetMs, chunk.durationMs, parsed)
            progress("$prefix · 已完成", size, size)
        }
        val finalSegments = if (chunkTranscripts.size > 1 && alignChunks != null) {
            progress("$providerLabel · 正在使用声纹模型对齐跨段说话人…", 0, 0)
            alignChunks(chunkTranscripts)
        } else {
            chunkTranscripts.flatMap { it.segments }
        }
        return assembleResult(sourceSha1, finalSegments, config.sourceTag, model)
    }

    private class UnsupportedVerboseException : IllegalStateException()

    private fun transcribeSingleChunk(
        chunk: AudioChunk,
        verbose: Boolean,
        onUpload: (Long, Long) -> Unit
    ): JSONObject {
        checkCancelled()
        val length = chunk.file.length()
        val mediaType = chunk.mimeType.toMediaType()
        val fileBody = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = length
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                FileInputStream(chunk.file).use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var sent = 0L
                    while (true) {
                        checkCancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        sent += n
                        onUpload(sent, length)
                    }
                }
            }
        }
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", "audio.${chunk.extension}", fileBody)
        if (verbose) {
            bodyBuilder.addFormDataPart("response_format", "verbose_json")
            when (config.provider) {
                TranscriptionProvider.MINIMAX -> bodyBuilder.addFormDataPart("timestamp_level", "sentence")
                TranscriptionProvider.GROQ -> bodyBuilder.addFormDataPart("timestamp_granularities[]", "segment")
                else -> Unit
            }
        } else if (config.provider != TranscriptionProvider.SILICONFLOW) {
            bodyBuilder.addFormDataPart("response_format", "json")
        }

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "ShengQiao/0.5")
            .post(bodyBuilder.build())
        if (config.apiKey.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        val call = sharedClient.newCall(requestBuilder.build())
        activeCall = call
        if (cancelled.get()) { call.cancel(); checkCancelled() }
        return try {
            call.execute().use { response ->
                val text = response.body?.byteStream()?.use { it.readNBytes(16 * 1024 * 1024) }
                    ?.toString(Charsets.UTF_8).orEmpty()
                if (!response.isSuccessful) {
                    if (verbose && config.provider == TranscriptionProvider.CUSTOM &&
                        response.code == 400 && "response_format" in text.lowercase()) {
                        throw UnsupportedVerboseException()
                    }
                    throw IllegalStateException(formatHttpError(response.code, text))
                }
                val root = runCatching { JSONObject(text) }.getOrElse {
                    // Fallback if a custom server returns raw plain text on HTTP 200.
                    if (text.isNotBlank() && !text.trimStart().startsWith("{")) JSONObject().put("text", text.trim())
                    else throw IllegalStateException("远程转写返回格式无法解析")
                }
                // MiniMax can surface application-level errors via base_resp even on HTTP 200.
                val baseResp = root.optJSONObject("base_resp")
                if (baseResp != null && baseResp.optInt("status_code", 0) != 0) {
                    val detail = baseResp.optString("status_msg").ifBlank { "错误码 ${baseResp.optInt("status_code")}" }
                    throw IllegalStateException("远程转写服务返回错误：${detail.take(180)}")
                }
                val errorObj = root.optJSONObject("error")
                if (errorObj != null) {
                    val detail = errorObj.optString("message").ifBlank { errorObj.toString() }
                    throw IllegalStateException("远程转写服务返回错误：${detail.take(180)}")
                }
                root
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun formatHttpError(code: Int, body: String): String {
        val parsedMsg = runCatching {
            val json = JSONObject(body)
            json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optJSONObject("base_resp")?.optString("status_msg")?.takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()
        val reason = when (code) {
            401 -> "API Key 认证失败（HTTP 401），请检查密钥是否正确"
            403 -> "无权调用此转写接口或模型（HTTP 403）"
            413 -> "音频分片超过服务端大小限制（HTTP 413）"
            429 -> "请求过于频繁或免费额度已用完（HTTP 429），请稍后重试"
            else -> "远程转写请求失败（HTTP $code）"
        }
        return if (!parsedMsg.isNullOrBlank()) "$reason：${parsedMsg.take(160)}" else reason
    }

    companion object {
        private val sharedClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        internal fun parseResponse(root: JSONObject, offsetMs: Long, chunkDurationMs: Long): List<ParsedSegment> {
            val segments = root.optJSONArray("segments")
            if (segments != null && segments.length() > 0) {
                val speakerMap = linkedMapOf<String, Int>()
                val out = mutableListOf<ParsedSegment>()
                for (i in 0 until segments.length()) {
                    val row = segments.optJSONObject(i) ?: continue
                    val content = row.optString("text").ifBlank { row.optString("content") }.trim()
                    if (content.isBlank()) continue
                    val startMs = parseTimeMs(row, listOf("start", "start_time", "startMs"), chunkDurationMs)
                    val endMs = parseTimeMs(row, listOf("end", "end_time", "endMs"), chunkDurationMs)
                    val (speaker, speakerId) = parseSpeaker(row, speakerMap)
                    out += ParsedSegment(
                        text = content,
                        startMs = if (startMs >= 0) offsetMs + startMs else -1L,
                        endMs = if (endMs >= 0) offsetMs + endMs else -1L,
                        speaker = speaker,
                        speakerId = speakerId
                    )
                }
                if (out.isNotEmpty()) return out
            }
            val plain = root.optString("text").trim()
            if (plain.isBlank()) return emptyList()
            return listOf(
                ParsedSegment(
                    text = plain,
                    startMs = if (offsetMs > 0) offsetMs else -1L,
                    endMs = if (offsetMs > 0 && chunkDurationMs > 0) offsetMs + chunkDurationMs else -1L,
                    speaker = "",
                    speakerId = -1
                )
            )
        }

        internal fun assembleResult(
            sourceSha1: String,
            segments: List<ParsedSegment>,
            sourceTag: String,
            model: String
        ): RemoteTranscriptResult {
            val text = StringBuilder()
            val jsonParts = JSONArray()
            for (seg in segments) {
                if (seg.text.isBlank()) continue
                if (text.isNotEmpty()) text.append("\n\n")
                val hasTime = seg.startMs >= 0
                val hasSpeaker = seg.speaker.isNotBlank()
                if (hasTime) text.append("[").append(MetadataParser.formatTime(seg.startMs / 1000)).append("]")
                if (hasTime && hasSpeaker) text.append(' ')
                if (hasSpeaker) text.append(seg.speaker)
                if (hasTime || hasSpeaker) text.append('\n')
                text.append(seg.text)

                val timeline = JSONArray().apply {
                    if (seg.startMs >= 0) put(seg.startMs)
                    if (seg.endMs >= 0) put(seg.endMs)
                }
                jsonParts.put(
                    JSONObject()
                        .put("text", seg.text)
                        .put("speaker", seg.speaker)
                        .put("speakerId", seg.speakerId)
                        .put("startMs", seg.startMs)
                        .put("endMs", seg.endMs)
                        .put("timeline", timeline)
                        .put("words", JSONArray())
                )
            }
            val transcript = text.toString()
            check(transcript.isNotBlank()) { "远程转写未返回有效文字内容（音频可能为静音）" }
            val transcriptJson = JSONObject()
                .put("schemaVersion", 1)
                .put("sourceSha1", sourceSha1)
                .put("transcriptSource", sourceTag)
                .put("model", model)
                .put("sentences", jsonParts)
                .toString()
            return RemoteTranscriptResult(transcript, transcriptJson, sourceTag)
        }

        private fun parseTimeMs(row: JSONObject, keys: List<String>, chunkDurationMs: Long): Long {
            for (key in keys) {
                if (!row.has(key) || row.isNull(key)) continue
                val value = row.optDouble(key, Double.NaN)
                if (value.isNaN() || value < 0.0) continue
                if (key.endsWith("Ms")) return value.toLong()
                // Standard OpenAI/Groq/MiniMax verbose_json uses floating-point seconds; handle ms defensively.
                val looksLikeMs = chunkDurationMs > 0 && value > (chunkDurationMs / 1000.0) * 2.0 + 10.0
                return if (looksLikeMs) value.toLong() else (value * 1000.0).toLong()
            }
            return -1L
        }

        private val genericSpeakerPattern = Regex("^(?:speaker[_\\s-]*|s)?\\d+$", RegexOption.IGNORE_CASE)

        private fun parseSpeaker(row: JSONObject, speakerMap: MutableMap<String, Int>): Pair<String, Int> {
            val raw = when {
                row.has("speaker") && !row.isNull("speaker") -> row.opt("speaker")?.toString()?.trim().orEmpty()
                row.has("speaker_id") && !row.isNull("speaker_id") -> row.opt("speaker_id")?.toString()?.trim().orEmpty()
                row.has("speakerId") && !row.isNull("speakerId") -> row.opt("speakerId")?.toString()?.trim().orEmpty()
                else -> ""
            }
            if (raw.isEmpty()) return "" to -1
            val id = speakerMap.getOrPut(raw) { speakerMap.size }
            val label = if (genericSpeakerPattern.matches(raw)) "说话人${id + 1}" else raw
            return label to id
        }
    }
}
