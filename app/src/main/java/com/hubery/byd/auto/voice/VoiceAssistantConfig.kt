package com.hubery.byd.auto.voice

import com.hubery.byd.auto.BuildConfig

data class VoicePreset(
    val id: String,
    val label: String
)

enum class VoiceWaveStyle(val id: String, val label: String) {
    AURORA_RIBBON("aurora_ribbon", "极光丝带流光（方案 A）"),
    SPECTRUM_BARS("spectrum_bars", "能量频谱光柱（方案 B）"),
    NEON_HORIZON("neon_horizon", "极简边缘极光（方案 C）");

    companion object {
        fun fromId(raw: String?): VoiceWaveStyle =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: AURORA_RIBBON
    }
}

data class VoiceAssistantConfig(
    val apiKey: String = "",
    val dialogAddress: String = DEFAULT_DIALOG_ADDRESS,
    val dialogUri: String = DEFAULT_DIALOG_URI,
    val frontierUrl: String = DEFAULT_FRONTIER_URL,
    val useQuicTransport: Boolean = false,
    val showFloatingBall: Boolean = true,
    val nativeVoiceKeyDoubao: Boolean = DEFAULT_NATIVE_VOICE_KEY_DOUBAO,
    val waveStyle: VoiceWaveStyle = VoiceWaveStyle.AURORA_RIBBON,
    val modelVersion: String = DEFAULT_MODEL_VERSION,
    val voiceId: String = DEFAULT_VOICE_ID,
    val enableVehicleTools: Boolean = true,
    val enableWebSearch: Boolean = DEFAULT_ENABLE_WEB_SEARCH,
    val webSearchApiKey: String = "",
    val webSearchType: String = DEFAULT_WEB_SEARCH_TYPE,
    /** 默认不播放欢迎语（用户 2026-12-31 要求），设置页可手动开启。 */
    val enableGreeting: Boolean = false,
    val greetingText: String = DEFAULT_GREETING_TEXT,
    val idleTimeoutSeconds: Int = DEFAULT_IDLE_TIMEOUT_SECONDS,
    val customInstructions: String = "",
    val enableRecordDump: Boolean = false
) {
    /**
     * Effective API key prefers user-configured value in SharedPreferences,
     * falling back to optional build-time local.properties key.
     */
    fun effectiveApiKey(fallbackKey: String = BuildConfig.DOUBAO_DEFAULT_API_KEY): String {
        val trimmed = apiKey.trim()
        return if (trimmed.isNotEmpty()) trimmed else fallbackKey.trim()
    }

    /**
     * Dedicated Doubao Search API key. Priority: user-configured value in SharedPreferences,
     * then build-time default from local.properties, then the speech API key as last resort.
     * If the server rejects it, the engine automatically falls back to a session without
     * built-in web search.
     */
    fun effectiveWebSearchApiKey(): String {
        val dedicated = webSearchApiKey.trim()
        if (dedicated.isNotEmpty()) return dedicated
        val builtin = BuildConfig.WEB_SEARCH_DEFAULT_API_KEY.trim()
        if (builtin.isNotEmpty()) return builtin
        return effectiveApiKey()
    }

    fun clampedIdleTimeoutSeconds(): Int = idleTimeoutSeconds.coerceIn(MIN_IDLE_TIMEOUT_SECONDS, MAX_IDLE_TIMEOUT_SECONDS)

    companion object {
        const val DEFAULT_DIALOG_ADDRESS = "wss://openspeech.bytedance.com"
        const val DEFAULT_DIALOG_URI = "/api/v3/duplex/realtime/dialogue"
        const val DEFAULT_FRONTIER_ADDRESS = "wss://frontier.voice.cn-beijing.volces.com"
        const val DEFAULT_FRONTIER_URL =
            "wss://frontier.voice.cn-beijing.volces.com/api/v3/duplex/realtime/dialogue"
        const val DEFAULT_MODEL_VERSION = "1.2.6.1"
        const val DEFAULT_VOICE_ID = "zh_female_vv_jupiter_bigtts"
        const val DEFAULT_GREETING_TEXT = "Hello"
        const val LEGACY_GREETING_TEXT = "你好，我在呢"
        const val DEFAULT_NATIVE_VOICE_KEY_DOUBAO = true
        const val DEFAULT_ENABLE_WEB_SEARCH = true
        const val DEFAULT_WEB_SEARCH_TYPE = "web_global_api"
        const val DEFAULT_IDLE_TIMEOUT_SECONDS = 60
        const val MIN_IDLE_TIMEOUT_SECONDS = 20
        const val MAX_IDLE_TIMEOUT_SECONDS = 300

        val VOICE_PRESETS = listOf(
            VoicePreset("zh_female_vv_jupiter_bigtts", "Vivi 2.0（女声）"),
            VoicePreset("zh_female_xiaohe_jupiter_bigtts", "小何 2.0（女声）"),
            VoicePreset("zh_male_yunzhou_jupiter_bigtts", "云舟 2.0（男声）"),
            VoicePreset("zh_male_xiaotian_jupiter_bigtts", "小天 2.0（男声）")
        )
    }
}
