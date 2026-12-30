package com.hubery.byd.auto.manager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hubery.byd.auto.R
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.util.FileLogger
import java.util.concurrent.Executors

@SuppressLint("StaticFieldLeak")
object FloatMinimalAcWindowManager {
    private const val TAG = "FloatMinimalAcWindowManager"
    private const val COLOR_LABEL = 0xFF7F9DB7.toInt()
    private const val COLOR_FOCUS = 0xFF3EA6FF.toInt()
    private const val REMOVE_RETRY_DELAY_MS = 200L
    private const val MAX_REMOVE_RETRIES = 5

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FloatMinimalAcIo").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var floatView: FrameLayout? = null
    private var tvTemp: TextView? = null
    private var tvFan: TextView? = null
    private var llTempSection: LinearLayout? = null
    private var llFanSection: LinearLayout? = null
    private var tvTempLabel: TextView? = null
    private var tvFanLabel: TextView? = null
    private var tvHint: TextView? = null
    private var lastTempKeyEventAt = 0L
    private var lastVolumeStepAt = 0L
    private var lastVolumeStepDelta = 0
    private var lastVolumeStepSource = ""

    /** 每次乐观步进自增，用于丢弃早于本次步进的异步状态回读，避免旧值覆盖新值。 */
    @Volatile
    private var stateRevision = 0L
    private var isRemoving = false
    private var detachExpected = false
    private var removeRetryCount = 0

    @Volatile
    private var quickMode = false
    private var quickFocus: QuickAcControlPolicy.Focus? = null

    @Volatile
    var isShowing = false
        private set

    private val autoHideRunnable = Runnable {
        try {
            // 无论 isShowing 标记是否与实际窗口状态一致，到点都强制执行一次完整清理，
            // 避免异常路径导致悬浮窗没有定时器而永久滞留。
            FileLogger.i(
                TAG,
                "Auto-hiding minimal AC panel after ${QuickAcControlPolicy.autoHideDelayMs(quickMode)}ms" +
                    " inactivity quickMode=$quickMode isShowing=$isShowing" +
                    " attached=${floatView?.parent != null}"
            )
            hide()
        } catch (error: Exception) {
            FileLogger.e(TAG, "Auto-hide failed, forcing state reset", error)
            runCatching { hide() }
        }
    }

    private val removeRetryRunnable: Runnable by lazy(LazyThreadSafetyMode.NONE) {
        Runnable {
            val view = floatView
            if (view == null || view.parent == null) {
                removeRetryCount = 0
                return@Runnable
            }
            if (removeRetryCount >= MAX_REMOVE_RETRIES) {
                FileLogger.e(
                    TAG,
                    "Minimal AC panel still attached after $removeRetryCount removal retries",
                    IllegalStateException("removeView failed repeatedly")
                )
                removeRetryCount = 0
                return@Runnable
            }
            removeRetryCount++
            val stillAttached = !detachView(windowManager, view)
            if (stillAttached) {
                handler.postDelayed(removeRetryRunnable, REMOVE_RETRY_DELAY_MS)
            } else {
                FileLogger.i(TAG, "Minimal AC panel removed on retry #$removeRetryCount")
                removeRetryCount = 0
                runCatching { PanoramaKeyManager.onAcPanelHidden() }
                    .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed after retry: ${it.message}") }
            }
        }
    }

