package com.yuhuo.shengqiao.sync

import com.yuhuo.shengqiao.data.TranscriptionConfig
import com.yuhuo.shengqiao.data.TranscriptionProvider
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InterruptedIOException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Alibaba Cloud Model Studio (DashScope) asynchronous long-audio transcription client.
 * Uses DashScope's built-in temporary OSS upload (/api/v1/uploads) + X-DashScope-OssResourceResolve,
 * so users only configure a single DashScope API Key and get whole-file global speaker diarization.
 */
internal class DashScopeTranscriber(
    private val config: TranscriptionConfig,
    private val cancelled: AtomicBoolean = AtomicBoolean(false),
    private val endpointOverride: String? = null
) {
    private val endpoint: String
    private val baseOrigin: String
    private val model: String
    private val allowHttpForTest: Boolean = endpointOverride != null
    @Volatile private var activeCall: Call? = null

    init {
        val raw = endpointOverride ?: config.effectiveEndpoint
        require(raw.isNotBlank()) { "请先填写阿里云百炼接口地址" }
        val uri = URI(raw)
        require(uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "阿里云百炼接口地址无效"
        }
        require(uri.scheme == "https" || allowHttpForTest) { "阿里云百炼接口必须使用 HTTPS" }
        endpoint = uri.toASCIIString()
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        baseOrigin = "${uri.scheme}://${uri.host}$portPart"
        model = config.effectiveModel
        require(model.isNotBlank()) { "请先选择阿里云百炼转写模型" }
        require(config.apiKey.isNotBlank()) { "请先填写阿里云百炼 API Key" }
    }

    fun abort() {
        cancelled.set(true)
        activeCall?.cancel()
    }

    private fun checkCancelled() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("远程转写已停止")
    }

    /** Fast, zero-billing validation of API Key and model permission via temporary upload policy endpoint. */
    fun testConnection() {
        fetchUploadPolicy()
    }

    fun transcribeFile(
        audioFile: File,
        extension: String,
        sourceSha1: String,
        progress: (String, Long, Long) -> Unit = { _, _, _ -> }
    ): RemoteTranscriptResult {
        check(audioFile.isFile && audioFile.length() > 0) { "音频文件为空，无法转写" }
        val ext = extension.lowercase().ifBlank { audioFile.extension.lowercase().ifBlank { "mp3" } }
        val label = TranscriptionProvider.DASHSCOPE.shortName

        progress("$label · 正在申请临时上传凭证…", 0, 0)
        val policy = NetworkRetry.run(cancelled, onRetry = { attempt, _ ->
            progress("$label · 获取上传凭证重试（第 ${attempt + 1} 次）…", 0, 0)
        }) { fetchUploadPolicy() }

        val ossUrl = NetworkRetry.run(cancelled, onRetry = { attempt, _ ->
            progress("$label · 上传中断，正在第 ${attempt + 1} 次重试…", 0, 0)
        }) {
            uploadToTempOss(policy, audioFile, ext) { sent, total ->
                progress("$label · 正在上传整段音频", sent, total)
            }
        }

        progress("$label · 正在提交长音频转写任务…", 0, 0)
        val taskId = NetworkRetry.run(cancelled, onRetry = { attempt, _ ->
            progress("$label · 提交任务重试（第 ${attempt + 1} 次）…", 0, 0)
        }) { submitTask(ossUrl) }

        val transcriptionUrl = pollUntilDone(taskId) { elapsedSec ->
            progress("$label · 云端识别与说话人分离中（已等待 ${elapsedSec}s）…", 0, 0)
        }

        progress("$label · 正在下载转写结果…", 0, 0)
        val resultJson = NetworkRetry.run(cancelled, onRetry = { attempt, _ ->
            progress("$label · 下载结果重试（第 ${attempt + 1} 次）…", 0, 0)
        }) { downloadResultJson(transcriptionUrl) }

        val segments = parseDashScopeResult(resultJson)
        return RemoteTranscriber.assembleResult(sourceSha1, segments, config.sourceTag, model)
    }

    private data class UploadPolicy(
        val uploadHost: String,
        val uploadDir: String,
        val accessKeyId: String,
        val policy: String,
        val signature: String,
        val objectAcl: String,
        val forbidOverwrite: String
    )

    private fun fetchUploadPolicy(): UploadPolicy {
        checkCancelled()
        val encodedModel = URLEncoder.encode(model, "UTF-8")
        val url = "$baseOrigin/api/v1/uploads?action=getPolicy&model=$encodedModel"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("User-Agent", "ShengQiao/0.5")
            .get()
            .build()
        val root = executeJson(req, "获取百炼上传凭证")
        val data = root.optJSONObject("data") ?: error("百炼上传凭证响应缺少 data 字段")
        val host = data.optString("upload_host").trim()
        val dir = data.optString("upload_dir").trim().trim('/')
        val accessKey = data.optString("oss_access_key_id").trim()
        val policy = data.optString("policy").trim()
        val signature = data.optString("signature").trim()
        check(host.isNotEmpty() && dir.isNotEmpty() && accessKey.isNotEmpty() && policy.isNotEmpty() && signature.isNotEmpty()) {
            "百炼临时上传凭证字段不完整"
        }
        return UploadPolicy(
            uploadHost = host,
            uploadDir = dir,
            accessKeyId = accessKey,
            policy = policy,
            signature = signature,
            objectAcl = data.optString("x_oss_object_acl"),
            forbidOverwrite = data.optString("x_oss_forbid_overwrite")
        )
    }

    private fun uploadToTempOss(
        policy: UploadPolicy,
        audioFile: File,
        ext: String,
        onUpload: (Long, Long) -> Unit
    ): String {
        checkCancelled()
        val hostUri = URI(policy.uploadHost)
        require(hostUri.scheme == "https" || allowHttpForTest) { "临时上传地址必须使用 HTTPS" }
        val objectKey = "${policy.uploadDir}/${UUID.randomUUID()}.$ext"
        val length = audioFile.length()
        val mediaType = AudioSegmenter.mimeType(ext).toMediaType()
        val fileBody = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = length
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                FileInputStream(audioFile).use { input ->
                    val buf = ByteArray(128 * 1024)
                    var sent = 0L
                    while (true) {
                        checkCancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        onUpload(sent, length)
                    }
                }
            }
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("OSSAccessKeyId", policy.accessKeyId)
            .addFormDataPart("policy", policy.policy)
            .addFormDataPart("Signature", policy.signature)
            .addFormDataPart("key", objectKey)
            .apply {
                if (policy.objectAcl.isNotBlank()) addFormDataPart("x-oss-object-acl", policy.objectAcl)
                if (policy.forbidOverwrite.isNotBlank()) addFormDataPart("x-oss-forbid-overwrite", policy.forbidOverwrite)
            }
            .addFormDataPart("success_action_status", "200")
            // OSS requires the file part to be the final field in multipart form uploads.
            .addFormDataPart("file", "audio.$ext", fileBody)
            .build()

        val req = Request.Builder()
            .url(policy.uploadHost)
            .header("User-Agent", "ShengQiao/0.5")
            .post(body)
            .build()
        executeRaw(req) { code, text ->
            check(code in 200..299) { "百炼临时存储上传失败（HTTP $code）：${text.take(160)}" }
        }
        return "oss://$objectKey"
    }

    private fun submitTask(ossUrl: String): String {
        return try {
            submitTaskInternal(ossUrl, enableDiarization = true)
        } catch (e: DiarizationUnsupportedException) {
            // Only fall back when the selected DashScope model explicitly rejects diarization_enabled.
            submitTaskInternal(ossUrl, enableDiarization = false)
        }
    }

    private class DiarizationUnsupportedException : IllegalStateException()

    private fun submitTaskInternal(ossUrl: String, enableDiarization: Boolean): String {
        checkCancelled()
        val isQwen = model.startsWith("qwen", ignoreCase = true)
        val inputObj = JSONObject().apply {
            if (isQwen) put("file_url", ossUrl)
            else put("file_urls", JSONArray().put(ossUrl))
        }
        val paramsObj = JSONObject().apply {
            put("channel_id", JSONArray().put(0))
            if (enableDiarization) put("diarization_enabled", true)
            if (isQwen) {
                put("enable_itn", true)
                put("enable_words", false)
            } else {
                put("language_hints", JSONArray().put("zh").put("en"))
            }
        }
        val payload = JSONObject()
            .put("model", model)
            .put("input", inputObj)
            .put("parameters", paramsObj)
            .toString()

        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("X-DashScope-Async", "enable")
            .header("X-DashScope-OssResourceResolve", "enable")
            .header("User-Agent", "ShengQiao/0.5")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val root = executeRaw(req) { code, text ->
            if (code !in 200..299) {
                if (enableDiarization && code == 400 && "diarization" in text.lowercase()) {
                    throw DiarizationUnsupportedException()
                }
                throw IllegalStateException(formatDashScopeError("提交百炼转写任务", code, text))
            }
            parseJsonOrFail(text, "提交百炼转写任务")
        }
        val taskId = root.optJSONObject("output")?.optString("task_id").orEmpty()
        check(taskId.isNotBlank()) {
            val msg = root.optString("message").ifBlank { "未返回 task_id" }
            "提交百炼转写任务失败：$msg"
        }
        return taskId
    }

    private fun pollUntilDone(taskId: String, onWait: (Long) -> Unit): String {
        val started = System.currentTimeMillis()
        val url = "$baseOrigin/api/v1/tasks/$taskId"
        while (true) {
            checkCancelled()
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${config.apiKey.trim()}")
                .header("User-Agent", "ShengQiao/0.5")
                .get()
                .build()
            val root = NetworkRetry.run(cancelled) { executeJson(req, "查询百炼转写进度") }
            val output = root.optJSONObject("output") ?: error("百炼任务状态响应格式异常")
            val status = output.optString("task_status").uppercase()
            when (status) {
                "SUCCEEDED" -> {
                    val resultObj = output.optJSONObject("result")
                        ?: output.optJSONArray("results")?.optJSONObject(0)
                    val subStatus = resultObj?.optString("subtask_status").orEmpty().uppercase()
                    if (subStatus == "FAILED") {
                        val subMsg = resultObj?.optString("message").orEmpty().ifBlank { resultObj?.optString("code").orEmpty() }
                        error("百炼转写任务失败：${subMsg.ifBlank { "音频无法识别" }}")
                    }
                    val tUrl = resultObj?.optString("transcription_url").orEmpty()
                    check(tUrl.isNotBlank()) { "百炼转写已完成但未返回结果下载地址" }
                    return tUrl
                }
                "FAILED", "CANCELED", "UNKNOWN" -> {
                    val sub = output.optJSONArray("results")?.optJSONObject(0) ?: output.optJSONObject("result")
                    val detail = sub?.optString("message").orEmpty()
                        .ifBlank { output.optString("message") }
                        .ifBlank { sub?.optString("code").orEmpty() }
                        .ifBlank { output.optString("code") }
                        .ifBlank { status }
                    error("百炼转写失败：${detail.take(180)}")
                }
                else -> {
                    val elapsedSec = ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L)
                    onWait(elapsedSec)
                    sleepCancellable(POLL_INTERVAL_MS)
                }
            }
        }
    }

    private fun downloadResultJson(transcriptionUrl: String): JSONObject {
        checkCancelled()
        val uri = URI(transcriptionUrl)
        require(uri.scheme == "https" || allowHttpForTest) { "百炼转写结果地址必须使用 HTTPS" }
        // Presigned OSS URL: do NOT attach DashScope Authorization header.
        val req = Request.Builder()
            .url(transcriptionUrl)
            .header("User-Agent", "ShengQiao/0.5")
            .get()
            .build()
        return executeJson(req, "下载百炼转写结果")
    }

    private fun executeJson(request: Request, label: String): JSONObject =
        executeRaw(request) { code, text ->
            if (code !in 200..299) throw IllegalStateException(formatDashScopeError(label, code, text))
            parseJsonOrFail(text, label)
        }

    private fun <T> executeRaw(request: Request, handle: (Int, String) -> T): T {
        checkCancelled()
        val call = sharedClient.newCall(request)
        activeCall = call
        if (cancelled.get()) { call.cancel(); checkCancelled() }
        return try {
            call.execute().use { response ->
                val text = response.body?.byteStream()?.use { it.readNBytes(32 * 1024 * 1024) }
                    ?.toString(Charsets.UTF_8).orEmpty()
                handle(response.code, text)
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun parseJsonOrFail(text: String, label: String): JSONObject =
        runCatching { JSONObject(text) }.getOrElse {
            throw IllegalStateException("${label}返回格式无法解析")
        }

    private fun formatDashScopeError(label: String, code: Int, body: String): String {
        val parsed = runCatching {
            val o = JSONObject(body)
            o.optString("message").ifBlank { o.optString("code") }.takeIf { it.isNotBlank() }
        }.getOrNull()
        val base = when (code) {
            401 -> "阿里云百炼 API Key 认证失败（HTTP 401）"
            403 -> "无权调用此百炼模型或接口（HTTP 403）"
            429 -> "阿里云百炼请求过于频繁或额度不足（HTTP 429）"
            else -> "${label}失败（HTTP $code）"
        }
        return if (!parsed.isNullOrBlank()) "$base：${parsed.take(160)}" else base
    }

    private fun sleepCancellable(ms: Long) {
        val step = 200L
        var remaining = ms
        while (remaining > 0) {
            checkCancelled()
            try {
                Thread.sleep(minOf(step, remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("远程转写已停止")
            }
            remaining -= step
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2000L

        private val sharedClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        internal fun parseDashScopeResult(root: JSONObject): List<ParsedSegment> {
            val transcripts = root.optJSONArray("transcripts")
            if (transcripts == null || transcripts.length() == 0) {
                val fallback = root.optString("text").trim()
                return if (fallback.isNotBlank()) listOf(ParsedSegment(fallback, -1L, -1L, "", -1)) else emptyList()
            }
            val speakerMap = linkedMapOf<String, Int>()
            val out = mutableListOf<ParsedSegment>()
            for (t in 0 until transcripts.length()) {
                val track = transcripts.optJSONObject(t) ?: continue
                val sentences = track.optJSONArray("sentences")
                if (sentences != null && sentences.length() > 0) {
                    for (i in 0 until sentences.length()) {
                        val row = sentences.optJSONObject(i) ?: continue
                        val content = row.optString("text").trim()
                        if (content.isBlank()) continue
                        val startMs = if (row.has("begin_time") && !row.isNull("begin_time")) row.optLong("begin_time", -1L) else -1L
                        val endMs = if (row.has("end_time") && !row.isNull("end_time")) row.optLong("end_time", -1L) else -1L
                        val rawSpk = when {
                            row.has("speaker_id") && !row.isNull("speaker_id") -> row.opt("speaker_id")?.toString()?.trim().orEmpty()
                            row.has("speaker") && !row.isNull("speaker") -> row.opt("speaker")?.toString()?.trim().orEmpty()
                            else -> ""
                        }
                        val (speaker, speakerId) = if (rawSpk.isEmpty()) "" to -1 else {
                            val id = speakerMap.getOrPut(rawSpk) { speakerMap.size }
                            "说话人${id + 1}" to id
                        }
                        out += ParsedSegment(content, startMs, endMs, speaker, speakerId)
                    }
                } else {
                    val plain = track.optString("text").trim()
                    if (plain.isNotBlank()) out += ParsedSegment(plain, -1L, -1L, "", -1)
                }
            }
            return out
        }
    }
}
