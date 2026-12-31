package com.hubery.byd.auto.voice

import android.content.Context
import com.hubery.byd.auto.util.FileLogger

object VoiceAssistantConfigStore {
    private const val TAG = "VoiceConfigStore"
    private const val PREFS_NAME = "voice_assistant_prefs"
    private const val KEY_SCHEMA_VERSION = "config_schema_version"
    private const val CURRENT_SCHEMA_VERSION = 4

    private const val KEY_API_KEY = "api_key"
    private const val KEY_DIALOG_ADDRESS = "dialog_address"
    private const val KEY_DIALOG_URI = "dialog_uri"
    private const val KEY_FRONTIER_URL = "frontier_url"
    private const val KEY_USE_QUIC = "use_quic_transport"
    private const val KEY_SHOW_FLOATING_BALL = "show_floating_ball"
    private const val KEY_NATIVE_VOICE_KEY_DOUBAO = "native_voice_key_doubao"
    private const val KEY_WAVE_STYLE = "voice_wave_style"
    private const val KEY_BALL_POS_VERSION = "ball_pos_version"
    private const val CURRENT_BALL_POS_VERSION = 2
    private const val KEY_BALL_POS_Y = "ball_pos_y"
    private const val KEY_BALL_EDGE_RIGHT = "ball_edge_right"
    private const val KEY_MODEL_VERSION = "model_version"
    private const val KEY_VOICE_ID = "voice_id"
    private const val KEY_ENABLE_VEHICLE_TOOLS = "enable_vehicle_tools"
    private const val KEY_ENABLE_WEB_SEARCH = "enable_web_search"
    private const val KEY_WEB_SEARCH_API_KEY = "web_search_api_key"
    private const val KEY_WEB_SEARCH_TYPE = "web_search_type"
    private const val KEY_ENABLE_GREETING = "enable_greeting"
    private const val KEY_GREETING_TEXT = "greeting_text"
    private const val KEY_IDLE_TIMEOUT_SECONDS = "idle_timeout_seconds"
    private const val KEY_CUSTOM_INSTRUCTIONS = "custom_instructions"
    private const val KEY_ENABLE_RECORD_DUMP = "enable_record_dump"

    fun load(context: Context): VoiceAssistantConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaults = VoiceAssistantConfig()
        val storedVersion = prefs.getInt(KEY_SCHEMA_VERSION, 1)
        val rawQuic = prefs.getBoolean(KEY_USE_QUIC, defaults.useQuicTransport)
        // Migrate v1 installs (which defaulted to QUIC + openspeech mismatch) to stable WebSocket.
        val effectiveQuic = if (storedVersion < 2) false else rawQuic

        // v4 migration: greeting now defaults to OFF. Installs that persisted the old
        // default (enabled + "Hello"/legacy text) without customizing the text are
        // reset to disabled; a customized greeting text is kept as-is.
        val rawGreetingEnabled = prefs.getBoolean(KEY_ENABLE_GREETING, defaults.enableGreeting)
        val rawGreetingText = prefs.getString(KEY_GREETING_TEXT, null)?.trim()
        val customizedGreetingText = !rawGreetingText.isNullOrEmpty() &&
            rawGreetingText != VoiceAssistantConfig.DEFAULT_GREETING_TEXT &&
            rawGreetingText != VoiceAssistantConfig.LEGACY_GREETING_TEXT
        val migrateGreeting = storedVersion < 4 && !customizedGreetingText
        val effectiveGreetingEnabled = if (migrateGreeting) false else rawGreetingEnabled
        val effectiveGreetingText = if (customizedGreetingText && rawGreetingText != null) {
            rawGreetingText
        } else {
            defaults.greetingText
        }

