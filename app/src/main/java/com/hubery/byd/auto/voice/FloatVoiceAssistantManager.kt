package com.hubery.byd.auto.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.PermissionAutoGrantManager
import com.hubery.byd.auto.util.FileLogger

/**
 * Full-width, borderless bottom-edge glowing audio-wave overlay anchored directly above the nav bar.
 * Automatically fades out when the session returns to IDLE or shortly after an ERROR.
 */
@SuppressLint("StaticFieldLeak")
object FloatVoiceAssistantManager {

    private const val TAG = "FloatVoiceAssistant"
    private const val ERROR_AUTO_DISMISS_MS = 3_500L
    private const val FADE_IN_MS = 200L
    private const val FADE_OUT_MS = 240L

    private val handler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private var waveView: VoiceWaveView? = null
    private var tvToolBadge: TextView? = null
    private var tvSubtitle: TextView? = null
    private var scrollSubtitle: ScrollView? = null
    private var subtitleMaxHeightPx: Int = 0
    private var lastSubtitleText: String = ""
    private var lastSubtitleState: VoiceSessionState? = null
    private var appContext: Context? = null
    private var isDismissing: Boolean = false
    private var hasEnteredActiveSession: Boolean = false

    @Volatile
    var isShowing: Boolean = false
        private set

    private val autoDismissErrorRunnable = Runnable {
        if (isShowing) {
            FileLogger.i(TAG, "Auto-dismissing voice overlay after error/notice")
            fadeOutAndHide()
        }
    }

    private val stateListener = DoubaoVoiceEngineManager.StateListener { snapshot ->
        if (isShowing) {
            renderSnapshot(snapshot)
        }
    }

    private val amplitudeListener = DoubaoVoiceEngineManager.AmplitudeListener { level ->
        if (isShowing) {
            waveView?.setAmplitude(level)
        }
    }

