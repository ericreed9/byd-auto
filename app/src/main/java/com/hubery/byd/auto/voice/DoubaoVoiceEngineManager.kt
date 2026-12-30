package com.hubery.byd.auto.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.bytedance.speech.speechengine.SpeechEngine
import com.bytedance.speech.speechengine.SpeechEngineDefines
import com.bytedance.speech.speechengine.SpeechEngineGenerator
import com.hubery.byd.auto.manager.VehicleStateManager
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.util.FileLogger
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    LISTENING,
    SPEAKING,
    TOOL_EXECUTING,
    ERROR
}

data class VoiceUiSnapshot(
    val state: VoiceSessionState = VoiceSessionState.IDLE,
    val isMuted: Boolean = false,
    val userText: String = "",
    val assistantText: String = "",
    val toolBadgeText: String = "",
    val toolBadgeOk: Boolean = true,
    val statusDetail: String = "",
    val sessionId: String = "",
    val logId: String = ""
)

@SuppressLint("StaticFieldLeak")
object DoubaoVoiceEngineManager {

    private const val TAG = "DoubaoVoiceEngine"
    private const val AEC_ASSET_NAME = "aec.model"
    private const val AEC_FILE_SUBPATH = "voice/aec.model"
    private const val ENGINE_UID = "hubery_byd_auto_car"
    private const val END_SESSION_AUDIO_DELAY_MS = 350L
    private const val END_SESSION_FALLBACK_MS = 6_000L
    private const val POST_CLOSE_ACTION_DELAY_MS = 120L
    private const val POST_REPLY_AUDIO_DELAY_MS = 250L
    private const val VOICE_SILENCE_TIMEOUT_MS = 30_000L
    private const val TTS_AUDIBLE_AMPLITUDE_THRESHOLD = 0.03f
    private const val VOICE_WATCHDOG_INTERVAL_MS = 1_000L

    fun interface StateListener {
        fun onSnapshotChanged(snapshot: VoiceUiSnapshot)
    }

    fun interface AmplitudeListener {
        fun onAmplitude(level: Float)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerThread = HandlerThread("DoubaoVoiceWorker").apply { start() }
    private val workerHandler = Handler(workerThread.looper)
    private val toolExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DoubaoVoiceTool").apply { isDaemon = true }
    }

    private val listeners = CopyOnWriteArraySet<StateListener>()
    private val amplitudeListeners = CopyOnWriteArraySet<AmplitudeListener>()
    private val sessionToken = AtomicInteger(0)
    private val lastAmplitudeDispatchAt = AtomicLong(0L)
    // Last time human voice activity was observed (ASR events / TTS playback / SDK VAD).
    private val lastVoiceActivityAt = AtomicLong(0L)
    private const val AMPLITUDE_DISPATCH_INTERVAL_MS = 33L

    @Volatile
    var environmentPrepared: Boolean = false
        private set

    @Volatile
    var environmentErrorCode: Int? = null
        private set

    @Volatile
    var lastLogId: String = ""
        private set

    @Volatile
    var lastSessionId: String = ""
        private set

    @Volatile
    var currentSnapshot: VoiceUiSnapshot = VoiceUiSnapshot()
        private set

    private var appContext: Context? = null
    private var speechEngine: SpeechEngine? = null
    private var activeConfig: VoiceAssistantConfig? = null
    private var currentToken: Int = 0
    private var engineRunning: Boolean = false
    private var pendingCloseAfterReply: Boolean = false
    private val pendingPostCloseActions = mutableListOf<() -> Unit>()
    private var pendingReleaseAudioFocusAfterReply: Boolean = false
    private val pendingPostReplyActions = mutableListOf<() -> Unit>()
    private var pendingPostReplyRunnable: Runnable? = null

    private var userDraftBuffer = StringBuilder()
    private val assistantTranscript = AssistantTranscriptAccumulator()
    private var activeUserItemId = ""
    private var lastConfirmedUserText = ""
    private var lastConfirmedAssistantText = ""

    // Web-search session bookkeeping. Stage 0: configured search type; 1: server default type;
    // 2: web search disabled (final safe fallback).
    private var activeSessionWebSearch: Boolean = false
    private var webSearchStage: Int = 0
    private var sessionCreatedToken: Int = 0
    private val loggedUnknownEventTypes = HashSet<String>()
    private val downlinkEventCounts = LinkedHashMap<String, Int>()

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val voiceRecordDumpManager = VoiceRecordDumpManager()

    private val idleTimeoutRunnable = Runnable {
        val token = currentToken
        if (isTokenActive(token) && currentSnapshot.state != VoiceSessionState.IDLE) {
            FileLogger.i(TAG, "Idle timeout reached, stopping voice session")
            stopSession("长时间无对话，已自动挂断")
        }
    }

