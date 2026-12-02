package com.yuhuo.shengqiao.data

enum class TranscriptionProvider(
    val id: String,
    val label: String,
    val shortName: String,
    val defaultEndpoint: String,
    val models: List<String>,
    val maxDurationSeconds: Long,
    val maxBytes: Long,
    val supportsVerbose: Boolean,
    val description: String
) {
    MINIMAX(
        id = "minimax",
        label = "MiniMax",
        shortName = "MiniMax",
        defaultEndpoint = "https://api.minimax.cn/v1/speech_to_text",
        models = listOf("asr-1.0"),
        maxDurationSeconds = 450,
        maxBytes = 45L * 1024 * 1024,
        supportsVerbose = true,
        description = "国内直连，默认 asr-1.0 支持说话人区分与时间戳；超过 7.5 分钟自动无损重叠分段，并用离线声纹模型对齐跨段说话人。"
    ),
    DASHSCOPE(
        id = "dashscope",
        label = "阿里云百炼（长音频推荐）",
        shortName = "阿里云百炼",
        defaultEndpoint = "https://dashscope.aliyuncs.com/api/v1/services/audio/asr/transcription",
        models = listOf("paraformer-v2", "qwen3-asr-flash-filetrans"),
        maxDurationSeconds = 7200,
        maxBytes = 500L * 1024 * 1024,
        supportsVerbose = true,
        description = "国内直连，无需自建 OSS（自动走百炼临时上传）；整段最长 2 小时原生全局区分说话人，支持 paraformer-v2 与 qwen3-asr-flash-filetrans。"
    ),
    SILICONFLOW(
        id = "siliconflow",
        label = "硅基流动（免费）",
        shortName = "硅基流动",
        defaultEndpoint = "https://api.siliconflow.cn/v1/audio/transcriptions",
        models = listOf("FunAudioLLM/SenseVoiceSmall", "TeleAI/TeleSpeechASR"),
        maxDurationSeconds = 3000,
        maxBytes = 45L * 1024 * 1024,
        supportsVerbose = false,
        description = "国内直连免费模型（需实名），支持 SenseVoiceSmall（快且准）与 TeleSpeechASR（中文口语强）；超长自动分段。"
    ),
    GROQ(
        id = "groq",
        label = "Groq Whisper（免费）",
        shortName = "Groq",
        defaultEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
        models = listOf("whisper-large-v3-turbo", "whisper-large-v3"),
        maxDurationSeconds = 1800,
        maxBytes = 20L * 1024 * 1024,
        supportsVerbose = true,
        description = "无需绑卡每天免费 8 小时额度，需可访问外网；支持时间戳分段，超过 20 MB 自动无损分段。"
    ),
    CUSTOM(
        id = "custom",
        label = "自定义（OpenAI 兼容）",
        shortName = "自定义",
        defaultEndpoint = "",
        models = emptyList(),
        maxDurationSeconds = 1500,
        maxBytes = 20L * 1024 * 1024,
        supportsVerbose = true,
        description = "支持任意兼容 OpenAI /v1/audio/transcriptions 接口的服务（如自建 Whisper / GLM-ASR 或 MiniMax 国际站）。"
    );

    companion object {
        fun fromId(id: String): TranscriptionProvider =
            entries.firstOrNull { it.id == id } ?: MINIMAX
    }
}

data class TranscriptionConfig(
    val providerId: String = TranscriptionProvider.MINIMAX.id,
    val endpoint: String = TranscriptionProvider.MINIMAX.defaultEndpoint,
    val apiKey: String = "",
    val model: String = TranscriptionProvider.MINIMAX.models.first(),
    val allowHttp: Boolean = false
) {
    val provider: TranscriptionProvider get() = TranscriptionProvider.fromId(providerId)

    val effectiveEndpoint: String
        get() = if (provider == TranscriptionProvider.CUSTOM) endpoint.trim() else provider.defaultEndpoint

    val effectiveModel: String
        get() = when {
            provider == TranscriptionProvider.CUSTOM -> model.trim()
            provider.models.size == 1 -> provider.models.first()
            model in provider.models -> model
            else -> provider.models.first()
        }

    val configured: Boolean
        get() = effectiveEndpoint.isNotBlank() && effectiveModel.isNotBlank() &&
            (provider == TranscriptionProvider.CUSTOM || apiKey.isNotBlank())

    val sourceTag: String get() = "remote:${provider.id}"
}

object TranscriptSource {
    fun isRemote(source: String): Boolean = source.startsWith("remote:")

    fun label(source: String): String {
        if (!isRemote(source)) return "小米录音机"
        val id = source.removePrefix("remote:")
        val provider = TranscriptionProvider.entries.firstOrNull { it.id == id }
        return if (provider != null) "远程 API（${provider.shortName}）" else "远程 API"
    }

    fun shortLabel(source: String): String {
        if (!isRemote(source)) return ""
        val id = source.removePrefix("remote:")
        val provider = TranscriptionProvider.entries.firstOrNull { it.id == id }
        return if (provider != null) "API·${provider.shortName}" else "API"
    }
}