        val config = VoiceAssistantConfig(
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            dialogAddress = prefs.getString(KEY_DIALOG_ADDRESS, defaults.dialogAddress)
                ?.trim()?.ifEmpty { defaults.dialogAddress } ?: defaults.dialogAddress,
            dialogUri = prefs.getString(KEY_DIALOG_URI, defaults.dialogUri)
                ?.trim()?.ifEmpty { defaults.dialogUri } ?: defaults.dialogUri,
            frontierUrl = prefs.getString(KEY_FRONTIER_URL, defaults.frontierUrl)
                ?.trim()?.ifEmpty { defaults.frontierUrl } ?: defaults.frontierUrl,
            useQuicTransport = effectiveQuic,
            showFloatingBall = prefs.getBoolean(KEY_SHOW_FLOATING_BALL, defaults.showFloatingBall),
            nativeVoiceKeyDoubao = prefs.getBoolean(KEY_NATIVE_VOICE_KEY_DOUBAO, defaults.nativeVoiceKeyDoubao),
            waveStyle = VoiceWaveStyle.fromId(prefs.getString(KEY_WAVE_STYLE, null)),
            modelVersion = prefs.getString(KEY_MODEL_VERSION, defaults.modelVersion)
                ?.trim()?.ifEmpty { defaults.modelVersion } ?: defaults.modelVersion,
            voiceId = prefs.getString(KEY_VOICE_ID, defaults.voiceId)
                ?.trim()?.ifEmpty { defaults.voiceId } ?: defaults.voiceId,
            enableVehicleTools = prefs.getBoolean(KEY_ENABLE_VEHICLE_TOOLS, defaults.enableVehicleTools),
            enableWebSearch = prefs.getBoolean(KEY_ENABLE_WEB_SEARCH, defaults.enableWebSearch),
            webSearchApiKey = prefs.getString(KEY_WEB_SEARCH_API_KEY, "") ?: "",
            webSearchType = prefs.getString(KEY_WEB_SEARCH_TYPE, defaults.webSearchType)
                ?.trim()?.ifEmpty { defaults.webSearchType } ?: defaults.webSearchType,
            enableGreeting = effectiveGreetingEnabled,
            greetingText = effectiveGreetingText,
            idleTimeoutSeconds = prefs.getInt(KEY_IDLE_TIMEOUT_SECONDS, defaults.idleTimeoutSeconds)
                .coerceIn(
                    VoiceAssistantConfig.MIN_IDLE_TIMEOUT_SECONDS,
                    VoiceAssistantConfig.MAX_IDLE_TIMEOUT_SECONDS
                ),
            customInstructions = prefs.getString(KEY_CUSTOM_INSTRUCTIONS, "") ?: "",
            enableRecordDump = prefs.getBoolean(KEY_ENABLE_RECORD_DUMP, defaults.enableRecordDump)
        )

