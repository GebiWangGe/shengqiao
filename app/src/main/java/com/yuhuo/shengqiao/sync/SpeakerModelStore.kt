package com.yuhuo.shengqiao.sync

import android.content.Context
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Manages on-demand download and SHA-256 verification of the offline 3D-Speaker CAM++ ONNX model. */
internal class SpeakerModelStore(
    private val modelDir: File,
    private val modelUrl: String = DEFAULT_MODEL_URL,
    private val expectedSize: Long = DEFAULT_MODEL_SIZE,
    private val expectedSha256: String = DEFAULT_MODEL_SHA256,
    private val proxies: List<String> = DEFAULT_PROXIES
) {
    constructor(context: Context) : this(File(context.filesDir, "models"))

    @Volatile private var activeCall: Call? = null
    private val cancelled = AtomicBoolean(false)

    val modelFile: File get() = File(modelDir, MODEL_FILE_NAME)

    fun isReady(): Boolean = modelFile.isFile && modelFile.length() == expectedSize

    fun abort() {
        cancelled.set(true)
        activeCall?.cancel()
    }

    fun delete() {
        modelFile.delete()
        File(modelDir, "$MODEL_FILE_NAME.part").delete()
    }

    fun ensureReady(
        useProxyFirst: Boolean = true,
        cancelToken: AtomicBoolean = AtomicBoolean(false),
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): File {
        if (isReady()) return modelFile
        if (!modelDir.isDirectory) check(modelDir.mkdirs() || modelDir.isDirectory) { "无法创建声纹模型目录" }
        val routes = if (useProxyFirst) proxies.map { it + modelUrl } + modelUrl
        else listOf(modelUrl) + proxies.map { it + modelUrl }

        val temp = File(modelDir, "$MODEL_FILE_NAME.part")
        var lastError: Exception? = null
        for (route in routes) {
            checkNotCancelled(cancelToken)
            try {
                downloadRoute(route, temp, cancelToken, progress)
                if (modelFile.exists()) modelFile.delete()
                check(temp.renameTo(modelFile)) { "保存声纹模型文件失败" }
                return modelFile
            } catch (e: Exception) {
                temp.delete()
                if (cancelled.get() || cancelToken.get() || Thread.currentThread().isInterrupted) throw e
                lastError = e
            }
        }
        throw IllegalStateException(
            "声纹对齐模型下载失败（${lastError?.message ?: "网络异常"}），请检查网络后重试",
            lastError
        )
    }

    private fun downloadRoute(
        url: String,
        target: File,
        cancelToken: AtomicBoolean,
        progress: (Long, Long) -> Unit
    ) {
        checkNotCancelled(cancelToken)
        val call = sharedClient.newCall(
            Request.Builder().url(url).header("User-Agent", "ShengQiao/0.5").build()
        )
        activeCall = call
        if (cancelled.get() || cancelToken.get()) {
            call.cancel()
            checkNotCancelled(cancelToken)
        }
        try {
            call.execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val body = response.body ?: error("模型响应为空")
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                target.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkNotCancelled(cancelToken)
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            check(count <= expectedSize) { "声纹模型大小超出预期" }
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            progress(count, expectedSize)
                        }
                    }
                }
                check(count == expectedSize) { "声纹模型下载不完整（$count / $expectedSize）" }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(actualSha == expectedSha256) { "声纹模型 SHA-256 校验失败" }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun checkNotCancelled(token: AtomicBoolean) {
        if (cancelled.get() || token.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("声纹模型下载已取消")
        }
    }

    companion object {
        const val MODEL_FILE_NAME = "3dspeaker_campplus_zh_en.onnx"
        const val DEFAULT_MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
        const val DEFAULT_MODEL_SIZE = 28_281_165L
        const val DEFAULT_MODEL_SHA256 = "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b"
        val DEFAULT_PROXIES = listOf("https://gh-proxy.com/", "https://gh-proxy.org/", "https://gh.llkk.cc/")

        private val sharedClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