    fun toggle(context: Context) {
        val ctx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { toggle(ctx) }
            return
        }
        if (isShowing || DoubaoVoiceEngineManager.isSessionActive()) {
            dismissAndStop()
        } else {
            showAndStart(ctx)
        }
    }

    fun showAndStart(context: Context) {
        val ctx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { showAndStart(ctx) }
            return
        }
        appContext = ctx
        handler.removeCallbacks(autoDismissErrorRunnable)
        hasEnteredActiveSession = false
        isDismissing = false

        if (!Settings.canDrawOverlays(ctx)) {
            Toast.makeText(ctx, "请先授予悬浮窗权限以呼出豆包语音", Toast.LENGTH_SHORT).show()
            return
        }

        if (!showOverlay(ctx)) {
            return
        }

        val config = VoiceAssistantConfigStore.load(ctx)
        applyWaveStyle(config.waveStyle)
        val hasKey = config.effectiveApiKey().isNotEmpty()
        val hasMic = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasKey) {
            renderBriefNotice(ctx.getString(R.string.voice_hint_need_key))
            return
        }

        if (!hasMic) {
            PermissionAutoGrantManager.startAutoGrantProcess(ctx)
            renderBriefNotice(ctx.getString(R.string.voice_hint_need_mic))
            return
        }

        DoubaoVoiceEngineManager.startSession(ctx)
    }

    fun dismissAndStop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { dismissAndStop() }
            return
        }
        handler.removeCallbacks(autoDismissErrorRunnable)
        DoubaoVoiceEngineManager.stopSession("")
        fadeOutAndHide()
    }

    fun applyWaveStyle(style: VoiceWaveStyle) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { applyWaveStyle(style) }
            return
        }
        waveView?.setWaveStyle(style)
    }

    private fun showOverlay(ctx: Context): Boolean {
        if (isShowing) {
            rootView?.animate()?.cancel()
            rootView?.alpha = 1f
            return true
        }
        return try {
            val themedContext = ContextThemeWrapper(ctx, R.style.Theme_Hubery_Car)
            val view = LayoutInflater.from(themedContext)
                .inflate(R.layout.layout_float_voice_assistant, null)
            bindViews(view)
            applyResponsiveVoiceLayout(ctx)

            val bottomMarginPx = computeBottomMarginPx(ctx)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
                y = bottomMarginPx
                x = 0
                windowAnimations = 0
            }

            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm
            rootView = view
            view.alpha = 0f
            wm.addView(view, params)
            isShowing = true

            view.animate()
                .alpha(1f)
                .setDuration(FADE_IN_MS)
                .start()

            DoubaoVoiceEngineManager.addListener(stateListener)
            DoubaoVoiceEngineManager.addAmplitudeListener(amplitudeListener)
            waveView?.setWaveStyle(VoiceAssistantConfigStore.load(ctx).waveStyle)
            renderSnapshot(DoubaoVoiceEngineManager.currentSnapshot)
            FileLogger.i(TAG, "Glowing voice wave overlay shown bottomMargin=$bottomMarginPx")
            true
        } catch (error: Exception) {
            FileLogger.e(TAG, "Failed to show voice wave overlay", error)
            clearReferences()
            false
        }
    }

    private fun fadeOutAndHide() {
        val view = rootView
        if (view == null || !isShowing) {
            hideOverlayImmediate()
            return
        }
        if (isDismissing) return
        isDismissing = true
        handler.removeCallbacks(autoDismissErrorRunnable)
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(FADE_OUT_MS)
            .withEndAction { hideOverlayImmediate() }
            .start()
    }

    private fun hideOverlayImmediate() {
        handler.removeCallbacks(autoDismissErrorRunnable)
        DoubaoVoiceEngineManager.removeListener(stateListener)
        DoubaoVoiceEngineManager.removeAmplitudeListener(amplitudeListener)
        val view = rootView
        if (view != null && view.parent != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager?.removeView(view) } }
        }
        isShowing = false
        isDismissing = false
        hasEnteredActiveSession = false
        clearReferences()
    }

    private fun bindViews(root: View) {
        waveView = root.findViewById(R.id.voice_wave_view)
        tvToolBadge = root.findViewById(R.id.tv_voice_tool_badge)
        scrollSubtitle = root.findViewById(R.id.scroll_voice_subtitle)
        tvSubtitle = root.findViewById(R.id.tv_voice_subtitle)
        tvSubtitle?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSubtitleScrollHeight()
        }

        // Tap anywhere on the wave strip to stop & dismiss cleanly (no cluttered buttons).
        root.setOnClickListener {
            dismissAndStop()
        }
    }

    private fun renderBriefNotice(message: String) {
        waveView?.setSessionState(VoiceSessionState.ERROR)
        tvToolBadge?.visibility = View.GONE
        tvSubtitle?.text = message
        lastSubtitleText = message
        fitSubtitleScrollHeight()
        appContext?.let { tvSubtitle?.setTextColor(ContextCompat.getColor(it, R.color.cockpit_amber_text)) }
        handler.removeCallbacks(autoDismissErrorRunnable)
        handler.postDelayed(autoDismissErrorRunnable, ERROR_AUTO_DISMISS_MS)
    }

    private fun renderSnapshot(snapshot: VoiceUiSnapshot) {
        val ctx = appContext ?: return

        when (snapshot.state) {
            VoiceSessionState.CONNECTING,
            VoiceSessionState.LISTENING,
            VoiceSessionState.SPEAKING,
            VoiceSessionState.TOOL_EXECUTING -> {
                hasEnteredActiveSession = true
                handler.removeCallbacks(autoDismissErrorRunnable)
                // 若正处于淡出动画中又重新进入活跃态，取消动画，避免 withEndAction 把浮窗隐藏
                rootView?.animate()?.cancel()
                isDismissing = false
                rootView?.alpha = 1f
            }
            VoiceSessionState.IDLE -> {
                // Auto-dismiss smoothly once the session finishes or is closed.
                if (hasEnteredActiveSession) {
                    fadeOutAndHide()
                    return
                }
            }
            VoiceSessionState.ERROR -> {
                waveView?.setSessionState(VoiceSessionState.ERROR)
                tvToolBadge?.visibility = View.GONE
                val errorText = snapshot.statusDetail.ifBlank { ctx.getString(R.string.voice_status_error) }
                tvSubtitle?.text = errorText
                lastSubtitleText = errorText
                fitSubtitleScrollHeight()
                tvSubtitle?.setTextColor(ContextCompat.getColor(ctx, R.color.cockpit_coral_text))
                handler.removeCallbacks(autoDismissErrorRunnable)
                handler.postDelayed(autoDismissErrorRunnable, ERROR_AUTO_DISMISS_MS)
                return
            }
        }

        waveView?.setSessionState(snapshot.state)

        if (snapshot.toolBadgeText.isNotBlank()) {
            tvToolBadge?.visibility = View.VISIBLE
            tvToolBadge?.text = if (snapshot.toolBadgeOk) "✓ ${snapshot.toolBadgeText}" else "! ${snapshot.toolBadgeText}"
            tvToolBadge?.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (snapshot.toolBadgeOk) R.color.cockpit_mint_text else R.color.cockpit_amber_text
                )
            )
            tvToolBadge?.setBackgroundResource(
                if (snapshot.toolBadgeOk) R.drawable.bg_voice_action_chip else R.drawable.bg_cockpit_pill_amber
            )
        } else {
            tvToolBadge?.visibility = View.GONE
        }

        val subtitle = when {
            snapshot.state == VoiceSessionState.CONNECTING ->
                ctx.getString(R.string.voice_status_connecting)
            snapshot.state == VoiceSessionState.TOOL_EXECUTING ->
                ctx.getString(R.string.voice_status_tool_executing)
            snapshot.state == VoiceSessionState.SPEAKING && snapshot.assistantText.isNotBlank() ->
                snapshot.assistantText
            snapshot.state == VoiceSessionState.LISTENING && snapshot.isMuted ->
                ctx.getString(R.string.voice_status_muted)
            // Keep showing the complete answer after playback finishes (state falls back to
            // LISTENING); the engine clears assistantText as soon as a new user utterance starts.
            snapshot.assistantText.isNotBlank() ->
                snapshot.assistantText
            snapshot.state == VoiceSessionState.LISTENING && snapshot.userText.isNotBlank() ->
                snapshot.userText
            snapshot.state == VoiceSessionState.LISTENING ->
                ctx.getString(R.string.voice_status_listening)
            else -> ctx.getString(R.string.voice_status_connecting)
        }
        val subtitleChanged = lastSubtitleText != subtitle
        if (subtitleChanged) {
            tvSubtitle?.text = subtitle
            lastSubtitleText = subtitle
        }
        tvSubtitle?.setTextColor(
            when (snapshot.state) {
                VoiceSessionState.SPEAKING -> ContextCompat.getColor(ctx, R.color.cockpit_mint_text)
                else -> ContextCompat.getColor(ctx, R.color.cockpit_text_primary)
            }
        )
        if (subtitleChanged) {
            fitSubtitleScrollHeight()
            scrollSubtitleTo(bottom = snapshot.state == VoiceSessionState.SPEAKING)
        } else if (lastSubtitleState != snapshot.state) {
            scrollSubtitleTo(bottom = snapshot.state == VoiceSessionState.SPEAKING)
        }
        lastSubtitleState = snapshot.state
    }

    /**
     * Adapts the answer card to the current screen so text stays large and readable on the
     * 240dpi head unit while never growing past the available width/height in either orientation.
     */
    private fun applyResponsiveVoiceLayout(ctx: Context) {
        val dm = ctx.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val landscape = dm.widthPixels > dm.heightPixels
        val maxCardWidthPx = if (landscape) {
            (dm.widthPixels * 0.72f).toInt().coerceAtMost((1000f * density).toInt())
        } else {
            (dm.widthPixels * 0.90f).toInt()
        }
        tvSubtitle?.maxWidth = maxCardWidthPx
        tvSubtitle?.ellipsize = null
        tvToolBadge?.maxWidth = maxCardWidthPx
        // Do not cap by line count (long web-search answers were cut off). The card grows with
        // the answer up to a generous share of the screen; beyond that the subtitle scrolls.
        val availableHeightPx = (dm.heightPixels - computeBottomMarginPx(ctx))
            .coerceAtLeast(dm.heightPixels / 2)
        val heightFactor = if (landscape) 0.60f else 0.62f
        subtitleMaxHeightPx = (availableHeightPx * heightFactor).toInt()
            .coerceAtLeast((150f * density).toInt())
    }

    private fun fitSubtitleScrollHeight() {
        val scroll = scrollSubtitle ?: return
        val textView = tvSubtitle ?: return
        val maxHeight = subtitleMaxHeightPx
        if (maxHeight <= 0) return
        val lp = scroll.layoutParams ?: return
        val target = if (textView.height > maxHeight) maxHeight else ViewGroup.LayoutParams.WRAP_CONTENT
        if (lp.height != target) {
            lp.height = target
            scroll.layoutParams = lp
        }
    }

    private fun scrollSubtitleTo(bottom: Boolean) {
        val scroll = scrollSubtitle ?: return
        scroll.post {
            fitSubtitleScrollHeight()
            val textView = tvSubtitle ?: return@post
            val targetY = if (bottom) {
                (textView.height - scroll.height).coerceAtLeast(0)
            } else {
                0
            }
            scroll.scrollTo(0, targetY)
        }
    }

    private fun computeBottomMarginPx(ctx: Context): Int {
        return VoiceOverlayBounds.computeBottomOverlayMarginPx(ctx)
    }

    private fun clearReferences() {
        rootView = null
        windowManager = null
        waveView = null
        tvToolBadge = null
        tvSubtitle = null
        scrollSubtitle = null
        subtitleMaxHeightPx = 0
        lastSubtitleText = ""
        lastSubtitleState = null
    }
}