    private val attachStateListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            detachExpected = false
        }

        override fun onViewDetachedFromWindow(v: View) {
            if (isRemoving || detachExpected) {
                detachExpected = false
                FileLogger.d(TAG, "Minimal AC panel detached as expected")
                return
            }
            // 被系统移除（悬浮窗权限被收回、WindowManager 重建等）时同步复位状态，
            // 否则会残留 isShowing=true 的“僵尸”状态，按键无法再正确切换。
            FileLogger.w(TAG, "Minimal AC panel detached unexpectedly, resetting state")
            resetHiddenState()
            handler.removeCallbacks(removeRetryRunnable)
            removeRetryCount = 0
            runCatching { PanoramaKeyManager.onAcPanelHidden() }
                .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed after detach: ${it.message}") }
        }
    }

    fun prewarm(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { ensureViewInitialized(appCtx) }
                .onFailure { FileLogger.w(TAG, "Prewarm view init failed: ${it.message}") }
        } else {
            handler.post {
                runCatching { ensureViewInitialized(appCtx) }
                    .onFailure { FileLogger.w(TAG, "Prewarm view init failed: ${it.message}") }
            }
        }
    }

    fun show(context: Context) {
        showInternal(context, quick = false, focus = null)
    }

    /**
     * 快调按键：打开并选中温度 -> 切到风量 -> 退出。
     */
    fun cycleQuickControl(context: Context) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { cycleQuickControl(appCtx) }
            return
        }
        reconcileShowingState()
        when (val step = QuickAcControlPolicy.nextStep(isShowing, quickMode, quickFocus)) {
            is QuickAcControlPolicy.Step.Select -> {
                FileLogger.i(
                    TAG,
                    "Quick control select focus=${step.focus} showing=$isShowing"
                )
                showInternal(appCtx, quick = true, focus = step.focus)
            }
            QuickAcControlPolicy.Step.Hide -> {
                FileLogger.i(TAG, "Quick control exit on third press")
                hide()
            }
        }
    }

    private fun showInternal(context: Context, quick: Boolean, focus: QuickAcControlPolicy.Focus?) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { showInternal(appCtx, quick, focus) }
            return
        }
        runCatching { FloatAcWindowManager.hide() }
            .onFailure { FileLogger.w(TAG, "Failed to hide full AC panel: ${it.message}") }
        appContext = appCtx
        reconcileShowingState()
        quickMode = quick
        quickFocus = if (quick) focus else null
        if (isShowing) {
            updateUi()
            refreshCurrentAcState()
            resetAutoHideTimer()
            return
        }

        var added = false
        try {
            val root = ensureViewInitialized(appCtx)
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: throw IllegalStateException("WindowManager unavailable")
            windowManager = wm
            if (root.parent != null) {
                isRemoving = true
                try {
                    detachView(wm, root)
                } finally {
                    isRemoving = false
                }
            }
            updateUi()
            wm.addView(root, createLayoutParams())
            added = true
            isShowing = true
            lastTempKeyEventAt = 0L
            // 先挂上自动隐藏定时器，后续联动即使抛异常也不会让窗口无超时滞留。
            resetAutoHideTimer()
            runCatching { refreshCurrentAcState() }
                .onFailure { FileLogger.w(TAG, "refreshCurrentAcState failed: ${it.message}") }
            runCatching { PanoramaKeyManager.onAcPanelShown(appCtx) }
                .onFailure { FileLogger.w(TAG, "onAcPanelShown failed: ${it.message}") }
            FileLogger.i(
                TAG,
                "Minimal AC panel added successfully quickMode=$quick quickFocus=$focus"
            )
        } catch (error: Exception) {
            FileLogger.e(TAG, "Failed to add minimal AC panel", error)
            if (added) {
                hide()
            } else {
                resetHiddenState()
                forceCleanupView()
                runCatching { PanoramaKeyManager.onAcPanelHidden() }
                    .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed after show failure: ${it.message}") }
            }
        }
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { hide() }
            return
        }
        handler.removeCallbacks(autoHideRunnable)
        handler.removeCallbacks(removeRetryRunnable)
        removeRetryCount = 0
        val wasShowing = isShowing
        val view = floatView
        resetHiddenState()
        // 先复位状态并回调联动，再移除视图；任何联动异常都不能阻止 removeView。
        runCatching { PanoramaKeyManager.onAcPanelHidden() }
            .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed: ${it.message}") }

        if (view != null && view.parent != null) {
            isRemoving = true
            val removed = try {
                detachView(windowManager, view)
            } finally {
                isRemoving = false
            }
            if (removed) {
                FileLogger.i(TAG, "Minimal AC panel removed (wasShowing=$wasShowing)")
            } else {
                FileLogger.w(TAG, "Minimal AC panel still attached, scheduling removal retry")
                handler.postDelayed(removeRetryRunnable, REMOVE_RETRY_DELAY_MS)
            }
        } else if (wasShowing) {
            // 状态和实际视图不同步（例如系统提前移除了窗口），这里已完成状态复位。
            FileLogger.w(TAG, "Minimal AC panel hide called while view not attached, state reset")
        }
    }

    fun toggle(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val appCtx = context.applicationContext
            handler.post { toggle(appCtx) }
            return
        }
        reconcileShowingState()
        if (isShowing) hide() else show(context)
    }

    fun handleDirectionalKeyEvent(event: KeyEvent): Boolean {
        // 方向盘 289 快调/长按除霜键始终交给 KeyBindingManager 处理，浮窗显示期间也不拦截。
        if (event.keyCode == KeyBindingManager.DEFAULT_QUICK_AC_KEYCODE) return false
        if (!canHandleKeys()) return false
        val volumeDelta = AcPanelKeyPolicy.volumeTemperatureDelta(event.keyCode)
        if (volumeDelta != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                handleVolumeDelta(volumeDelta, "keyEvent")
            }
            resetAutoHideTimer()
            return true
        }

        val action = AcPanelKeyPolicy.actionFor(event.keyCode) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                if (AcPanelKeyPolicy.isTemperatureAction(action)) {
                    lastTempKeyEventAt = SystemClock.elapsedRealtime()
                }
                FileLogger.d(
                    TAG,
                    "Directional key event keyCode=${event.keyCode} action=$action"
                )
                when (action) {
                    AcPanelKeyPolicy.Action.TEMP_UP -> stepTemperature(delta = +1)
                    AcPanelKeyPolicy.Action.TEMP_DOWN -> stepTemperature(delta = -1)
                    AcPanelKeyPolicy.Action.FAN_DOWN -> stepFan(delta = -1)
                    AcPanelKeyPolicy.Action.FAN_UP -> stepFan(delta = +1)
                }
            }
            resetAutoHideTimer()
        }
        return true
    }

    fun handleVolumeKeyChange(volumeIncreased: Boolean): Boolean {
        if (!canHandleKeys()) return false
        val now = SystemClock.elapsedRealtime()
        val delta = if (volumeIncreased) +1 else -1
        if (!AcPanelKeyPolicy.shouldHandleVolumeChange(now, lastTempKeyEventAt)) {
            FileLogger.i(
                TAG,
                "Ignored volume broadcast within keyEvent guard delta=$delta" +
                    " gap=${now - lastTempKeyEventAt}ms focus=$quickFocus"
            )
            resetAutoHideTimer()
            return true
        }
        handleVolumeDelta(delta, "volumeBroadcast")
        resetAutoHideTimer()
        return true
    }

    /**
     * 统一处理音量键步进：一次物理按键可能同时产生 KeyEvent 与系统音量广播，
     * 两个来源方向相同且间隔很短时只执行一次，避免风量/温度一次跳两档。
     */
    private fun handleVolumeDelta(delta: Int, source: String) {
        val now = SystemClock.elapsedRealtime()
        // 只有 KeyEvent 来源需要刷新“按键事件时间”，用于抑制紧随其后的系统音量广播；
        // 广播来源不刷新该时间，否则连续两次音量按键的第二次广播会被误判为重复。
        if (source == "keyEvent") {
            lastTempKeyEventAt = now
        }
        if (AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = now,
                lastStepAt = lastVolumeStepAt,
                lastStepDelta = lastVolumeStepDelta,
                lastStepSource = lastVolumeStepSource,
                delta = delta,
                source = source
            )
        ) {
            FileLogger.i(
                TAG,
                "Ignored duplicate volume step source=$source delta=$delta" +
                    " lastSource=$lastVolumeStepSource gap=${now - lastVolumeStepAt}ms" +
                    " focus=$quickFocus"
            )
            return
        }
        lastVolumeStepAt = now
        lastVolumeStepDelta = delta
        lastVolumeStepSource = source
        val state = VehicleStateManager.getInstance()
        FileLogger.i(
            TAG,
            "Volume step source=$source delta=$delta quickMode=$quickMode focus=$quickFocus" +
                " temp=${state.acDriverTemp} wind=${state.acWindLevel}"
        )
        stepSelectedByVolume(delta = delta)
    }

    private fun stepSelectedByVolume(delta: Int) {
        if (QuickAcControlPolicy.volumeAdjustsFan(quickMode, quickFocus)) {
            stepFan(delta)
        } else {
            stepTemperature(delta)
        }
    }

    private fun canHandleKeys(): Boolean {
        return isShowing && floatView?.parent != null && !KeyBindingManager.isListeningMode
    }

    private fun stepTemperature(delta: Int) {
        val state = VehicleStateManager.getInstance()
        val current = state.acDriverTemp
        val nextTemp = AcPanelLogic.stepTemp(current, delta, fallback = 24)
        state.acDriverTemp = nextTemp
        state.acPassengerTemp = nextTemp
        stateRevision++
        updateUi()
        FileLogger.i(TAG, "Quick temp step delta=$delta current=$current next=$nextTemp")
        dispatch { ac ->
            val ret = ac.setSyncTemperature(nextTemp)
            FileLogger.i(TAG, "AC syncTemperature=$nextTemp ret=$ret")
        }
    }

    private fun stepFan(delta: Int) {
        val state = VehicleStateManager.getInstance()
        val raw = state.acWindLevel
        val next = AcPanelLogic.clampWindLevel(raw.coerceAtLeast(0) + delta)
        state.acWindLevel = next
        stateRevision++
        updateUi()
        FileLogger.i(TAG, "Quick fan step delta=$delta raw=$raw next=$next")
        dispatch { ac ->
            val ret = ac.setAcWindLevel(next)
            FileLogger.i(TAG, "AC windLevel=$next ret=$ret")
        }
    }

    private fun dispatch(action: (BYDAutoAcDevice) -> Unit) {
        val ctx = appContext ?: return
        ioExecutor.execute {
            try {
                val ac = BYDCoreService.acDevice ?: BYDAutoAcDevice(ctx)
                action(ac)
            } catch (error: Exception) {
                FileLogger.e(TAG, "Failed to execute minimal AC command", error)
            }
        }
    }

    /**
     * 浮窗显示时主动从车机读取一次当前温度和风量，避免只显示缓存值或 “--”。
     */
    private fun refreshCurrentAcState() {
        val ctx = appContext ?: return
        val revisionAtStart = stateRevision
        ioExecutor.execute {
            try {
                val ac = BYDCoreService.acDevice ?: BYDAutoAcDevice(ctx)
                if (!ac.isAvailable) return@execute
                val temp = ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)
                val fan = ac.getAcWindLevel()
                FileLogger.i(
                    TAG,
                    "Refresh AC read temp=$temp fan=$fan revision=$revisionAtStart/$stateRevision"
                )
                handler.post {
                    // 异步回读期间用户可能已经用音量键步进过，此时旧回读值不能覆盖新值；
                    // 状态写入与 revision 校验都在主线程完成，避免与步进竞争。
                    if (!isShowing || stateRevision != revisionAtStart) {
                        FileLogger.i(
                            TAG,
                            "Skip stale AC refresh result revision=$revisionAtStart/$stateRevision" +
                                " showing=$isShowing"
                        )
                        return@post
                    }
                    val state = VehicleStateManager.getInstance()
                    if (temp > 0) state.acDriverTemp = temp
                    if (fan >= 0) state.acWindLevel = fan
                    updateUi()
                }
            } catch (error: Exception) {
                FileLogger.e(TAG, "Failed to refresh minimal AC current state", error)
            }
        }
    }

    private fun updateUi() {
        val state = VehicleStateManager.getInstance()
        tvTemp?.text = AcPanelLogic.formatTempMain(state.acDriverTemp)
        tvFan?.text = if (state.acWindLevel > 0) state.acWindLevel.toString() else "--"
        applyQuickFocusUi()
    }

    private fun applyQuickFocusUi() {
        val focus = if (quickMode) quickFocus else null
        val tempSelected = focus == QuickAcControlPolicy.Focus.TEMP
        val fanSelected = focus == QuickAcControlPolicy.Focus.FAN

        llTempSection?.setBackgroundResource(
            if (tempSelected) R.drawable.bg_minimal_ac_section_selected else 0
        )
        llFanSection?.setBackgroundResource(
            if (fanSelected) R.drawable.bg_minimal_ac_section_selected else 0
        )
        tvTempLabel?.setTextColor(if (tempSelected) COLOR_FOCUS else COLOR_LABEL)
        tvFanLabel?.setTextColor(if (fanSelected) COLOR_FOCUS else COLOR_LABEL)
        tvTemp?.alpha = if (focus == null || tempSelected) 1f else 0.55f
        tvFan?.alpha = if (focus == null || fanSelected) 1f else 0.55f

        tvHint?.visibility = if (focus == null) View.GONE else View.VISIBLE
        tvHint?.text = when (focus) {
            QuickAcControlPolicy.Focus.TEMP -> "音量键调节温度 · 再按切换到风量"
            QuickAcControlPolicy.Focus.FAN -> "音量键调节风量 · 再按退出"
            null -> ""
        }
    }

    private fun resetAutoHideTimer() {
        handler.removeCallbacks(autoHideRunnable)
        if (isShowing) {
            handler.postDelayed(
                autoHideRunnable,
                QuickAcControlPolicy.autoHideDelayMs(quickMode)
            )
        }
    }

    private fun resetHiddenState() {
        handler.removeCallbacks(autoHideRunnable)
        isShowing = false
        lastTempKeyEventAt = 0L
        lastVolumeStepAt = 0L
        lastVolumeStepDelta = 0
        lastVolumeStepSource = ""
        quickMode = false
        quickFocus = null
    }

    private fun reconcileShowingState() {
        val view = floatView
        val attached = view != null && view.parent != null
        if (isShowing && !attached) {
            FileLogger.w(TAG, "State desync: isShowing=true but view detached; resetting")
            resetHiddenState()
            runCatching { PanoramaKeyManager.onAcPanelHidden() }
                .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed during reconcile: ${it.message}") }
        } else if (!isShowing && attached && view != null) {
            FileLogger.w(TAG, "State desync: isShowing=false but view attached; removing")
            val removed = detachView(windowManager, view)
            if (!removed) {
                removeRetryCount = 0
                handler.postDelayed(removeRetryRunnable, REMOVE_RETRY_DELAY_MS)
            }
            runCatching { PanoramaKeyManager.onAcPanelHidden() }
                .onFailure { FileLogger.w(TAG, "onAcPanelHidden failed during reconcile: ${it.message}") }
        }
    }

    private fun forceCleanupView() {
        val view = floatView ?: return
        if (view.parent == null) return
        isRemoving = true
        try {
            if (!detachView(windowManager, view)) {
                handler.removeCallbacks(removeRetryRunnable)
                removeRetryCount = 0
                handler.postDelayed(removeRetryRunnable, REMOVE_RETRY_DELAY_MS)
            }
        } finally {
            isRemoving = false
        }
    }

    /**
     * 尝试移除已挂载的悬浮窗，失败时在 removeViewImmediate / removeView 之间回退，
     * 返回 true 表示已经成功脱离 WindowManager。
     */
    private fun detachView(manager: WindowManager?, view: View): Boolean {
        if (view.parent == null) return true
        val wm = manager ?: windowManager
            ?: appContext?.let { ctx ->
                runCatching { ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }
                    .getOrNull()
            }
            ?: runCatching {
                view.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }.getOrNull()
        if (wm == null) {
            FileLogger.w(TAG, "Cannot detach view: WindowManager unavailable")
            return false
        }
        detachExpected = true
        val immediateResult = runCatching { wm.removeViewImmediate(view) }
        if (immediateResult.isSuccess && view.parent == null) return true
        immediateResult.exceptionOrNull()?.let {
            FileLogger.w(TAG, "removeViewImmediate failed: ${it.message}")
        }
        val normalResult = runCatching { wm.removeView(view) }
        normalResult.exceptionOrNull()?.let {
            FileLogger.e(TAG, "removeView failed: ${it.message}", it)
        }
        if (view.parent == null) return true
        detachExpected = false
        return false
    }

    @SuppressLint("InflateParams")
    private fun ensureViewInitialized(appCtx: Context): FrameLayout {
        floatView?.let { return it }
        val themedContext = ContextThemeWrapper(appCtx, R.style.Theme_Hubery_Car)
        val inflated = LayoutInflater.from(themedContext)
            .inflate(R.layout.layout_float_minimal_ac_window, null) as FrameLayout
        try {
            tvTemp = inflated.findViewById(R.id.tv_minimal_ac_temp)
            tvFan = inflated.findViewById(R.id.tv_minimal_ac_fan)
            llTempSection = inflated.findViewById(R.id.ll_minimal_ac_temp_section)
            llFanSection = inflated.findViewById(R.id.ll_minimal_ac_fan_section)
            tvTempLabel = inflated.findViewById(R.id.tv_minimal_ac_temp_label)
            tvFanLabel = inflated.findViewById(R.id.tv_minimal_ac_fan_label)
            tvHint = inflated.findViewById(R.id.tv_minimal_ac_hint)
            inflated.addOnAttachStateChangeListener(attachStateListener)
            floatView = inflated
        } catch (error: Exception) {
            FileLogger.e(TAG, "Failed to initialize minimal AC view", error)
            tvTemp = null
            tvFan = null
            llTempSection = null
            llFanSection = null
            tvTempLabel = null
            tvFanLabel = null
            tvHint = null
            floatView = null
            throw error
        }
        return inflated
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.CENTER
            windowAnimations = 0
        }
    }
}
