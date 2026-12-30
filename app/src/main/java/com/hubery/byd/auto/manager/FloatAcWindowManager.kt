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
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.hubery.byd.auto.R
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.sdk.BYDAutoSettingDevice
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.ui.view.AcAirflowView
import com.hubery.byd.auto.ui.view.TouchTrackingFrameLayout
import com.hubery.byd.auto.ui.view.WindLevelBarView
import com.hubery.byd.auto.util.FileLogger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@SuppressLint("StaticFieldLeak")
object FloatAcWindowManager {

    private const val TAG = "FloatAcWindowManager"
    private const val AUTO_HIDE_MS = AcPanelLogic.AUTO_HIDE_DELAY_MS
    private const val COMMAND_COOLDOWN_MS = 1_800L
    private const val SYNC_INTERVAL_MS = 1_000L

    private const val COLOR_TEXT_ACTIVE = 0xFFFFFFFF.toInt()
    private const val COLOR_TEXT_NORMAL = 0xFFE2ECF6.toInt()
    private const val COLOR_TEXT_MUTED = 0xFF90A4B8.toInt()
    private const val COLOR_TEXT_ACCENT = 0xFF3EA6FF.toInt()
    private const val COLOR_CHAIR_ACTIVE = 0xFF3EA6FF.toInt()
    private const val COLOR_CHAIR_INACTIVE = 0xFF344B63.toInt()

    private enum class MainTab {
        CLIMATE,
        SETTINGS
    }

    private data class HeaderSnapshot(
        val acAvailable: Boolean,
        val acStartState: Int,
        val acOutTemp: Int
    )

    private data class ClimateSnapshot(
        val acStartState: Int,
        val acControlMode: Int,
        val acCompressorMode: Int,
        val acMaxCooling: Int,
        val acTempControlMode: Int,
        val acDefrostFront: Int,
        val acDefrostRear: Int,
        val acCycleMode: Int,
        val acVentilationState: Int,
        val acWindMode: Int,
        val acWindLevel: Int,
        val acDriverTemp: Int,
        val acPassengerTemp: Int
    )

    private data class SettingsSnapshot(
        val autoAirMode: Int?,
        val autoWindLevel: Int?,
        val btWindState: Int?,
        val pauseCycleState: Int?,
        val tunnelCycleState: Int?,
        val remoteCtrlTime: Int?
    )

    private sealed interface TabSnapshot {
        data class Climate(val data: ClimateSnapshot) : TabSnapshot
        data class Settings(val data: SettingsSnapshot) : TabSnapshot
    }

    private data class SyncSnapshot(
        val reconnectedOnly: Boolean,
        val header: HeaderSnapshot?,
        val tab: TabSnapshot?
    )

    @Volatile
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var floatView: TouchTrackingFrameLayout? = null
    private var cardContainer: View? = null