        if (storedVersion < CURRENT_SCHEMA_VERSION) {
            val editor = prefs.edit()
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            if (storedVersion < 2) {
                editor.putBoolean(KEY_USE_QUIC, effectiveQuic)
            }
            if (storedVersion < 4) {
                editor.putBoolean(KEY_ENABLE_GREETING, effectiveGreetingEnabled)
                    .putString(KEY_GREETING_TEXT, effectiveGreetingText)
            }
            editor.apply()
            FileLogger.i(
                TAG,
                "Migrated voice config schema $storedVersion -> $CURRENT_SCHEMA_VERSION" +
                    " (useQuic=$effectiveQuic greeting=$effectiveGreetingEnabled text=$effectiveGreetingText)"
            )
        }
        return config
    }

    fun save(context: Context, config: VoiceAssistantConfig) {
        val safeTimeout = config.clampedIdleTimeoutSeconds()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val searchApiKey = config.webSearchApiKey.trim()
        prefs.edit()
            .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_DIALOG_ADDRESS, config.dialogAddress.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_DIALOG_ADDRESS })
            .putString(KEY_DIALOG_URI, config.dialogUri.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_DIALOG_URI })
            .putString(KEY_FRONTIER_URL, config.frontierUrl.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_FRONTIER_URL })
            .putBoolean(KEY_USE_QUIC, config.useQuicTransport)
            .putBoolean(KEY_SHOW_FLOATING_BALL, config.showFloatingBall)
            .putBoolean(KEY_NATIVE_VOICE_KEY_DOUBAO, config.nativeVoiceKeyDoubao)
            .putString(KEY_WAVE_STYLE, config.waveStyle.id)
            .putString(KEY_MODEL_VERSION, config.modelVersion.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_MODEL_VERSION })
            .putString(KEY_VOICE_ID, config.voiceId.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_VOICE_ID })
            .putBoolean(KEY_ENABLE_VEHICLE_TOOLS, config.enableVehicleTools)
            .putBoolean(KEY_ENABLE_WEB_SEARCH, config.enableWebSearch)
            .putString(KEY_WEB_SEARCH_API_KEY, searchApiKey)
            .putString(KEY_WEB_SEARCH_TYPE, config.webSearchType.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_WEB_SEARCH_TYPE })
            .putBoolean(KEY_ENABLE_GREETING, config.enableGreeting)
            .putString(KEY_GREETING_TEXT, config.greetingText.trim().ifEmpty { VoiceAssistantConfig.DEFAULT_GREETING_TEXT })
            .putInt(KEY_IDLE_TIMEOUT_SECONDS, safeTimeout)
            .putString(KEY_CUSTOM_INSTRUCTIONS, config.customInstructions.trim())
            .putBoolean(KEY_ENABLE_RECORD_DUMP, config.enableRecordDump)
            .apply()

        FileLogger.i(
            TAG,
            "Voice config saved key=${maskedApiKey(config.effectiveApiKey())}" +
                " quic=${config.useQuicTransport}" +
                " ball=${config.showFloatingBall}" +
                " nativeVoiceKey=${config.nativeVoiceKeyDoubao}" +
                " model=${config.modelVersion}" +
                " voice=${config.voiceId}" +
                " tools=${config.enableVehicleTools}" +
                " webSearch=${config.enableWebSearch}" +
                " webSearchType=${config.webSearchType}" +
                " webSearchKey=${maskedApiKey(config.effectiveWebSearchApiKey())}" +
                " greeting=${config.enableGreeting}:${config.greetingText}" +
                " idle=${safeTimeout}s" +
                " recordDump=${config.enableRecordDump}"
        )
    }

    /**
     * Resolves the effective address host matching the selected transport mode.
     * In QUIC mode, avoids sending Frontier traffic to the plain openspeech host.
     */
    fun resolveDialogAddress(config: VoiceAssistantConfig): String {
        val rawAddress = config.dialogAddress.trim().ifEmpty {
            VoiceAssistantConfig.DEFAULT_DIALOG_ADDRESS
        }
        if (!config.useQuicTransport) {
            return rawAddress
        }
        if (!rawAddress.contains("openspeech.bytedance.com", ignoreCase = true)) {
            return rawAddress
        }
        return extractOrigin(config.frontierUrl) ?: VoiceAssistantConfig.DEFAULT_FRONTIER_ADDRESS
    }

    private fun extractOrigin(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val uri = java.net.URI(trimmed)
            val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            null
        }
    }

    data class BallPosition(val edgeRight: Boolean, val yPx: Int?)

    fun loadBallPosition(context: Context): BallPosition? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasPos = prefs.contains(KEY_BALL_POS_Y) || prefs.contains(KEY_BALL_EDGE_RIGHT)
        if (!hasPos) return null
        val edgeRight = prefs.getBoolean(KEY_BALL_EDGE_RIGHT, false)
        val posVersion = prefs.getInt(KEY_BALL_POS_VERSION, 1)
        if (posVersion < CURRENT_BALL_POS_VERSION) {
            prefs.edit()
                .putInt(KEY_BALL_POS_VERSION, CURRENT_BALL_POS_VERSION)
                .remove(KEY_BALL_POS_Y)
                .apply()
            FileLogger.i(
                TAG,
                "Migrated ball position schema $posVersion -> $CURRENT_BALL_POS_VERSION (edgeRight=$edgeRight, resetY=true)"
            )
            return BallPosition(edgeRight = edgeRight, yPx = null)
        }
        return if (prefs.contains(KEY_BALL_POS_Y)) {
            BallPosition(edgeRight = edgeRight, yPx = prefs.getInt(KEY_BALL_POS_Y, 0))
        } else {
            BallPosition(edgeRight = edgeRight, yPx = null)
        }
    }

    fun saveBallPosition(context: Context, edgeRight: Boolean, yPx: Int) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BALL_POS_VERSION, CURRENT_BALL_POS_VERSION)
            .putBoolean(KEY_BALL_EDGE_RIGHT, edgeRight)
            .putInt(KEY_BALL_POS_Y, yPx)
            .apply()
    }

    fun reset(context: Context): VoiceAssistantConfig {
        val defaults = VoiceAssistantConfig()
        save(context, defaults)
        return defaults
    }

    /** 轻量读取原生语音键接管开关，供无障碍按键回调每次按键快速判断。 */
    fun isNativeVoiceKeyEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(
                KEY_NATIVE_VOICE_KEY_DOUBAO,
                VoiceAssistantConfig.DEFAULT_NATIVE_VOICE_KEY_DOUBAO
            )

    fun maskedApiKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return "<empty>"
        if (trimmed.length <= 8) return "****"
        return "${trimmed.take(4)}****${trimmed.takeLast(4)}"
    }
}