    private val voiceWatchdogRunnable = object : Runnable {
        override fun run() {
            mainHandler.removeCallbacks(this)
            val token = currentToken
            if (isTokenActive(token) && isSessionActive()) {
                val silentForMs = SystemClock.elapsedRealtime() - lastVoiceActivityAt.get()
                if (silentForMs >= VOICE_SILENCE_TIMEOUT_MS) {
                    FileLogger.i(TAG, "No voice activity for ${silentForMs}ms, auto-stopping voice session")
                    stopSession("30 秒无人声，已自动退出")
                    return
                }
                mainHandler.postDelayed(this, VOICE_WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private fun markVoiceActivity() {
        lastVoiceActivityAt.set(SystemClock.elapsedRealtime())
    }

    private val fallbackCloseRunnable = Runnable {
        val token = currentToken
        if (isTokenActive(token) && pendingCloseAfterReply) {
            FileLogger.i(TAG, "End-session fallback timer fired")
            stopSession("对话已结束")
        }
    }

    private val fallbackPostReplyRunnable = Runnable {
        val token = currentToken
        if (isTokenActive(token) && !pendingCloseAfterReply) {
            FileLogger.i(TAG, "Post-reply fallback timer fired")
            flushPendingPostReplyOnWorker(token)
        }
    }

    fun addListener(listener: StateListener) {
        listeners.add(listener)
        mainHandler.post { listener.onSnapshotChanged(currentSnapshot) }
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun addAmplitudeListener(listener: AmplitudeListener) {
        amplitudeListeners.add(listener)
    }

    fun removeAmplitudeListener(listener: AmplitudeListener) {
        amplitudeListeners.remove(listener)
    }

    fun isSessionActive(): Boolean {
        return currentSnapshot.state == VoiceSessionState.CONNECTING ||
            currentSnapshot.state == VoiceSessionState.LISTENING ||
            currentSnapshot.state == VoiceSessionState.SPEAKING ||
            currentSnapshot.state == VoiceSessionState.TOOL_EXECUTING
    }

    fun isAecModelReady(context: Context): Boolean {
        val file = File(context.applicationContext.filesDir, AEC_FILE_SUBPATH)
        if (file.exists() && file.length() > 0L) return true
        return try {
            context.applicationContext.assets.open(AEC_ASSET_NAME).use { it.available() > 0 }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Initializes TTNet/Frontier global environment on the main thread during Application.onCreate.
     */
    fun prepareEnvironment(application: Application) {
        appContext = application.applicationContext
        if (environmentPrepared) return
        val config = VoiceAssistantConfigStore.load(application)
        val frontierJson = JSONObject()
            .put("url", config.frontierUrl)
            .put("headers", JSONObject())
            .toString()
        runCatching {
            SpeechEngineGenerator.PrepareEnvironment(
                application.applicationContext,
                application,
                frontierJson,
                false
            )
        }.onSuccess { code ->
            environmentErrorCode = code
            environmentPrepared = code == SpeechEngineDefines.ERR_NO_ERROR
            if (environmentPrepared) {
                FileLogger.i(TAG, "PrepareEnvironment succeeded url=${config.frontierUrl}")
            } else {
                FileLogger.w(TAG, "PrepareEnvironment failed code=$code url=${config.frontierUrl}")
            }
        }.onFailure { error ->
            environmentErrorCode = -1
            environmentPrepared = false
            FileLogger.e(TAG, "PrepareEnvironment threw exception", error)
        }
    }

    fun startSession(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx

        val config = VoiceAssistantConfigStore.load(ctx)
        val apiKey = config.effectiveApiKey()
        if (apiKey.isEmpty()) {
            publishSnapshot(
                VoiceUiSnapshot(
                    state = VoiceSessionState.ERROR,
                    statusDetail = "尚未配置 API Key"
                )
            )
            return
        }

        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            publishSnapshot(
                VoiceUiSnapshot(
                    state = VoiceSessionState.ERROR,
                    statusDetail = "缺少麦克风录音权限"
                )
            )
            return
        }

        val token = sessionToken.incrementAndGet()
        workerHandler.post {
            // A new user-initiated session starts from the configured web-search preferences.
            webSearchStage = 0
            startSessionOnWorker(ctx, config, apiKey, token)
        }
    }

    fun stopSession(reason: String = "") {
        val closingToken = sessionToken.incrementAndGet()
        workerHandler.post {
            stopSessionOnWorker(reason, closingToken)
        }
    }

    fun toggleMuteRecorder() {
        workerHandler.post {
            val engine = speechEngine ?: return@post
            if (!engineRunning) return@post
            val nextMuted = !currentSnapshot.isMuted
            val directive = if (nextMuted) {
                SpeechEngineDefines.DIRECTIVE_PAUSE_RECORDER
            } else {
                SpeechEngineDefines.DIRECTIVE_RESUME_RECORDER
            }
            val ret = engine.sendDirective(directive, "")
            if (ret == SpeechEngineDefines.ERR_NO_ERROR) {
                updateSnapshot { it.copy(isMuted = nextMuted) }
                FileLogger.i(TAG, "Recorder mute toggled muted=$nextMuted")
            } else {
                FileLogger.w(TAG, "Toggle recorder mute failed ret=$ret")
            }
            resetIdleTimer()
        }
    }

    fun interruptResponse() {
        workerHandler.post {
            val engine = speechEngine ?: return@post
            if (!engineRunning) return@post
            val payload = SeeduplexProtocol.buildResponseCancelPayload()
            val ret = engine.sendDirective(SpeechEngineDefines.DIRECTIVE_SEND_UPLINK_EVENT, payload)
            if (ret == SpeechEngineDefines.ERR_NO_ERROR) {
                updateSnapshot {
                    it.copy(
                        state = VoiceSessionState.LISTENING,
                        statusDetail = "已打断播报"
                    )
                }
                FileLogger.i(TAG, "Sent response.cancel")
            } else {
                FileLogger.w(TAG, "Send response.cancel failed ret=$ret")
            }
            resetIdleTimer()
        }
    }

    private fun startSessionOnWorker(
        ctx: Context,
        config: VoiceAssistantConfig,
        apiKey: String,
        token: Int
    ) {
        if (token != sessionToken.get()) return
        destroyEngineInternal()

        activeConfig = config
        currentToken = token
        markVoiceActivity()
        pendingCloseAfterReply = false
        pendingPostCloseActions.clear()
        clearPendingPostReplyState()
        userDraftBuffer.setLength(0)
        assistantTranscript.beginNewTurn()
        activeUserItemId = ""
        lastConfirmedUserText = ""
        lastConfirmedAssistantText = ""
        sessionCreatedToken = 0
        loggedUnknownEventTypes.clear()
        downlinkEventCounts.clear()
        activeSessionWebSearch = config.enableWebSearch

        if (config.useQuicTransport && !environmentPrepared) {
            (ctx as? Application)?.let { prepareEnvironment(it) }
            if (!environmentPrepared) {
                FileLogger.w(
                    TAG,
                    "Frontier environment not ready (code=$environmentErrorCode); continuing may fail in QUIC mode"
                )
            }
        }

        val sessionId = UUID.randomUUID().toString()
        lastSessionId = sessionId
        requestAudioFocus(ctx)
        voiceRecordDumpManager.startSession(config.enableRecordDump)

        publishSnapshot(
            VoiceUiSnapshot(
                state = VoiceSessionState.CONNECTING,
                statusDetail = "正在建立全双工语音连接…",
                sessionId = sessionId
            )
        )

        val engine = try {
            SpeechEngineGenerator.getInstance()
        } catch (error: Throwable) {
            FileLogger.e(TAG, "Failed to get SpeechEngine instance", error)
            handleEngineErrorOnWorker(token, "语音引擎加载失败：${error.message}")
            return
        }

        val handle = engine.createEngine()
        if (handle == 0L || handle == -1L) {
            runCatching { engine.destroyEngine() }
            handleEngineErrorOnWorker(token, "创建语音引擎句柄失败")
            return
        }

        speechEngine = engine
        engine.setContext(ctx)

        val targetAddress = VoiceAssistantConfigStore.resolveDialogAddress(config)
        val transportType = if (config.useQuicTransport) {
            SpeechEngineDefines.TRANSPORT_TYPE_QUIC
        } else {
            SpeechEngineDefines.TRANSPORT_TYPE_WEBSOCKET
        }

        // Required configuration
        engine.setOptionString(SpeechEngineDefines.PARAMS_KEY_API_KEY_STRING, apiKey)
        engine.setOptionInt(
            SpeechEngineDefines.PARAMS_KEY_PROTOCOL_TYPE_INT,
            SpeechEngineDefines.PROTOCOL_TYPE_SEED_DUPLEX
        )
        engine.setOptionInt(
            SpeechEngineDefines.PARAMS_KEY_TRANSPORT_TYPE_INT,
            transportType
        )
        engine.setOptionString(
            SpeechEngineDefines.PARAMS_KEY_ENGINE_NAME_STRING,
            SpeechEngineDefines.DIALOG_ENGINE
        )
        engine.setOptionString(SpeechEngineDefines.PARAMS_KEY_UID_STRING, ENGINE_UID)
        engine.setOptionString(
            SpeechEngineDefines.PARAMS_KEY_DIALOG_ADDRESS_STRING,
            targetAddress
        )
        engine.setOptionString(
            SpeechEngineDefines.PARAMS_KEY_DIALOG_URI_STRING,
            config.dialogUri
        )

        // Optional audio & logging configuration
        engine.setOptionString(
            SpeechEngineDefines.PARAMS_KEY_LOG_LEVEL_STRING,
            SpeechEngineDefines.LOG_LEVEL_WARN
        )
        engine.setOptionString(
            SpeechEngineDefines.PARAMS_KEY_RECORDER_TYPE_STRING,
            SpeechEngineDefines.RECORDER_TYPE_RECORDER
        )
        // 车机扬声器播放的第三方音乐（汽水音乐等）不是本引擎播放器输出，
        // SDK 的软件 AEC 只以自身播放器音频作参考，无法消除这类回声。
        // 使用 VOICE_COMMUNICATION 录音预设，让系统/硬件级 AEC 以扬声器总输出为参考，
        // 从麦克风采集里抵消所有外放声音（含第三方音乐），软件 AEC 继续消除 TTS 回声。
        engine.setOptionInt(
            SpeechEngineDefines.PARAMS_KEY_RECORDER_PRESET_INT,
            SpeechEngineDefines.RECORDER_PRESET_VOICE_COMMUNICATION
        )
        FileLogger.i(TAG, "Recorder preset=VOICE_COMMUNICATION (system AEC enabled)")
        engine.setOptionBoolean(
            SpeechEngineDefines.PARAMS_KEY_DIALOG_ENABLE_PLAYER_BOOL,
            true
        )
        engine.setOptionBoolean(
            SpeechEngineDefines.PARAMS_KEY_DIALOG_ENABLE_RECORDER_AUDIO_CALLBACK_BOOL,
            true
        )
        engine.setOptionBoolean(
            SpeechEngineDefines.PARAMS_KEY_DIALOG_ENABLE_PLAYER_AUDIO_CALLBACK_BOOL,
            true
        )

        val aecPath = ensureAecModelFile(ctx)
        if (!aecPath.isNullOrEmpty()) {
            engine.setOptionBoolean(SpeechEngineDefines.PARAMS_KEY_ENABLE_AEC_BOOL, true)
            engine.setOptionString(SpeechEngineDefines.PARAMS_KEY_AEC_MODEL_PATH_STRING, aecPath)
        } else {
            engine.setOptionBoolean(SpeechEngineDefines.PARAMS_KEY_ENABLE_AEC_BOOL, false)
            FileLogger.w(TAG, "AEC model unavailable; software AEC disabled")
        }

        val initRet = engine.initEngine()
        if (initRet != SpeechEngineDefines.ERR_NO_ERROR) {
            FileLogger.e(TAG, "initEngine failed ret=$initRet")
            handleEngineErrorOnWorker(token, "引擎初始化失败（码 $initRet）")
            return
        }

        engine.setContext(ctx)
        engine.setListener(createListener(token))

        val tools = if (config.enableVehicleTools) {
            VoiceVehicleToolRegistry.buildToolsJsonArray()
        } else {
            null
        }
        val sessionCreateJson = SeeduplexProtocol.buildSessionCreatePayload(
            sessionId = sessionId,
            config = config,
            tools = tools,
            initialVehicleContext = readInitialVehicleContext(ctx)
        )

        val startRet = engine.sendDirective(
            SpeechEngineDefines.DIRECTIVE_START_ENGINE,
            sessionCreateJson
        )
        if (startRet != SpeechEngineDefines.ERR_NO_ERROR) {
            FileLogger.e(TAG, "DIRECTIVE_START_ENGINE failed ret=$startRet")
            handleEngineErrorOnWorker(token, "启动语音会话失败（码 $startRet）")
            return
        }

        engineRunning = true
        resetIdleTimer()
        FileLogger.i(
            TAG,
            "Voice session start directive sent session=$sessionId" +
                " transport=${if (config.useQuicTransport) "QUIC" else "WS"}" +
                " address=$targetAddress uri=${config.dialogUri}" +
                " key=${VoiceAssistantConfigStore.maskedApiKey(apiKey)}" +
                " tools=${config.enableVehicleTools}" +
                " webSearch=${config.enableWebSearch}" +
                " webSearchType=${config.webSearchType}" +
                " webSearchKey=${VoiceAssistantConfigStore.maskedApiKey(config.effectiveWebSearchApiKey())}"
        )
    }

    private fun readInitialVehicleContext(ctx: Context): String {
        val state = VehicleStateManager.getInstance()
        var driverTemp = state.acDriverTemp
        var passengerTemp = state.acPassengerTemp
        var windLevel = state.acWindLevel
        runCatching {
            val ac = BYDCoreService.acDevice ?: state.acDevice ?: BYDAutoAcDevice(ctx)
            if (ac.isAvailable) {
                val d = ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)
                if (d in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C) driverTemp = d
                val p = ac.getTemprature(BYDAutoAcDevice.AREA_PASSENGER)
                if (p in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C) passengerTemp = p
                val w = ac.getAcWindLevel()
                if (w in 0..7) windLevel = w
            }
        }.onFailure {
            FileLogger.w(TAG, "Read initial AC state failed: ${it.message}")
        }
        return SeeduplexProtocol.buildAcStateContext(driverTemp, passengerTemp, windLevel)
    }

    private fun stopSessionOnWorker(reason: String, closingToken: Int) {
        if (closingToken != sessionToken.get()) return
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.removeCallbacks(voiceWatchdogRunnable)
        mainHandler.removeCallbacks(fallbackCloseRunnable)
        val wasPendingClose = pendingCloseAfterReply
        pendingCloseAfterReply = false
        val postReplyActions = pendingPostReplyActions.toList()
        clearPendingPostReplyState()
        val deferredActions = buildList {
            if (wasPendingClose && pendingPostCloseActions.isNotEmpty()) {
                addAll(pendingPostCloseActions)
            }
            if (postReplyActions.isNotEmpty()) {
                addAll(postReplyActions)
            }
        }
        pendingPostCloseActions.clear()
        currentToken = 0

        destroyEngineInternal()
        abandonAudioFocus()
        voiceRecordDumpManager.finishSession()

        if (deferredActions.isNotEmpty()) {
            workerHandler.postDelayed({
                if (closingToken != sessionToken.get()) return@postDelayed
                deferredActions.forEach { action ->
                    runCatching { action() }
                        .onFailure { error ->
                            FileLogger.w(TAG, "Post-close action failed: ${error.message}")
                        }
                }
            }, POST_CLOSE_ACTION_DELAY_MS)
        }

        FileLogger.i(TAG, "Voice session downlink events=$downlinkEventCounts")
        publishSnapshot(
            VoiceUiSnapshot(
                state = VoiceSessionState.IDLE,
                statusDetail = reason,
                sessionId = lastSessionId,
                logId = lastLogId
            )
        )
        FileLogger.i(TAG, "Voice session stopped reason=$reason")
    }

    private fun destroyEngineInternal() {
        val engine = speechEngine
        speechEngine = null
        val wasRunning = engineRunning
        engineRunning = false
        if (engine != null) {
            if (wasRunning) {
                runCatching {
                    engine.sendDirective(
                        SpeechEngineDefines.DIRECTIVE_SYNC_STOP_ENGINE,
                        SeeduplexProtocol.buildSessionClosePayload()
                    )
                }.onFailure { error ->
                    FileLogger.w(TAG, "SYNC_STOP_ENGINE failed: ${error.message}")
                }
            }
            runCatching {
                engine.destroyEngine()
            }.onFailure { error ->
                FileLogger.w(TAG, "destroyEngine failed: ${error.message}")
            }
        }
    }

    private fun handleEngineErrorOnWorker(token: Int, detail: String) {
        if (token != sessionToken.get()) return
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.removeCallbacks(voiceWatchdogRunnable)
        mainHandler.removeCallbacks(fallbackCloseRunnable)
        pendingCloseAfterReply = false
        pendingPostCloseActions.clear()
        clearPendingPostReplyState()
        destroyEngineInternal()
        abandonAudioFocus()
        voiceRecordDumpManager.finishSession()
        publishSnapshot(
            VoiceUiSnapshot(
                state = VoiceSessionState.ERROR,
                statusDetail = detail,
                sessionId = lastSessionId,
                logId = lastLogId
            )
        )
    }

    private fun createListener(token: Int): SpeechEngine.SpeechListener {
        return object : SpeechEngine.SpeechListener {
            override fun onSpeechMessage(type: Int, data: ByteArray?, len: Int) {
                if (type == SpeechEngineDefines.MESSAGE_TYPE_DIALOG_RECORDER_AUDIO ||
                    type == SpeechEngineDefines.MESSAGE_TYPE_DIALOG_PLAYER_AUDIO
                ) {
                    if (token == sessionToken.get() && data != null && len >= 2) {
                        if (type == SpeechEngineDefines.MESSAGE_TYPE_DIALOG_RECORDER_AUDIO) {
                            voiceRecordDumpManager.writeFrame(data, len)
                        }
                        handleAudioAmplitudeFast(type, data, len)
                    }
                    return
                }
                if (token == sessionToken.get() &&
                    (type == SpeechEngineDefines.MESSAGE_TYPE_VAD_BEGIN ||
                        type == SpeechEngineDefines.MESSAGE_TYPE_SIL2SPEECH ||
                        type == SpeechEngineDefines.MESSAGE_TYPE_SPEECH ||
                        type == SpeechEngineDefines.MESSAGE_TYPE_SPEECH_SILENCE)
                ) {
                    markVoiceActivity()
                }
                val payload = if (data != null && len > 0) {
                    String(data, 0, len.coerceAtMost(data.size), StandardCharsets.UTF_8)
                } else {
                    ""
                }
                // Never call SDK directives synchronously on the callback thread.
                workerHandler.post {
                    handleSpeechMessageOnWorker(token, type, payload)
                }
            }

            override fun onSpeechLogid(logid: String?) {
                if (!logid.isNullOrBlank()) {
                    lastLogId = logid
                    FileLogger.d(TAG, "SDK logid=$logid")
                }
            }
        }
    }

    private fun handleSpeechMessageOnWorker(token: Int, type: Int, payload: String) {
        if (token != sessionToken.get()) return
        when (type) {
            SpeechEngineDefines.MESSAGE_TYPE_ENGINE_START -> {
                FileLogger.i(TAG, "Callback ENGINE_START")
                engineRunning = true
            }
            SpeechEngineDefines.MESSAGE_TYPE_ENGINE_STOP -> {
                FileLogger.i(TAG, "Callback ENGINE_STOP")
                if (currentSnapshot.state != VoiceSessionState.ERROR) {
                    stopSessionOnWorker("", sessionToken.incrementAndGet())
                }
            }
            SpeechEngineDefines.MESSAGE_TYPE_ENGINE_ERROR -> {
                FileLogger.e(TAG, "Callback ENGINE_ERROR payload=${payload.take(200)}")
                if (maybeRetryWithoutWebSearch(token, "", payload)) {
                    return
                }
                handleEngineErrorOnWorker(token, formatFriendlyError("", payload))
            }
            SpeechEngineDefines.MESSAGE_TYPE_DIALOG_DOWNLINK_EVENT -> {
                handleDownlinkEventOnWorker(token, payload)
            }
            else -> Unit
        }
    }

    private fun handleDownlinkEventOnWorker(token: Int, payload: String) {
        if (token != sessionToken.get()) return
        val parsed = SeeduplexProtocol.parseDownlinkEvent(payload)
        val eventName = parsed.javaClass.simpleName ?: "Unknown"
        downlinkEventCounts[eventName] = (downlinkEventCounts[eventName] ?: 0) + 1
        when (val event = parsed) {
            is SeeduplexDownlinkEvent.SessionCreated -> {
                sessionCreatedToken = token
                if (event.sessionId.isNotEmpty()) lastSessionId = event.sessionId
                if (event.logId.isNotEmpty()) lastLogId = event.logId
                FileLogger.i(
                    TAG,
                    "session.created id=$lastSessionId logId=$lastLogId webSearch=$activeSessionWebSearch"
                )
                updateSnapshot {
                    it.copy(
                        state = VoiceSessionState.LISTENING,
                        statusDetail = "",
                        sessionId = lastSessionId,
                        logId = lastLogId
                    )
                }
                resetIdleTimer()
                val cfg = activeConfig
                if (cfg != null && cfg.enableGreeting && cfg.greetingText.isNotBlank()) {
                    val greetJson = SeeduplexProtocol.buildSpeechTextCommitPayload(cfg.greetingText)
                    speechEngine?.sendDirective(
                        SpeechEngineDefines.DIRECTIVE_SEND_UPLINK_EVENT,
                        greetJson
                    )
                    lastConfirmedAssistantText = cfg.greetingText
                    updateSnapshot { it.copy(assistantText = cfg.greetingText) }
                }
            }
            is SeeduplexDownlinkEvent.SessionClosed -> {
                FileLogger.i(TAG, "session.closed received")
                stopSessionOnWorker("", sessionToken.incrementAndGet())
            }
            is SeeduplexDownlinkEvent.AsrStarted -> {
                userDraftBuffer.setLength(0)
                activeUserItemId = ""
                // A new user utterance starts a new answer turn: clear the previous answer.
                assistantTranscript.beginNewTurn()
                updateSnapshot { it.copy(userText = "", assistantText = "") }
                markVoiceActivity()
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AsrDelta -> {
                // Downlink ASR deltas may be incremental chunks or the current utterance snapshot.
                // Merge smartly so neither form drops the leading words.
                val incoming = event.text
                var newTurn = false
                if (event.itemId.isNotEmpty() && event.itemId != activeUserItemId) {
                    if (activeUserItemId.isNotEmpty() || currentSnapshot.assistantText.isNotEmpty()) {
                        assistantTranscript.beginNewTurn()
                        newTurn = true
                    }
                    activeUserItemId = event.itemId
                }
                if (incoming.isNotEmpty()) {
                    val existing = userDraftBuffer.toString()
                    val merged = when {
                        existing.isEmpty() -> incoming
                        incoming.startsWith(existing) -> incoming
                        existing.startsWith(incoming) -> existing
                        else -> existing + incoming
                    }
                    if (existing.isEmpty()) {
                        FileLogger.i(TAG, "ASR delta started chars=${incoming.length}")
                    }
                    userDraftBuffer.setLength(0)
                    userDraftBuffer.append(merged)
                    updateSnapshot {
                        it.copy(
                            userText = merged,
                            assistantText = if (newTurn) "" else it.assistantText
                        )
                    }
                }
                markVoiceActivity()
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AsrCompleted -> {
                var newTurn = false
                if (event.itemId.isNotEmpty() && event.itemId != activeUserItemId) {
                    if (activeUserItemId.isNotEmpty() || currentSnapshot.assistantText.isNotEmpty()) {
                        assistantTranscript.beginNewTurn()
                        newTurn = true
                    }
                    activeUserItemId = event.itemId
                }
                val text = event.transcript.ifEmpty { userDraftBuffer.toString() }
                userDraftBuffer.setLength(0)
                lastConfirmedUserText = text
                if (text.isNotEmpty()) {
                    updateSnapshot {
                        it.copy(
                            userText = text,
                            assistantText = if (newTurn) "" else it.assistantText
                        )
                    }
                }
                FileLogger.i(TAG, "ASR completed chars=${text.length}")
                markVoiceActivity()
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AsrFailed -> {
                FileLogger.w(TAG, "ASR failed: ${event.message}")
            }
            is SeeduplexDownlinkEvent.AssistantTextDelta -> {
                val outcome = assistantTranscript.onDelta(
                    responseId = event.responseId,
                    itemId = event.itemId,
                    delta = event.delta
                )
                if (outcome.itemStarted) {
                    FileLogger.i(
                        TAG,
                        "Assistant text started responseId=${event.responseId} itemId=${event.itemId}"
                    )
                } else if (outcome.segmentSwitched) {
                    FileLogger.i(
                        TAG,
                        "Assistant text new segment responseId=${event.responseId} itemId=${event.itemId} prevChars=${outcome.displayText.length - outcome.itemText.length}"
                    )
                }
                updateSnapshot {
                    it.copy(
                        state = VoiceSessionState.SPEAKING,
                        assistantText = outcome.displayText
                    )
                }
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AssistantTextDone -> {
                val outcome = assistantTranscript.onDone(
                    responseId = event.responseId,
                    itemId = event.itemId,
                    doneText = event.text
                )
                val displayText = outcome.displayText
                if (displayText.isNotEmpty()) {
                    lastConfirmedAssistantText = displayText
                    updateSnapshot { it.copy(assistantText = displayText) }
                }
                FileLogger.i(
                    TAG,
                    "Assistant text done responseId=${event.responseId} itemId=${event.itemId}" +
                        " eventChars=${outcome.eventChars} draftChars=${outcome.draftChars}" +
                        " usedDraftFallback=${outcome.usedDraftFallback}" +
                        " itemChars=${outcome.itemText.length} totalChars=${displayText.length}"
                )
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AssistantAudioStarted -> {
                // Keep any text deltas already received: depending on event ordering
                // response.output_audio.started can arrive after the first text deltas.
                updateSnapshot { it.copy(state = VoiceSessionState.SPEAKING) }
                markVoiceActivity()
                resetIdleTimer()
            }
            is SeeduplexDownlinkEvent.AssistantAudioDone -> {
                markVoiceActivity()
                if (pendingCloseAfterReply) {
                    mainHandler.removeCallbacks(fallbackCloseRunnable)
                    mainHandler.postDelayed({
                        if (isTokenActive(token) && pendingCloseAfterReply) {
                            stopSession("对话已结束")
                        }
                    }, END_SESSION_AUDIO_DELAY_MS)
                } else {
                    updateSnapshot {
                        it.copy(
                            state = VoiceSessionState.LISTENING,
                            statusDetail = ""
                        )
                    }
                    resetIdleTimer()
                    if (pendingReleaseAudioFocusAfterReply || pendingPostReplyActions.isNotEmpty()) {
                        workerHandler.removeCallbacks(fallbackPostReplyRunnable)
                        pendingPostReplyRunnable?.let { workerHandler.removeCallbacks(it) }
                        val runnable = Runnable {
                            pendingPostReplyRunnable = null
                            if (isTokenActive(token) && !pendingCloseAfterReply) {
                                flushPendingPostReplyOnWorker(token)
                            }
                        }
                        pendingPostReplyRunnable = runnable
                        workerHandler.postDelayed(runnable, POST_REPLY_AUDIO_DELAY_MS)
                    }
                }
            }
            is SeeduplexDownlinkEvent.FunctionCallRequested -> {
                handleFunctionCalls(token, event.items)
            }
            is SeeduplexDownlinkEvent.ResponseCanceled -> {
                val keptText = assistantTranscript.onCancel()
                updateSnapshot {
                    it.copy(
                        state = VoiceSessionState.LISTENING,
                        assistantText = keptText.ifEmpty { it.assistantText }
                    )
                }
                resetIdleTimer()
                if (!pendingCloseAfterReply && (pendingReleaseAudioFocusAfterReply || pendingPostReplyActions.isNotEmpty())) {
                    flushPendingPostReplyOnWorker(token)
                }
            }
            is SeeduplexDownlinkEvent.ErrorEvent -> {
                FileLogger.e(TAG, "Downlink error code=${event.code} msg=${event.message.take(200)}")
                if (maybeRetryWithoutWebSearch(token, event.code, event.message)) {
                    return
                }
                handleEngineErrorOnWorker(token, formatFriendlyError(event.code, event.message))
            }
            is SeeduplexDownlinkEvent.SessionUpdated -> Unit
            is SeeduplexDownlinkEvent.ResponseDone -> {
                val before = assistantTranscript.displayText()
                val displayText = assistantTranscript.onResponseDone(event.responseId, event.text)
                if (displayText != before && displayText.isNotEmpty()) {
                    lastConfirmedAssistantText = displayText
                    updateSnapshot { it.copy(assistantText = displayText) }
                }
                if (event.text.isNotEmpty()) {
                    FileLogger.i(
                        TAG,
                        "Assistant response.done responseId=${event.responseId}" +
                            " eventChars=${event.text.length} totalChars=${displayText.length}"
                    )
                }
            }
            is SeeduplexDownlinkEvent.Unknown -> {
                // Log each unhandled event type once per session to keep diagnostics useful
                // without spamming the log with every audio chunk.
                val unknownType = event.type.ifEmpty { "<missing-type>" }
                if (loggedUnknownEventTypes.add(unknownType)) {
                    FileLogger.i(TAG, "Unhandled downlink event type=$unknownType")
                }
            }
        }
    }

    private fun handleFunctionCalls(token: Int, calls: List<VoiceToolCallRequest>) {
        if (calls.isEmpty()) {
            FileLogger.w(TAG, "Function call event contained no parsable items; keeping normal response path")
            return
        }
        val ctx = appContext ?: return
        FileLogger.i(TAG, "Function calls requested count=${calls.size} names=${calls.map { it.name }}")

        updateSnapshot {
            it.copy(
                state = VoiceSessionState.TOOL_EXECUTING,
                statusDetail = "正在执行指令…"
            )
        }
        resetIdleTimer()

        toolExecutor.execute {
            val executor = VoiceVehicleToolExecutor(BydVehicleControlBackend(ctx))
            val outcomes = calls.map { call ->
                runCatching { executor.execute(call) }
                    .getOrElse { error ->
                        FileLogger.e(TAG, "Tool execution crashed name=${call.name}", error)
                        VoiceToolExecutionOutcome(
                            output = VoiceToolCallOutput(
                                callId = call.callId,
                                resultText = JSONObject()
                                    .put("ok", false)
                                    .put("detail", "执行异常：${error.message ?: "unknown"}")
                                    .toString()
                            ),
                            ok = false,
                            badgeText = "执行异常"
                        )
                    }
            }

            val allOk = outcomes.all { it.ok }
            val badgeText = outcomes.joinToString(" · ") { it.badgeText }
            val shouldClose = outcomes.any { it.shouldCloseSessionAfterReply }
            val postCloseActions = outcomes.mapNotNull { it.postCloseAction }
            val shouldReleaseFocus = outcomes.any { it.shouldReleaseAudioFocusAfterReply }
            val postReplyActions = outcomes.mapNotNull { it.postReplyAction }
            val payload = SeeduplexProtocol.buildToolOutputCreatePayload(outcomes.map { it.output })

            workerHandler.post {
                if (token != sessionToken.get()) return@post
                updateSnapshot {
                    it.copy(
                        toolBadgeText = badgeText,
                        toolBadgeOk = allOk,
                        statusDetail = if (allOk) "" else badgeText
                    )
                }
                if (shouldClose) {
                    clearPendingPostReplyState()
                    pendingCloseAfterReply = true
                    if (postCloseActions.isNotEmpty()) {
                        pendingPostCloseActions.addAll(postCloseActions)
                    }
                    if (postReplyActions.isNotEmpty()) {
                        pendingPostCloseActions.addAll(postReplyActions)
                    }
                    mainHandler.removeCallbacks(fallbackCloseRunnable)
                    mainHandler.postDelayed(fallbackCloseRunnable, END_SESSION_FALLBACK_MS)
                } else if (shouldReleaseFocus || postReplyActions.isNotEmpty()) {
                    pendingReleaseAudioFocusAfterReply = pendingReleaseAudioFocusAfterReply || shouldReleaseFocus
                    if (postReplyActions.isNotEmpty()) {
                        pendingPostReplyActions.addAll(postReplyActions)
                    }
                    workerHandler.removeCallbacks(fallbackPostReplyRunnable)
                    workerHandler.postDelayed(fallbackPostReplyRunnable, END_SESSION_FALLBACK_MS)
                }
                val engine = speechEngine
                if (engine != null && engineRunning) {
                    val ret = engine.sendDirective(
                        SpeechEngineDefines.DIRECTIVE_SEND_UPLINK_EVENT,
                        payload
                    )
                    FileLogger.i(TAG, "Sent tool outputs count=${outcomes.size} ret=$ret")
                }
            }
        }
    }

    /**
     * If a session with built-in web search enabled fails (typically because the account has
     * not opened the fusion search service or the search key is rejected), transparently
     * retry once with web search disabled so normal chat / vehicle control still works.
     */
    private fun maybeRetryWithoutWebSearch(token: Int, code: String, message: String): Boolean {
        if (token != sessionToken.get()) return false
        if (!activeSessionWebSearch || webSearchStage >= 2) return false
        val cfg = activeConfig ?: return false
        val beforeReady = sessionCreatedToken != token
        val searchRelated = isWebSearchRelatedError(code, message)
        if (!beforeReady && !searchRelated) return false
        if (beforeReady && !searchRelated && isNonSearchSessionError(code, message)) return false
        val ctx = appContext ?: return false
        val apiKey = cfg.effectiveApiKey()
        webSearchStage = if (webSearchStage == 0 && cfg.webSearchType.isBlank()) 2 else webSearchStage + 1
        val nextConfig = when (webSearchStage) {
            1 -> cfg.copy(webSearchType = "")
            else -> cfg.copy(enableWebSearch = false)
        }
        activeSessionWebSearch = nextConfig.enableWebSearch
        FileLogger.w(
            TAG,
            "Web-search session failed code=${code.ifEmpty { "-" }} msg=${message.take(160)}; " +
                "retry stage=$webSearchStage webSearch=${nextConfig.enableWebSearch} " +
                "type=${nextConfig.webSearchType.ifEmpty { "<server-default>" }}"
        )
        val nextToken = sessionToken.incrementAndGet()
        workerHandler.post {
            if (nextToken != sessionToken.get()) return@post
            startSessionOnWorker(ctx, nextConfig, apiKey, nextToken)
        }
        return true
    }

    private fun isWebSearchRelatedError(code: String, message: String): Boolean {
        if (code == "42000020") return true
        val lower = message.lowercase()
        return lower.contains("websearch") ||
            lower.contains("web_search") ||
            lower.contains("volc_web") ||
            lower.contains("web_agent") ||
            lower.contains("bot_id") ||
            lower.contains("search api") ||
            lower.contains("联网") ||
            lower.contains("搜索服务")
    }

    private fun isNonSearchSessionError(code: String, message: String): Boolean {
        val lower = message.lowercase()
        return code.startsWith("401") ||
            lower.contains("invalid api key") ||
            lower.contains("unauthorized") ||
            lower.contains("auth") ||
            lower.contains("invalid_speaker") ||
            lower.contains("exceededconcurrent")
    }

    private fun ensureAecModelFile(context: Context): String? {
        return try {
            val outFile = File(context.filesDir, AEC_FILE_SUBPATH)
            if (outFile.exists() && outFile.length() > 0L) {
                return outFile.absolutePath
            }
            outFile.parentFile?.mkdirs()
            context.assets.open(AEC_ASSET_NAME).use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (outFile.length() > 0L) {
                FileLogger.i(TAG, "Extracted AEC model bytes=${outFile.length()}")
                outFile.absolutePath
            } else {
                null
            }
        } catch (error: Exception) {
            FileLogger.e(TAG, "Failed to extract AEC model", error)
            null
        }
    }

    private fun requestAudioFocus(ctx: Context) {
        val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = manager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { /* keep simple */ }
            .build()
        audioFocusRequest = req
        runCatching { manager.requestAudioFocus(req) }
    }

    private fun clearPendingPostReplyState() {
        workerHandler.removeCallbacks(fallbackPostReplyRunnable)
        pendingPostReplyRunnable?.let { workerHandler.removeCallbacks(it) }
        pendingPostReplyRunnable = null
        pendingReleaseAudioFocusAfterReply = false
        pendingPostReplyActions.clear()
    }

    private fun flushPendingPostReplyOnWorker(token: Int) {
        if (!isTokenActive(token)) return
        workerHandler.removeCallbacks(fallbackPostReplyRunnable)
        pendingPostReplyRunnable?.let { workerHandler.removeCallbacks(it) }
        pendingPostReplyRunnable = null

        val shouldReleaseFocus = pendingReleaseAudioFocusAfterReply
        pendingReleaseAudioFocusAfterReply = false
        val actions = if (pendingPostReplyActions.isNotEmpty()) {
            pendingPostReplyActions.toList()
        } else {
            emptyList()
        }
        pendingPostReplyActions.clear()

        if (shouldReleaseFocus) {
            abandonAudioFocus()
            FileLogger.i(TAG, "Released audio focus after reply while keeping voice session active")
        }
        if (actions.isNotEmpty()) {
            val delayMs = if (shouldReleaseFocus) POST_CLOSE_ACTION_DELAY_MS else 0L
            workerHandler.postDelayed({
                if (sessionToken.get() != token && currentToken != 0) return@postDelayed
                actions.forEach { action ->
                    runCatching { action() }
                        .onFailure { error ->
                            FileLogger.w(TAG, "Post-reply action failed: ${error.message}")
                        }
                }
            }, delayMs)
        }
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        val req = audioFocusRequest ?: return
        runCatching { manager.abandonAudioFocusRequest(req) }
        audioFocusRequest = null
    }

    private fun resetIdleTimer() {
        val timeoutMs = (activeConfig?.clampedIdleTimeoutSeconds()
            ?: VoiceAssistantConfig.DEFAULT_IDLE_TIMEOUT_SECONDS) * 1000L
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.removeCallbacks(voiceWatchdogRunnable)
        if (isSessionActive()) {
            mainHandler.postDelayed(idleTimeoutRunnable, timeoutMs)
            mainHandler.postDelayed(voiceWatchdogRunnable, VOICE_WATCHDOG_INTERVAL_MS)
        }
    }

    private fun isTokenActive(token: Int): Boolean {
        return token != 0 && token == sessionToken.get()
    }

    private fun formatFriendlyError(code: String, message: String): String {
        val lower = message.lowercase()
        return when {
            code.startsWith("401") || lower.contains("auth") || lower.contains("api key") ->
                "API Key 鉴权失败，请检查密钥"
            lower.contains("invalid_speaker") || lower.contains("invalidspeaker") ->
                "音色 ID 无效，请在设置中更换音色"
            lower.contains("exceededconcurrent") ->
                "并发会话数超限，请稍后重试"
            lower.contains("timeout") ->
                "语音服务连接超时，请检查网络"
            code.isNotEmpty() ->
                "服务错误($code)：${message.take(60)}"
            else -> message.take(80).ifEmpty { "语音连接失败" }
        }
    }

    private fun updateSnapshot(transform: (VoiceUiSnapshot) -> VoiceUiSnapshot) {
        publishSnapshot(transform(currentSnapshot))
    }

    private fun publishSnapshot(snapshot: VoiceUiSnapshot) {
        currentSnapshot = snapshot
        FloatVoiceBallManager.updateState(snapshot.state)
        mainHandler.post {
            listeners.forEach { it.onSnapshotChanged(snapshot) }
        }
    }

    /**
     * Computes a lightweight normalized RMS level (0f..1f) directly from PCM 16-bit LE bytes
     * without allocating strings or touching the worker queue.
     */
    private fun handleAudioAmplitudeFast(type: Int, data: ByteArray, len: Int) {
        val currentState = currentSnapshot.state
        val isPlayerFrame = type == SpeechEngineDefines.MESSAGE_TYPE_DIALOG_PLAYER_AUDIO
        if (isPlayerFrame && currentState != VoiceSessionState.SPEAKING) return
        if (!isPlayerFrame && currentState != VoiceSessionState.LISTENING) return

        val now = SystemClock.elapsedRealtime()
        val prev = lastAmplitudeDispatchAt.get()
        if (now - prev < AMPLITUDE_DISPATCH_INTERVAL_MS) return
        if (!lastAmplitudeDispatchAt.compareAndSet(prev, now)) return

        val safeLen = len.coerceAtMost(data.size)
        var sumSquares = 0.0
        var count = 0
        // Sample every 4th 16-bit sample (stride = 8 bytes) to keep CPU negligible.
        var i = 0
        while (i + 1 < safeLen) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSquares += sample.toDouble() * sample.toDouble()
            count++
            i += 8
        }
        if (count == 0) return
        val rms = sqrt(sumSquares / count) / 32768.0
        // Boost typical speech RMS (~0.02..0.25) into visually expressive 0..1 range.
        val normalized = (rms * 4.5).toFloat().coerceIn(0f, 1f)
        // Recorder frames are not proof of human voice (car noise/music also produce energy);
        // only TTS playback frames are verified voice.
        if (isPlayerFrame && normalized >= TTS_AUDIBLE_AMPLITUDE_THRESHOLD) {
            markVoiceActivity()
        }
        if (amplitudeListeners.isNotEmpty()) {
            mainHandler.post {
                amplitudeListeners.forEach { it.onAmplitude(normalized) }
            }
        }
    }
}