    @Volatile
    var isShowing = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FloatAcIo").apply { isDaemon = true }
    }

    @Volatile
    private var acDevice: BYDAutoAcDevice? = null
    @Volatile
    private var settingDevice: BYDAutoSettingDevice? = null

    private val showSessionId = AtomicLong(0L)
    private val commandSequence = AtomicLong(0L)
    private val syncInFlight = AtomicBoolean(false)
    private val pendingResync = AtomicBoolean(false)

    @Volatile
    private var lastInteractionTime = 0L
    @Volatile
    private var lastCommandTime = 0L
    @Volatile
    private var lastTempKeyEventAt = 0L
    private var lastVolumeStepAt = 0L
    private var lastVolumeStepDelta = 0
    private var lastVolumeStepSource = ""

    // 当前页签状态
    private var activeTab = MainTab.CLIMATE

    // 局部乐观状态缓存
    private var autoAirMode = -1
    private var autoWindLevel = -1
    private var btWindState = -1
    private var pauseCycleState = -1
    private var tunnelCycleState = -1
    private var remoteCtrlTime = -1

    // ==================== 视图引用 ====================

    // Header & Sidebar
    private var tvHeaderOutTemp: TextView? = null
    private var tvHeaderAcStatus: TextView? = null
    private var tabContainers: Map<MainTab, LinearLayout> = emptyMap()
    private var tabIcons: Map<MainTab, ImageView> = emptyMap()
    private var tabTexts: Map<MainTab, TextView> = emptyMap()
    private var pageViews: Map<MainTab, View> = emptyMap()

    // Climate Page
    private var btnClimateFrontPower: View? = null
    private var tvClimateFrontPower: TextView? = null
    private var btnClimateFrontAuto: TextView? = null
    private var btnClimateFrontAc: TextView? = null
    private var btnClimateFrontMax: View? = null
    private var tvClimateFrontMax: TextView? = null
    private var btnClimateFrontDefrost: View? = null
    private var tvClimateFrontDefrost: TextView? = null
    private var btnClimateRearDefrost: View? = null
    private var tvClimateRearDefrost: TextView? = null
    private var btnClimateCycle: View? = null
    private var ivClimateCycle: ImageView? = null
    private var btnClimateVentilation: TextView? = null

    private var tvTempLeftPrev: TextView? = null
    private var tvTempLeftCurrent: TextView? = null
    private var tvTempLeftNext: TextView? = null
    private var tvTempLeftLabel: TextView? = null

    private var acAirflowView: AcAirflowView? = null
    private var btnWindDirDefrost: View? = null
    private var btnWindDirFace: View? = null
    private var btnWindDirFoot: View? = null
    private var windLevelBar: WindLevelBarView? = null
    private var tvWindLevelValue: TextView? = null

    // Settings Page
    private var btnAutoAirEco: TextView? = null
    private var btnAutoAirComfort: TextView? = null
    private var btnAutoWindSmall: TextView? = null
    private var btnAutoWindMedium: TextView? = null
    private var btnAutoWindLarge: TextView? = null
    private var btnBtWindOff: TextView? = null
    private var btnBtWindOn: TextView? = null
    private var btnPauseCycleOff: TextView? = null
    private var btnPauseCycleOn: TextView? = null
    private var btnTunnelCycleOff: TextView? = null
    private var btnTunnelCycleOn: TextView? = null
    private var remoteTimeBtns: Map<Int, TextView> = emptyMap()

    private val autoHideRunnable = Runnable {
        if (isShowing) {
            FileLogger.i(TAG, "Auto-hiding float AC panel after ${AUTO_HIDE_MS}ms inactivity")
            hide()
        }
    }

    private val syncRunnable = object : Runnable {
        override fun run() {
            if (!isShowing) return
            requestAsyncSync(ignoreCooldown = false, forceResyncIfBusy = false)
            handler.postDelayed(this, SYNC_INTERVAL_MS)
        }
    }

    /**
     * 闲时预热视图树与 BYD SDK 包装器，消除首次点击弹窗时的布局膨胀与反射初始化卡顿。
     */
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
        ioExecutor.execute {
            runCatching { ensureDevicesReady(appCtx) }
                .onFailure { FileLogger.w(TAG, "Prewarm device init failed: ${it.message}") }
        }
        FloatMinimalAcWindowManager.prewarm(appCtx)
    }

    fun show(context: Context) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { show(appCtx) }
            return
        }
        FloatMinimalAcWindowManager.hide()
        if (isShowing) return

        try {
            appContext = appCtx
            val root = ensureViewInitialized(appCtx)
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm

            if (root.parent != null) {
                runCatching { wm.removeViewImmediate(root) }
                    .onFailure { runCatching { wm.removeView(root) } }
            }

            applyTabSelection(activeTab)
            renderHeaderUi(VehicleStateManager.getInstance())
            renderActiveTabUi()

            wm.addView(root, createLayoutParams())
            isShowing = true
            PanoramaKeyManager.onAcPanelShown(appCtx)

            showSessionId.incrementAndGet()
            lastCommandTime = 0L
            lastTempKeyEventAt = 0L
            lastVolumeStepAt = 0L
            lastVolumeStepDelta = 0
            lastVolumeStepSource = ""
            resetAutoHideTimer()

            root.post { updateCardLayout() }

            requestAsyncSync(ignoreCooldown = true, forceResyncIfBusy = true)
            handler.removeCallbacks(syncRunnable)
            handler.postDelayed(syncRunnable, SYNC_INTERVAL_MS)

            FileLogger.i(TAG, "Float AC panel added successfully")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to add float AC panel", e)
            isShowing = false
        }
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { hide() }
            return
        }
        if (!isShowing) return
        handler.removeCallbacks(autoHideRunnable)
        handler.removeCallbacks(syncRunnable)
        showSessionId.incrementAndGet()
        isShowing = false
        lastTempKeyEventAt = 0L
        lastVolumeStepAt = 0L
        lastVolumeStepDelta = 0
        lastVolumeStepSource = ""
        PanoramaKeyManager.onAcPanelHidden()
        try {
            floatView?.let { view ->
                if (view.parent != null) {
                    try {
                        windowManager?.removeViewImmediate(view)
                    } catch (_: Exception) {
                        windowManager?.removeView(view)
                    }
                }
            }
            FileLogger.i(TAG, "Float AC panel removed")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to remove float AC panel", e)
        }
    }

    fun toggle(context: Context) {
        if (isShowing) hide() else show(context)
    }

    /** 打开完整空调面板并定位到“空调操作界面”（气候控制页）。 */
    fun showClimate(context: Context) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { showClimate(appCtx) }
            return
        }
        showOrSwitchTab(appCtx, MainTab.CLIMATE)
    }

    /** 打开完整空调面板并定位到“空调设置”页。 */
    fun showSettings(context: Context) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { showSettings(appCtx) }
            return
        }
        showOrSwitchTab(appCtx, MainTab.SETTINGS)
    }

    private fun showOrSwitchTab(appCtx: Context, tab: MainTab) {
        if (!isShowing) {
            activeTab = tab
            show(appCtx)
            return
        }
        val changed = activeTab != tab
        applyTabSelection(tab)
        renderActiveTabUi()
        resetAutoHideTimer()
        requestAsyncSync(ignoreCooldown = true, forceResyncIfBusy = true)
        FileLogger.i(TAG, "Float AC panel tab switched tab=$tab changed=$changed")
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
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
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
                AcPanelKeyPolicy.Action.FAN_DOWN -> stepWindLevelBy(delta = -1)
                AcPanelKeyPolicy.Action.FAN_UP -> stepWindLevelBy(delta = +1)
            }
        }
        resetAutoHideTimer()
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
                    " gap=${now - lastTempKeyEventAt}ms"
            )
            resetAutoHideTimer()
            return true
        }
        handleVolumeDelta(delta, "volumeBroadcast")
        resetAutoHideTimer()
        return true
    }

    private fun handleVolumeDelta(delta: Int, source: String) {
        val now = SystemClock.elapsedRealtime()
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
                    " lastSource=$lastVolumeStepSource gap=${now - lastVolumeStepAt}ms"
            )
            return
        }
        lastVolumeStepAt = now
        lastVolumeStepDelta = delta
        lastVolumeStepSource = source
        FileLogger.i(TAG, "Volume temperature step source=$source delta=$delta")
        stepTemperature(delta = delta)
    }

    private fun canHandleKeys(): Boolean {
        return isShowing && !KeyBindingManager.isListeningMode
    }

    private fun stepWindLevelBy(delta: Int) {
        val state = VehicleStateManager.getInstance()
        applyWindLevel(AcPanelLogic.clampWindLevel(state.acWindLevel + delta))
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.CENTER
            windowAnimations = 0
        }
    }

    @SuppressLint("InflateParams")
    private fun ensureViewInitialized(appCtx: Context): TouchTrackingFrameLayout {
        floatView?.let { return it }

        val themedContext = ContextThemeWrapper(appCtx, R.style.Theme_Hubery_Car)
        val inflated = LayoutInflater.from(themedContext)
            .inflate(R.layout.layout_float_ac_window, null) as TouchTrackingFrameLayout
        floatView = inflated
        cardContainer = inflated.findViewById(R.id.cl_root_layout)
        inflated.onUserInteraction = { resetAutoHideTimer() }
        inflated.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isShowing) {
                updateCardLayout()
            }
        }

        bindViews(inflated)
        setupListeners()
        return inflated
    }

    private fun ensureDevicesReady(appCtx: Context) {
        if (acDevice == null) {
            acDevice = BYDCoreService.acDevice ?: BYDAutoAcDevice(appCtx)
        }
        if (settingDevice == null) {
            settingDevice = BYDCoreService.settingDevice ?: BYDAutoSettingDevice(appCtx)
        }
    }

    private fun updateCardLayout() {
        val root = floatView ?: return
        val card = cardContainer ?: return
        if (!root.isAttachedToWindow || root.width <= 0 || root.height <= 0) return

        val params = card.layoutParams as? FrameLayout.LayoutParams ?: return
        val density = root.resources.displayMetrics.density
        val topGapPx = (14 * density).toInt()
        val bottomGapPx = (AcPanelLogic.DEFAULT_NAV_BAR_GAP_DP * density).toInt()
        val layout = AcPanelLogic.computeCardLayoutPx(
            rootWidth = root.width,
            rootHeight = root.height,
            // 已移除自定义导航栏，卡片以当前窗口底边为边界留出安全距离
            navBarTopInRoot = null,
            topGapPx = topGapPx,
            bottomGapPx = bottomGapPx
        )
        val gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        if (params.width != layout.width ||
            params.height != layout.height ||
            params.topMargin != layout.topMargin ||
            params.gravity != gravity
        ) {
            params.width = layout.width
            params.height = layout.height
            params.topMargin = layout.topMargin
            params.gravity = gravity
            card.layoutParams = params
        }
    }

    private fun resetAutoHideTimer() {
        lastInteractionTime = SystemClock.elapsedRealtime()
        handler.removeCallbacks(autoHideRunnable)
        if (isShowing) {
            handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
        }
    }

    private fun markUserAction() {
        commandSequence.incrementAndGet()
        lastCommandTime = SystemClock.elapsedRealtime()
        resetAutoHideTimer()
    }

    private fun dispatchDeviceCommand(action: () -> Unit) {
        val ctx = appContext ?: return
        ioExecutor.execute {
            try {
                ensureDevicesReady(ctx)
                action()
            } catch (e: Exception) {
                FileLogger.e(TAG, "Error executing AC panel command", e)
            }
        }
    }

    // ==================== 视图绑定 ====================

    private fun bindViews(root: View) {
        tvHeaderOutTemp = root.findViewById(R.id.tv_header_out_temp)
        tvHeaderAcStatus = root.findViewById(R.id.tv_header_ac_status)

        tabContainers = mapOf(
            MainTab.CLIMATE to root.findViewById(R.id.tab_climate),
            MainTab.SETTINGS to root.findViewById(R.id.tab_settings)
        )
        tabIcons = mapOf(
            MainTab.CLIMATE to root.findViewById(R.id.iv_tab_climate),
            MainTab.SETTINGS to root.findViewById(R.id.iv_tab_settings)
        )
        tabTexts = mapOf(
            MainTab.CLIMATE to root.findViewById(R.id.tv_tab_climate),
            MainTab.SETTINGS to root.findViewById(R.id.tv_tab_settings)
        )
        pageViews = mapOf(
            MainTab.CLIMATE to root.findViewById(R.id.page_climate),
            MainTab.SETTINGS to root.findViewById(R.id.page_settings)
        )

        // Climate
        btnClimateFrontPower = root.findViewById(R.id.btn_climate_front_power)
        tvClimateFrontPower = root.findViewById(R.id.tv_climate_front_power)
        btnClimateFrontAuto = root.findViewById(R.id.btn_climate_front_auto)
        btnClimateFrontAc = root.findViewById(R.id.btn_climate_front_ac)
        btnClimateFrontMax = root.findViewById(R.id.btn_climate_front_max)
        tvClimateFrontMax = root.findViewById(R.id.tv_climate_front_max)
        btnClimateFrontDefrost = root.findViewById(R.id.btn_climate_front_defrost)
        tvClimateFrontDefrost = root.findViewById(R.id.tv_climate_front_defrost)
        btnClimateRearDefrost = root.findViewById(R.id.btn_climate_rear_defrost)
        tvClimateRearDefrost = root.findViewById(R.id.tv_climate_rear_defrost)
        btnClimateCycle = root.findViewById(R.id.btn_climate_cycle)
        ivClimateCycle = root.findViewById(R.id.iv_climate_cycle)
        btnClimateVentilation = root.findViewById(R.id.btn_climate_ventilation)

        tvTempLeftPrev = root.findViewById(R.id.tv_temp_left_prev)
        tvTempLeftCurrent = root.findViewById(R.id.tv_temp_left_current)
        tvTempLeftNext = root.findViewById(R.id.tv_temp_left_next)
        tvTempLeftLabel = root.findViewById(R.id.tv_temp_left_label)

        acAirflowView = root.findViewById(R.id.ac_airflow_view)
        btnWindDirDefrost = root.findViewById(R.id.btn_wind_dir_defrost)
        btnWindDirFace = root.findViewById(R.id.btn_wind_dir_face)
        btnWindDirFoot = root.findViewById(R.id.btn_wind_dir_foot)
        windLevelBar = root.findViewById(R.id.wind_level_bar)
        tvWindLevelValue = root.findViewById(R.id.tv_wind_level_value)

        // Settings
        btnAutoAirEco = root.findViewById(R.id.btn_set_auto_air_eco)
        btnAutoAirComfort = root.findViewById(R.id.btn_set_auto_air_comfort)
        btnAutoWindSmall = root.findViewById(R.id.btn_set_auto_wind_small)
        btnAutoWindMedium = root.findViewById(R.id.btn_set_auto_wind_medium)
        btnAutoWindLarge = root.findViewById(R.id.btn_set_auto_wind_large)
        btnBtWindOff = root.findViewById(R.id.btn_set_bt_wind_off)
        btnBtWindOn = root.findViewById(R.id.btn_set_bt_wind_on)
        btnPauseCycleOff = root.findViewById(R.id.btn_set_pause_cycle_off)
        btnPauseCycleOn = root.findViewById(R.id.btn_set_pause_cycle_on)
        btnTunnelCycleOff = root.findViewById(R.id.btn_set_tunnel_cycle_off)
        btnTunnelCycleOn = root.findViewById(R.id.btn_set_tunnel_cycle_on)
        remoteTimeBtns = mapOf(
            1 to root.findViewById(R.id.btn_set_remote_time_10),
            2 to root.findViewById(R.id.btn_set_remote_time_15),
            3 to root.findViewById(R.id.btn_set_remote_time_20),
            4 to root.findViewById(R.id.btn_set_remote_time_25),
            5 to root.findViewById(R.id.btn_set_remote_time_30)
        )
    }

    // ==================== 交互监听 ====================

    private fun setupListeners() {
        val root = floatView ?: return

        root.findViewById<View>(R.id.v_scrim)?.setOnClickListener { hide() }
        root.findViewById<View>(R.id.cl_root_layout)?.setOnClickListener { /* 拦截内部点击 */ }
        root.findViewById<View>(R.id.btn_ac_close)?.setOnClickListener { hide() }

        tabContainers.forEach { (tab, view) ->
            view.setOnClickListener {
                resetAutoHideTimer()
                if (activeTab != tab) {
                    applyTabSelection(tab)
                    renderActiveTabUi()
                    requestAsyncSync(ignoreCooldown = true, forceResyncIfBusy = true)
                }
            }
        }

        setupClimateListeners()
        setupSettingsListeners()
    }

    private fun setupClimateListeners() {
        val root = floatView ?: return

        // 前排开关
        btnClimateFrontPower?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val turnOff = state.acStartState == BYDAutoAcDevice.AC_POWER_ON
            val next = if (turnOff) BYDAutoAcDevice.AC_POWER_OFF else BYDAutoAcDevice.AC_POWER_ON
            state.acStartState = next
            renderClimateUi()
            dispatchDeviceCommand {
                if (turnOff) acDevice?.stop() else acDevice?.start()
            }
        }

        // 前排自动（注意 BYDAutoAcDevice.AC_CTRLMODE_AUTO = 0）
        btnClimateFrontAuto?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acControlMode == BYDAutoAcDevice.AC_CTRLMODE_AUTO) {
                BYDAutoAcDevice.AC_CTRLMODE_MANUAL
            } else {
                BYDAutoAcDevice.AC_CTRLMODE_AUTO
            }
            state.acControlMode = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcControlMode(next) }
        }

        // 前排 A/C 压缩机
        btnClimateFrontAc?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acCompressorMode == BYDAutoAcDevice.AC_COMPRESSOR_ON) {
                BYDAutoAcDevice.AC_COMPRESSOR_OFF
            } else {
                BYDAutoAcDevice.AC_COMPRESSOR_ON
            }
            state.acCompressorMode = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcCompressorMode(next) }
        }

        // 最大制冷
        btnClimateFrontMax?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acMaxCooling == BYDAutoAcDevice.AC_MAX_COOLING_ON) {
                BYDAutoAcDevice.AC_MAX_COOLING_OFF
            } else {
                BYDAutoAcDevice.AC_MAX_COOLING_ON
            }
            state.acMaxCooling = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcMaxCoolingState(next) }
        }

        // 前除霜
        btnClimateFrontDefrost?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acDefrostFront == 1) 0 else 1
            state.acDefrostFront = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, next) }
        }

        // 后除霜
        btnClimateRearDefrost?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acDefrostRear == 1) 0 else 1
            state.acDefrostRear = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR, next) }
        }

        // 内外循环
        btnClimateCycle?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acCycleMode == BYDAutoAcDevice.AC_CYCLEMODE_INLOOP) {
                BYDAutoAcDevice.AC_CYCLEMODE_OUTLOOP
            } else {
                BYDAutoAcDevice.AC_CYCLEMODE_INLOOP
            }
            state.acCycleMode = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcCycleMode(next) }
        }

        // 通风模式
        btnClimateVentilation?.setOnClickListener {
            markUserAction()
            val state = VehicleStateManager.getInstance()
            val next = if (state.acVentilationState == BYDAutoAcDevice.AC_VENTILATION_ON) {
                BYDAutoAcDevice.AC_VENTILATION_OFF
            } else {
                BYDAutoAcDevice.AC_VENTILATION_ON
            }
            state.acVentilationState = next
            renderClimateUi()
            dispatchDeviceCommand { acDevice?.setAcVentilationState(next) }
        }

        // 温度控制：点击箭头 / 点击相邻数字 / 上下滑动（主副驾同步调节）
        root.findViewById<View>(R.id.btn_temp_left_up)?.setOnClickListener { stepTemperature(delta = +1) }
        root.findViewById<View>(R.id.tv_temp_left_prev)?.setOnClickListener { stepTemperature(delta = +1) }
        root.findViewById<View>(R.id.btn_temp_left_down)?.setOnClickListener { stepTemperature(delta = -1) }
        root.findViewById<View>(R.id.tv_temp_left_next)?.setOnClickListener { stepTemperature(delta = -1) }

        attachVerticalTempSwipe(root.findViewById(R.id.ll_temp_left_column))

        // 风向控制
        btnWindDirDefrost?.setOnClickListener { toggleWindDirection(WindDirectionPart.DEFROST) }
        btnWindDirFace?.setOnClickListener { toggleWindDirection(WindDirectionPart.FACE) }
        btnWindDirFoot?.setOnClickListener { toggleWindDirection(WindDirectionPart.FOOT) }

        // 风量条与加减按钮
        windLevelBar?.onLevelSelected = { level ->
            applyWindLevel(level)
        }
        root.findViewById<View>(R.id.btn_wind_level_down)?.setOnClickListener {
            val state = VehicleStateManager.getInstance()
            val cur = state.acWindLevel
            val next = AcPanelLogic.clampWindLevel(if (cur > 0) cur - 1 else 1)
            applyWindLevel(next)
        }
        root.findViewById<View>(R.id.btn_wind_level_up)?.setOnClickListener {
            val state = VehicleStateManager.getInstance()
            val cur = state.acWindLevel
            val next = AcPanelLogic.clampWindLevel(if (cur > 0) cur + 1 else 1)
            applyWindLevel(next)
        }
    }

    private fun attachVerticalTempSwipe(column: View?) {
        column ?: return
        val touchSlop = ViewConfiguration.get(column.context).scaledTouchSlop
        var startY = 0f
        var consumedSwipe = false
        val stepPx = 30f * column.resources.displayMetrics.density

        column.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.y
                    consumedSwipe = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = startY - event.y
                    if (abs(dy) >= stepPx.coerceAtLeast(touchSlop.toFloat())) {
                        val delta = if (dy > 0f) +1 else -1
                        stepTemperature(delta = delta)
                        startY = event.y
                        consumedSwipe = true
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasSwipe = consumedSwipe
                    consumedSwipe = false
                    wasSwipe
                }
                else -> false
            }
        }
    }

    private fun stepTemperature(delta: Int) {
        markUserAction()
        val state = VehicleStateManager.getInstance()
        val nextTemp = AcPanelLogic.stepTemp(state.acDriverTemp, delta)
        state.acDriverTemp = nextTemp
        state.acPassengerTemp = nextTemp
        renderClimateUi()
        dispatchDeviceCommand {
            acDevice?.setSyncTemperature(nextTemp)
        }
    }

    private fun toggleWindDirection(part: WindDirectionPart) {
        markUserAction()
        val state = VehicleStateManager.getInstance()
        val next = AcPanelLogic.toggleFrontWindDirection(state.acWindMode, part).also {
            state.acWindMode = it
        }
        renderClimateUi()
        dispatchDeviceCommand {
            acDevice?.setAcWindMode(next)
        }
    }

    private fun applyWindLevel(level: Int) {
        markUserAction()
        val state = VehicleStateManager.getInstance()
        val clamped = AcPanelLogic.clampWindLevel(level).also { state.acWindLevel = it }
        renderClimateUi()
        dispatchDeviceCommand {
            acDevice?.setAcWindLevel(clamped)
        }
    }

    private fun setupSettingsListeners() {
        btnAutoAirEco?.setOnClickListener {
            markUserAction()
            autoAirMode = BYDAutoSettingDevice.AC_AUTO_AIR_ECONOMY
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACAutoAir(BYDAutoSettingDevice.AC_AUTO_AIR_ECONOMY) }
        }
        btnAutoAirComfort?.setOnClickListener {
            markUserAction()
            autoAirMode = BYDAutoSettingDevice.AC_AUTO_AIR_COMFORT
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACAutoAir(BYDAutoSettingDevice.AC_AUTO_AIR_COMFORT) }
        }

        btnAutoWindSmall?.setOnClickListener {
            markUserAction()
            autoWindLevel = BYDAutoSettingDevice.AC_AUTO_WIND_SMALL
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACAutoWindLevel(BYDAutoSettingDevice.AC_AUTO_WIND_SMALL) }
        }
        btnAutoWindMedium?.setOnClickListener {
            markUserAction()
            autoWindLevel = BYDAutoSettingDevice.AC_AUTO_WIND_MEDIUM
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACAutoWindLevel(BYDAutoSettingDevice.AC_AUTO_WIND_MEDIUM) }
        }
        btnAutoWindLarge?.setOnClickListener {
            markUserAction()
            autoWindLevel = BYDAutoSettingDevice.AC_AUTO_WIND_LARGE
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACAutoWindLevel(BYDAutoSettingDevice.AC_AUTO_WIND_LARGE) }
        }

        btnBtWindOff?.setOnClickListener {
            markUserAction()
            btWindState = 0
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACBTWind(0) }
        }
        btnBtWindOn?.setOnClickListener {
            markUserAction()
            btWindState = 1
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACBTWind(1) }
        }

        btnPauseCycleOff?.setOnClickListener {
            markUserAction()
            pauseCycleState = 0
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACPauseCycle(0) }
        }
        btnPauseCycleOn?.setOnClickListener {
            markUserAction()
            pauseCycleState = 1
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACPauseCycle(1) }
        }

        btnTunnelCycleOff?.setOnClickListener {
            markUserAction()
            tunnelCycleState = 0
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACTunnelCycle(0) }
        }
        btnTunnelCycleOn?.setOnClickListener {
            markUserAction()
            tunnelCycleState = 1
            renderSettingsUi()
            dispatchDeviceCommand { settingDevice?.setACTunnelCycle(1) }
        }

        remoteTimeBtns.forEach { (option, btn) ->
            btn.setOnClickListener {
                markUserAction()
                remoteCtrlTime = option
                renderSettingsUi()
                dispatchDeviceCommand { acDevice?.setAcRemoteCtrlTime(option) }
            }
        }
    }

    // ==================== 硬件状态同步 ====================

    private fun requestAsyncSync(ignoreCooldown: Boolean, forceResyncIfBusy: Boolean) {
        if (!isShowing) return
        if (!ignoreCooldown && SystemClock.elapsedRealtime() - lastCommandTime < COMMAND_COOLDOWN_MS) {
            return
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            if (forceResyncIfBusy) {
                pendingResync.set(true)
            }
            return
        }

        val session = showSessionId.get()
        val cmdSeq = commandSequence.get()
        val tabSnapshot = activeTab
        val ctx = appContext ?: run {
            syncInFlight.set(false)
            return
        }

        ioExecutor.execute {
            try {
                if (!isShowing || session != showSessionId.get()) return@execute
                ensureDevicesReady(ctx)
                val snapshot = collectSyncSnapshot(ctx, tabSnapshot)
                handler.post {
                    applySyncSnapshotOnMain(
                        session = session,
                        cmdSeq = cmdSeq,
                        tabSnapshot = tabSnapshot,
                        ignoreCooldown = ignoreCooldown,
                        snapshot = snapshot
                    )
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "Error syncing AC panel hardware state", e)
            } finally {
                syncInFlight.set(false)
                if (pendingResync.compareAndSet(true, false) && isShowing) {
                    handler.post {
                        requestAsyncSync(ignoreCooldown = true, forceResyncIfBusy = false)
                    }
                }
            }
        }
    }

    private fun collectSyncSnapshot(
        appCtx: Context,
        tab: MainTab
    ): SyncSnapshot {
        val ac = acDevice
        if (ac == null || !ac.isAvailable) {
            return SyncSnapshot(
                reconnectedOnly = false,
                header = HeaderSnapshot(
                    acAvailable = false,
                    acStartState = -1,
                    acOutTemp = -1
                ),
                tab = null
            )
        }

        val dTemp = ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)
        val fan = ac.getAcWindLevel()
        if (dTemp == -1 && fan == -1) {
            ac.reconnect(appCtx)
            settingDevice?.reconnect(appCtx)
            return SyncSnapshot(reconnectedOnly = true, header = null, tab = null)
        }

        val header = readHeaderSnapshot(ac)
        val tabSnapshot = when (tab) {
            MainTab.CLIMATE -> TabSnapshot.Climate(readClimateSnapshot(ac, header.acStartState, dTemp, fan))
            MainTab.SETTINGS -> TabSnapshot.Settings(readSettingsSnapshot(ac))
        }
        return SyncSnapshot(reconnectedOnly = false, header = header, tab = tabSnapshot)
    }

    private fun readHeaderSnapshot(ac: BYDAutoAcDevice): HeaderSnapshot {
        return HeaderSnapshot(
            acAvailable = true,
            acStartState = ac.getAcStartState(),
            acOutTemp = ac.getTemprature(BYDAutoAcDevice.AREA_OUT)
        )
    }

    private fun readClimateSnapshot(
        ac: BYDAutoAcDevice,
        acStartState: Int,
        driverTemp: Int,
        windLevel: Int
    ): ClimateSnapshot {
        return ClimateSnapshot(
            acStartState = acStartState,
            acControlMode = ac.getAcControlMode(),
            acCompressorMode = ac.getAcCompressorMode(),
            acMaxCooling = ac.getAcMaxCoolingState(),
            acTempControlMode = ac.getAcTemperatureControlMode(),
            acDefrostFront = ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT),
            acDefrostRear = ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR),
            acCycleMode = ac.getAcCycleMode(),
            acVentilationState = ac.getAcVentilationState(),
            acWindMode = ac.getAcWindMode(),
            acWindLevel = windLevel,
            acDriverTemp = driverTemp,
            acPassengerTemp = ac.getTemprature(BYDAutoAcDevice.AREA_PASSENGER)
        )
    }

    private fun readSettingsSnapshot(ac: BYDAutoAcDevice): SettingsSnapshot {
        val setting = settingDevice
        var airMode: Int? = null
        var windLvl: Int? = null
        var btWind: Int? = null
        var pauseCycle: Int? = null
        var tunnelCycle: Int? = null
        if (setting != null && setting.isAvailable) {
            val air = setting.getACAutoAir()
            if (air in 1..2) airMode = air
            val wind = setting.getACAutoWindLevel()
            if (wind in 1..3) windLvl = wind
            val bt = setting.getACBTWind()
            if (bt == 0 || bt == 1) btWind = bt
            val pause = setting.getACPauseCycle()
            if (pause == 0 || pause == 1) pauseCycle = pause
            val tunnel = setting.getACTunnelCycle()
            if (tunnel == 0 || tunnel == 1) tunnelCycle = tunnel
        }
        var rTime: Int? = null
        if (ac.isAvailable) {
            val rt = ac.getAcRemoteCtrlTime()
            if (rt in 1..5) rTime = rt
        }
        return SettingsSnapshot(
            autoAirMode = airMode,
            autoWindLevel = windLvl,
            btWindState = btWind,
            pauseCycleState = pauseCycle,
            tunnelCycleState = tunnelCycle,
            remoteCtrlTime = rTime
        )
    }

    private fun applySyncSnapshotOnMain(
        session: Long,
        cmdSeq: Long,
        tabSnapshot: MainTab,
        ignoreCooldown: Boolean,
        snapshot: SyncSnapshot
    ) {
        if (!isShowing || session != showSessionId.get() || snapshot.reconnectedOnly) return
        if (cmdSeq != commandSequence.get()) return
        if (!ignoreCooldown && SystemClock.elapsedRealtime() - lastCommandTime < COMMAND_COOLDOWN_MS) {
            return
        }

        val state = VehicleStateManager.getInstance()
        snapshot.header?.let { h ->
            if (!h.acAvailable) {
                renderHeaderUi(state)
                return
            }
            state.acStartState = h.acStartState
            state.acOutTemp = h.acOutTemp
            renderHeaderUi(state)
        }

        if (activeTab != tabSnapshot) {
            requestAsyncSync(ignoreCooldown = true, forceResyncIfBusy = true)
            return
        }

        when (val tabData = snapshot.tab) {
            is TabSnapshot.Climate -> {
                val c = tabData.data
                state.acStartState = c.acStartState
                state.acControlMode = c.acControlMode
                state.acCompressorMode = c.acCompressorMode
                state.acMaxCooling = c.acMaxCooling
                state.acTempControlMode = c.acTempControlMode
                state.acDefrostFront = c.acDefrostFront
                state.acDefrostRear = c.acDefrostRear
                state.acCycleMode = c.acCycleMode
                state.acVentilationState = c.acVentilationState
                state.acWindMode = c.acWindMode
                state.acWindLevel = c.acWindLevel
                state.acDriverTemp = c.acDriverTemp
                state.acPassengerTemp = c.acPassengerTemp
                renderClimateUi()
            }
            is TabSnapshot.Settings -> {
                val st = tabData.data
                st.autoAirMode?.let { autoAirMode = it }
                st.autoWindLevel?.let { autoWindLevel = it }
                st.btWindState?.let { btWindState = it }
                st.pauseCycleState?.let { pauseCycleState = it }
                st.tunnelCycleState?.let { tunnelCycleState = it }
                st.remoteCtrlTime?.let { remoteCtrlTime = it }
                renderSettingsUi()
            }
            null -> Unit
        }
    }

    // ==================== UI 渲染 ====================

    private fun renderActiveTabUi() {
        when (activeTab) {
            MainTab.CLIMATE -> renderClimateUi()
            MainTab.SETTINGS -> renderSettingsUi()
        }
    }

    private fun applyTabSelection(selected: MainTab) {
        activeTab = selected
        MainTab.values().forEach { tab ->
            val isSel = tab == selected
            pageViews[tab]?.visibility = if (isSel) View.VISIBLE else View.GONE
            tabContainers[tab]?.setBackgroundResource(if (isSel) R.drawable.bg_ac_sidebar_item_selected else 0)
            tabTexts[tab]?.setTextColor(if (isSel) COLOR_TEXT_ACCENT else COLOR_TEXT_MUTED)
            tabIcons[tab]?.setColorFilter(if (isSel) COLOR_TEXT_ACCENT else COLOR_TEXT_MUTED)
        }
    }

    private fun renderHeaderUi(state: VehicleStateManager) {
        val outTemp = state.acOutTemp
        val validOutTemp = (acDevice?.isAvailable == true) && outTemp in -40..60
        tvHeaderOutTemp?.text = if (validOutTemp) "车外温度 ${outTemp}°C" else "车外温度 --°C"

        val acOn = state.acStartState == BYDAutoAcDevice.AC_POWER_ON
        tvHeaderAcStatus?.text = if (acOn) "前排空调运行中" else "空调已关闭"
        tvHeaderAcStatus?.setBackgroundResource(if (acOn) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tvHeaderAcStatus?.setTextColor(if (acOn) COLOR_TEXT_ACTIVE else COLOR_TEXT_MUTED)
    }

    private fun renderClimateUi() {
        val state = VehicleStateManager.getInstance()
        renderHeaderUi(state)

        val frontOn = state.acStartState == BYDAutoAcDevice.AC_POWER_ON
        btnClimateFrontPower?.setBackgroundResource(if (frontOn) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tvClimateFrontPower?.text = if (frontOn) "开" else "关"
        tvClimateFrontPower?.setTextColor(if (frontOn) COLOR_TEXT_ACTIVE else COLOR_TEXT_NORMAL)

        val autoOn = state.acControlMode == BYDAutoAcDevice.AC_CTRLMODE_AUTO
        stylePillText(btnClimateFrontAuto, autoOn)

        val compOn = state.acCompressorMode == BYDAutoAcDevice.AC_COMPRESSOR_ON
        stylePillText(btnClimateFrontAc, compOn)

        val maxOn = state.acMaxCooling == BYDAutoAcDevice.AC_MAX_COOLING_ON
        btnClimateFrontMax?.setBackgroundResource(if (maxOn) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tvClimateFrontMax?.setTextColor(if (maxOn) COLOR_TEXT_ACTIVE else COLOR_TEXT_NORMAL)

        val fDefrost = state.acDefrostFront == 1
        btnClimateFrontDefrost?.setBackgroundResource(if (fDefrost) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tvClimateFrontDefrost?.setTextColor(if (fDefrost) COLOR_TEXT_ACTIVE else COLOR_TEXT_NORMAL)

        val rDefrost = state.acDefrostRear == 1
        btnClimateRearDefrost?.setBackgroundResource(if (rDefrost) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tvClimateRearDefrost?.setTextColor(if (rDefrost) COLOR_TEXT_ACTIVE else COLOR_TEXT_NORMAL)

        val inLoop = state.acCycleMode == BYDAutoAcDevice.AC_CYCLEMODE_INLOOP
        btnClimateCycle?.setBackgroundResource(if (inLoop) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        ivClimateCycle?.setImageResource(if (inLoop) R.drawable.ic_ac_cycle_in else R.drawable.ic_ac_cycle_out)

        val ventOn = state.acVentilationState == BYDAutoAcDevice.AC_VENTILATION_ON
        stylePillText(btnClimateVentilation, ventOn)

        // 温度（主副驾同步）
        renderTempColumn(
            temp = state.acDriverTemp,
            prevTv = tvTempLeftPrev,
            curTv = tvTempLeftCurrent,
            nextTv = tvTempLeftNext,
            labelTv = tvTempLeftLabel,
            label = "主副驾同步"
        )

        // 吹风示意图
        val dirs = AcPanelLogic.decodeWindMode(state.acWindMode)
        btnWindDirDefrost?.setBackgroundResource(if (dirs.defrost) R.drawable.bg_ac_circle_on else R.drawable.bg_ac_circle_off)
        btnWindDirFace?.setBackgroundResource(if (dirs.face) R.drawable.bg_ac_circle_on else R.drawable.bg_ac_circle_off)
        btnWindDirFoot?.setBackgroundResource(if (dirs.foot) R.drawable.bg_ac_circle_on else R.drawable.bg_ac_circle_off)

        acAirflowView?.apply {
            isAcOn = frontOn
            isRearMode = false
            windDefrost = dirs.defrost
            windFace = dirs.face
            windFoot = dirs.foot
        }

        // 风量
        val fan = state.acWindLevel.coerceIn(0, 7)
        windLevelBar?.maxLevel = 7
        windLevelBar?.level = fan
        tvWindLevelValue?.text = if (state.acWindLevel > 0) "${state.acWindLevel}档" else "--档"
    }

    private fun renderTempColumn(
        temp: Int,
        prevTv: TextView?,
        curTv: TextView?,
        nextTv: TextView?,
        labelTv: TextView?,
        label: String
    ) {
        curTv?.text = AcPanelLogic.formatTempMain(temp)
        prevTv?.text = AcPanelLogic.formatTempNeighbor(temp, +1)
        nextTv?.text = AcPanelLogic.formatTempNeighbor(temp, -1)
        labelTv?.text = label
    }

    private fun renderSettingsUi() {
        styleSegmentPair(
            btnAutoAirEco,
            btnAutoAirComfort,
            secondSelected = autoAirMode == BYDAutoSettingDevice.AC_AUTO_AIR_COMFORT,
            firstSelected = autoAirMode == BYDAutoSettingDevice.AC_AUTO_AIR_ECONOMY
        )

        val windBtns = mapOf(
            BYDAutoSettingDevice.AC_AUTO_WIND_SMALL to btnAutoWindSmall,
            BYDAutoSettingDevice.AC_AUTO_WIND_MEDIUM to btnAutoWindMedium,
            BYDAutoSettingDevice.AC_AUTO_WIND_LARGE to btnAutoWindLarge
        )
        windBtns.forEach { (k, v) -> styleSegmentChoice(v, autoWindLevel == k) }

        styleSegmentPair(
            btnBtWindOff,
            btnBtWindOn,
            secondSelected = btWindState == 1,
            firstSelected = btWindState == 0,
            firstBg = R.drawable.bg_ac_segment_off_selected
        )
        styleSegmentPair(
            btnPauseCycleOff,
            btnPauseCycleOn,
            secondSelected = pauseCycleState == 1,
            firstSelected = pauseCycleState == 0,
            firstBg = R.drawable.bg_ac_segment_off_selected
        )
        styleSegmentPair(
            btnTunnelCycleOff,
            btnTunnelCycleOn,
            secondSelected = tunnelCycleState == 1,
            firstSelected = tunnelCycleState == 0,
            firstBg = R.drawable.bg_ac_segment_off_selected
        )

        remoteTimeBtns.forEach { (opt, tv) -> styleSegmentChoice(tv, remoteCtrlTime == opt) }
    }

    // ==================== 样式辅助 ====================

    private fun stylePillText(tv: TextView?, active: Boolean) {
        tv ?: return
        tv.setBackgroundResource(if (active) R.drawable.bg_ac_pill_on else R.drawable.bg_ac_pill_off)
        tv.setTextColor(if (active) COLOR_TEXT_ACTIVE else COLOR_TEXT_NORMAL)
    }

    private fun styleSegmentChoice(tv: TextView?, selected: Boolean, activeBg: Int = R.drawable.bg_ac_pill_on) {
        tv ?: return
        tv.setBackgroundResource(if (selected) activeBg else 0)
        tv.setTextColor(if (selected) COLOR_TEXT_ACTIVE else COLOR_TEXT_MUTED)
    }

    private fun styleSegmentPair(
        first: TextView?,
        second: TextView?,
        secondSelected: Boolean,
        firstSelected: Boolean = !secondSelected,
        activeBg: Int = R.drawable.bg_ac_pill_on,
        firstBg: Int = activeBg
    ) {
        styleSegmentChoice(first, firstSelected, firstBg)
        styleSegmentChoice(second, secondSelected, activeBg)
    }

}
