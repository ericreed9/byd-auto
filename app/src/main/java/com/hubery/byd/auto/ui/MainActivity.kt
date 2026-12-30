package com.hubery.byd.auto.ui

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.hubery.byd.auto.BuildConfig
import com.hubery.byd.auto.R
import com.hubery.byd.auto.bridge.BridgeClient
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AccessibilityRecoveryPolicy
import com.hubery.byd.auto.manager.AccessibilitySelfTestStore
import com.hubery.byd.auto.manager.KeyBindingManager
import com.hubery.byd.auto.manager.RotationManager
import com.hubery.byd.auto.manager.RuntimePermissionRequests
import com.hubery.byd.auto.manager.SetupGuidePrefs
import com.hubery.byd.auto.manager.SetupStatus
import com.hubery.byd.auto.manager.SetupStatusChecker
import com.hubery.byd.auto.sdk.BYDReflectUtil
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.util.VehicleSystemInfo
import com.hubery.byd.auto.voice.FloatVoiceBallManager

class MainActivity : BaseActivity() {
    private lateinit var coreStatus: TextView
    private lateinit var accStatus: TextView
    private lateinit var bridgeStatus: TextView
    private lateinit var forceLandscapeSwitch: SwitchMaterial
    private lateinit var hotkeyPreviewContainer: LinearLayout
    private lateinit var permSecureView: TextView
    private lateinit var permOverlayView: TextView
    private lateinit var permAccView: TextView
    private lateinit var dilinkInfoView: TextView
    private lateinit var versionView: TextView
    private lateinit var setupBanner: View
    private lateinit var setupBannerText: TextView
    private var recoveryAttemptInProgress = false
    private var lastAccRunning = false
    private val bridgeStatusHandler = Handler(Looper.getMainLooper())
    private val bridgeStatusTicker = object : Runnable {
        override fun run() {
            if (::accStatus.isInitialized &&
                NavBarAccessibilityService.isRunning != lastAccRunning
            ) {
                refreshHomeState()
            } else {
                updateCoreStatus()
                updateBridgeStatus()
            }
            bridgeStatusHandler.postDelayed(this, BRIDGE_STATUS_REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogger.init(this)
        KeyBindingManager.init(this)
        startService(Intent(this, BYDCoreService::class.java))
        setContentView(R.layout.activity_main)
        CockpitNavRailHelper.bind(this, CockpitTab.HOME)
        bindViews()
        bindActions()
        refreshHomeState()
        // 用户打开应用时：确保悬浮球显示；若无障碍未运行则主动尝试修复并给出状态提示
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                FloatVoiceBallManager.ensureShown(this)
                val canSelfHeal = BYDReflectUtil.hasBydSdk() || BYDReflectUtil.isWaydroidEnv()
                val withinBootGrace = AccessibilityRecoveryPolicy.shouldDeferAfterBoot(
                    SystemClock.elapsedRealtime()
                )
                if (canSelfHeal && !NavBarAccessibilityService.isRunning && !withinBootGrace) {
                    startAccessibilityRecovery(auto = true)
                } else if (canSelfHeal && withinBootGrace && !NavBarAccessibilityService.isRunning) {
                    FileLogger.i(
                        TAG,
                        "Accessibility auto-recovery deferred during boot bind grace period"
                    )
                }
                maybeReportAccessibilitySelfTest()
            }
        }, ACCESSIBILITY_AUTO_RECOVER_DELAY_MS)
        val autoShowGuide = maybeAutoShowSetupGuide()
        if (isBydCarEnvironment()) {
            // 车机环境下优先等待本地 ADB 完成静默授权，再检查是否仍有缺失权限需要弹窗兜底
            if (!autoShowGuide) {
                window.decorView.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        requestAllRuntimePermissions()
                        refreshHomeState()
                    }
                }, 2500L)
            }
        } else if (!autoShowGuide) {
            requestAllRuntimePermissions()
        }
        UpdatePromptController.scheduleStartupCheck(this)
    }

    private fun bindViews() {
        coreStatus = findViewById(R.id.tv_core_status)
        accStatus = findViewById(R.id.tv_home_acc_status)
        bridgeStatus = findViewById(R.id.tv_bridge_status)
        forceLandscapeSwitch = findViewById(R.id.switch_home_force_landscape)
        hotkeyPreviewContainer = findViewById(R.id.home_hotkey_preview_container)
        permSecureView = findViewById(R.id.tv_home_perm_secure)
        permOverlayView = findViewById(R.id.tv_home_perm_overlay)
        permAccView = findViewById(R.id.tv_home_perm_acc)
        dilinkInfoView = findViewById(R.id.tv_home_dilink_info)
        versionView = findViewById(R.id.tv_home_version)
        setupBanner = findViewById(R.id.card_setup_banner)
        setupBannerText = findViewById(R.id.tv_setup_banner)
    }

    private fun bindActions() {
        val setupGuideAction = {
            startActivity(Intent(this, SetupGuideActivity::class.java))
        }
        setupBanner.setOnClickListener { setupGuideAction() }
        accStatus.setOnClickListener { onAccStatusClicked(setupGuideAction) }
        findViewById<MaterialButton>(R.id.btn_setup_banner).setOnClickListener {
            setupGuideAction()
        }

        val keyBindingAction = {
            startActivity(Intent(this, KeyConfigActivity::class.java))
        }
        // 整卡不再作为第二入口，只保留卡片内的主按钮，避免同一目标两个点击热区
        findViewById<MaterialButton>(R.id.btn_key_binding_manage).setOnClickListener { keyBindingAction() }

        val carToolsAction = {
            startActivity(Intent(this, CarToolsActivity::class.java))
        }
        findViewById<MaterialCardView>(R.id.card_home_permissions).setOnClickListener { carToolsAction() }
        findViewById<MaterialButton>(R.id.btn_home_car_tools).setOnClickListener { carToolsAction() }

        findViewById<MaterialButton>(R.id.btn_home_vehicle_debug).setOnClickListener {
            startActivity(Intent(this, VehicleControlDebugActivity::class.java))
        }

        findViewById<MaterialButton>(R.id.btn_home_check_update).setOnClickListener {
            startActivity(Intent(this, UpdateActivity::class.java))
        }

        bridgeStatus.setOnClickListener {
            when {
                !BYDReflectUtil.hasBydSdk() ->
                    Toast.makeText(this, "当前不是比亚迪车机环境，无需车控桥接", Toast.LENGTH_SHORT).show()
                BridgeClient.currentState() == BridgeClient.State.READY &&
                    BridgeClient.isSdkReady() != false ->
                    Toast.makeText(this, "车控桥接已连接", Toast.LENGTH_SHORT).show()
                BridgeClient.currentState() == BridgeClient.State.STARTING ->
                    Toast.makeText(this, "车控桥接正在连接，请稍候", Toast.LENGTH_SHORT).show()
                BridgeClient.currentState() == BridgeClient.State.READY ->
                    Toast.makeText(this, "车控桥接异常：车机 SDK 不可用，请查看日志", Toast.LENGTH_SHORT).show()
                else -> {
                    BridgeClient.retryNow(this)
                    Toast.makeText(this, "正在重试连接车控桥接", Toast.LENGTH_SHORT).show()
                    updateBridgeStatus()
                }
            }
        }
    }

    private fun onAccStatusClicked(openSetupGuide: () -> Unit) {
        if (NavBarAccessibilityService.isRunning) {
            FloatVoiceBallManager.ensureShown(this)
            Toast.makeText(this, "无障碍服务已连接", Toast.LENGTH_SHORT).show()
            return
        }
        if (recoveryAttemptInProgress) {
            Toast.makeText(this, "正在修复无障碍服务，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        startAccessibilityRecovery(auto = false, openSetupGuideOnFailure = openSetupGuide)
    }

    private fun startAccessibilityRecovery(
        auto: Boolean,
        openSetupGuideOnFailure: (() -> Unit)? = null
    ) {
        if (recoveryAttemptInProgress) return
        if (NavBarAccessibilityService.isRunning) return
        recoveryAttemptInProgress = true
        accStatus.text = "● 正在修复无障碍…"
        accStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_amber)
        accStatus.setTextColor(Color.parseColor("#FFC66D"))
        FileLogger.i(TAG, "Accessibility recovery triggered auto=$auto")
        Toast.makeText(
            this,
            if (auto) "检测到无障碍服务未连接，正在尝试自动恢复…" else "正在尝试恢复无障碍服务…",
            Toast.LENGTH_SHORT
        ).show()

        AccessibilityRecoveryManager.recoverAsync(
            context = this,
            forceToggle = true,
            adbWaitMs = 3_000L
        ) { outcome ->
            recoveryAttemptInProgress = false
            if (isFinishing || isDestroyed) return@recoverAsync
            FloatVoiceBallManager.ensureShown(this)
            refreshHomeState()
            FileLogger.i(
                TAG,
                "Accessibility recovery finished action=${outcome.action}" +
                    " adb=${outcome.adbConnected} running=${outcome.runningAfter}" +
                    " hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}"
            )
            if (outcome.success) {
                Toast.makeText(this, "无障碍服务已恢复连接", Toast.LENGTH_SHORT).show()
            } else {
                val reason = when {
                    !outcome.adbConnected -> "本地 ADB 未就绪，无法自动修复"
                    !outcome.hasServiceAfter -> "无障碍服务未能写入系统设置"
                    else -> "系统尚未重新绑定无障碍服务"
                }
                val tip = if (auto) {
                    "无障碍服务未连接（$reason）；可点击顶部“无障碍”状态胶囊重试，或进入初始化向导手动开启"
                } else {
                    "无障碍服务自动修复未成功（$reason），已打开引导页"
                }
                Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
                if (!auto) {
                    openSetupGuideOnFailure?.invoke()
                } else {
                    // 系统绑定可能略晚于 1.5s 轮询窗口，稍后再刷新一次状态胶囊
                    bridgeStatusHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) refreshHomeState()
                    }, 1_500L)
                }
            }
        }
    }

    /**
     * 首次启动或升级后首次打开时，如果核心授权还没完成，自动进入初始化向导。
     * 只自动弹一次，之后由首页横幅持续提醒；
     * 例外：上次自动授权被中断（进程被杀/系统移除向导）时，无论是否弹过都重新拉起向导续跑。
     */
    private fun maybeAutoShowSetupGuide(): Boolean {
        val interrupted = SetupGuidePrefs.isGrantInterrupted(this)
        if (SetupGuidePrefs.isAutoShown(this) && !interrupted) return false
        SetupGuidePrefs.markAutoShown(this)
        val status = SetupStatusChecker.captureLocal(this)
        if (status.coreReady) {
            if (interrupted) SetupGuidePrefs.clearGrantInterrupted(this)
            return false
        }
        FileLogger.i(TAG, "Core setup incomplete, opening setup guide interrupted=$interrupted")
        startActivity(Intent(this, SetupGuideActivity::class.java))
        return true
    }

    private fun isBydCarEnvironment(): Boolean {
        if (isCarMode()) return true
        val identity = listOf(Build.MANUFACTURER, Build.BRAND, Build.MODEL)
            .joinToString(" ")
        return identity.contains("byd", ignoreCase = true)
    }

    private fun requestAllRuntimePermissions() {
        val needed = RuntimePermissionRequests.missing(this)
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            refreshHomeState()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::coreStatus.isInitialized) {
            refreshHomeState()
            FloatVoiceBallManager.ensureShown(this)
            bridgeStatusHandler.removeCallbacks(bridgeStatusTicker)
            bridgeStatusHandler.post(bridgeStatusTicker)
        }
    }

    override fun onPause() {
        bridgeStatusHandler.removeCallbacks(bridgeStatusTicker)
        super.onPause()
    }

    private fun refreshHomeState() {
        val status = SetupStatusChecker.captureLocal(this)
        val accConnected = status.accessibilityReady
        lastAccRunning = NavBarAccessibilityService.isRunning
        updateCoreStatus()
        accStatus.text = if (NavBarAccessibilityService.isRunning) {
            "● 无障碍已连接"
        } else if (accConnected) {
            "● 无障碍等待重连"
        } else {
            "● 无障碍未授权"
        }
        accStatus.setBackgroundResource(
            if (NavBarAccessibilityService.isRunning) R.drawable.bg_cockpit_pill_blue else R.drawable.bg_cockpit_pill_amber
        )
        accStatus.setTextColor(
            Color.parseColor(if (NavBarAccessibilityService.isRunning) "#8FD0FF" else "#FFC66D")
        )
        updateBridgeStatus()

        forceLandscapeSwitch.setOnCheckedChangeListener(null)
        forceLandscapeSwitch.isChecked = RotationManager.isForceLandscapeEnabled(this)
        forceLandscapeSwitch.setOnCheckedChangeListener { _, isChecked ->
            RotationManager.setForceLandscapeEnabled(this, isChecked)
        }

        renderHotkeyPreview()
        renderPermissionGrid(status)
        renderSetupBanner(status)
        renderSystemSummary()
    }

    private fun updateCoreStatus() {
        if (!::coreStatus.isInitialized) return
        if (BYDCoreService.isRunning) {
            coreStatus.text = getString(R.string.home_core_running)
            coreStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_mint)
            coreStatus.setTextColor(Color.parseColor("#7CEAC7"))
        } else {
            coreStatus.text = "● 核心服务未运行"
            coreStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_coral)
            coreStatus.setTextColor(Color.parseColor("#FF8E97"))
        }
    }

    private fun updateBridgeStatus() {
        if (!::bridgeStatus.isInitialized) return
        val bydEnv = BYDReflectUtil.hasBydSdk()
        val state = BridgeClient.currentState()
        val text: String
        val backgroundRes: Int
        val textColor: Int
        when {
            state == BridgeClient.State.READY && BridgeClient.isSdkReady() == false -> {
                text = "● 车控桥接异常"
                backgroundRes = R.drawable.bg_cockpit_pill_coral
                textColor = Color.parseColor("#FF8E97")
            }
            state == BridgeClient.State.READY -> {
                text = "● 车控桥接已连接"
                backgroundRes = R.drawable.bg_cockpit_pill_mint
                textColor = Color.parseColor("#7CEAC7")
            }
            state == BridgeClient.State.STARTING -> {
                text = "● 车控桥接连接中"
                backgroundRes = R.drawable.bg_cockpit_pill_amber
                textColor = Color.parseColor("#FFC66D")
            }
            state == BridgeClient.State.UNAVAILABLE -> {
                text = "● 车控桥接失败"
                backgroundRes = R.drawable.bg_cockpit_pill_coral
                textColor = Color.parseColor("#FF8E97")
            }
            bydEnv -> {
                text = "○ 车控桥接未启动"
                backgroundRes = R.drawable.bg_cockpit_pill_amber
                textColor = Color.parseColor("#FFC66D")
            }
            else -> {
                text = "○ 非比亚迪环境"
                backgroundRes = R.drawable.bg_cockpit_pill_neutral
                textColor = Color.parseColor("#9FB3C8")
            }
        }
        bridgeStatus.text = text
        bridgeStatus.setBackgroundResource(backgroundRes)
        bridgeStatus.setTextColor(textColor)
    }

    private fun renderHotkeyPreview() {
        hotkeyPreviewContainer.removeAllViews()
        val groupedMappings = KeyBindingManager.getMappings().entries
            .map { (keyString, commandId) ->
                val segments = keyString.split("_")
                val hasClickType = segments.size >= 3 &&
                    segments.last().toIntOrNull() in 0..2 &&
                    segments[segments.lastIndex - 1].toIntOrNull() != null
                val clickType = if (hasClickType) segments.last().toIntOrNull() ?: 0 else 0
                val keyCode = when {
                    hasClickType -> segments[segments.lastIndex - 1]
                    segments.size >= 2 -> segments.last()
                    else -> keyString
                }
                val rawDevice = when {
                    hasClickType -> segments.dropLast(2).joinToString("_")
                    segments.size >= 2 -> segments.dropLast(1).joinToString("_")
                    else -> getString(R.string.key_unknown_device)
                }
                PreviewBinding(rawDevice, keyCode, clickType, commandId)
            }
            .groupBy { it.device to it.keyCode }
            .values
            .map { bindings -> bindings.sortedBy { it.clickType } }
            .sortedBy { it.first().device.lowercase() }
            .take(3)

        if (groupedMappings.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无已生效按键绑定，点击下方进入配置"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#8494A8"))
                textSize = 12.5f
                setBackgroundResource(R.drawable.bg_cockpit_inset_box)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(84)
                )
            }
            hotkeyPreviewContainer.addView(empty)
            return
        }

        groupedMappings.forEachIndexed { index, bindings ->
            val first = bindings.first()
            val displayDevice = if (first.device == "simulate-keys") {
                getString(R.string.key_mapping_direction_device)
            } else {
                first.device
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_cockpit_inset_box)
                setPadding(dp(11), dp(7), dp(11), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index > 0) topMargin = dp(6)
                }
            }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = "$displayDevice · Key ${first.keyCode}"
                setTextColor(Color.parseColor("#F5F8FC"))
                textSize = 12.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            })
            topRow.addView(TextView(this).apply {
                text = bindings.joinToString("/") { clickTypeLabel(it.clickType) }
                setTextColor(Color.parseColor("#B6C3D3"))
                textSize = 11f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            })
            row.addView(topRow)
            row.addView(TextView(this).apply {
                text = bindings.joinToString("  /  ") { binding ->
                    "${clickTypeLabel(binding.clickType)} · " +
                        KeyConfigActivity.actionLabelFor(binding.commandId)
                }
                setTextColor(Color.parseColor("#B6C3D3"))
                textSize = 11.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            })
            hotkeyPreviewContainer.addView(row)
        }
    }

    private fun clickTypeLabel(clickType: Int): String = when (clickType) {
        1 -> "双击"
        else -> "单击"
    }

    private fun renderPermissionGrid(status: SetupStatus) {
        applyPermBadge(permSecureView, "系统设置", status.writeSecureSettings)
        applyPermBadge(permOverlayView, "悬浮窗", status.overlay)
        applyPermBadge(permAccView, "无障碍服务", status.accessibilityReady)
    }

    private fun renderSetupBanner(status: SetupStatus) {
        if (status.coreReady) {
            setupBanner.visibility = View.GONE
            return
        }
        setupBanner.visibility = View.VISIBLE
        val missing = status.missingCoreItems
        // 具体缺哪几项在下方权限卡片已有逐项状态，这里只提示数量，避免同一屏重复列出。
        setupBannerText.text = "还有 ${missing.size} 项核心授权未完成"
    }

    private fun applyPermBadge(view: TextView, label: String, ok: Boolean) {
        view.text = if (ok) "✓ $label" else "✗ $label"
        view.setTextColor(Color.parseColor(if (ok) "#7CEAC7" else "#FFC66D"))
    }

    private fun renderSystemSummary() {
        val snapshot = VehicleSystemInfo.capture()
        val dilink = snapshot.displayOrFallback(snapshot.dilinkVersion, "DiLink 车机")
        val slot = snapshot.activeSlotLabel()
        dilinkInfoView.text = "$dilink · $slot"
        versionView.text = "v${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}"
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private data class PreviewBinding(
        val device: String,
        val keyCode: String,
        val clickType: Int,
        val commandId: Int
    )

    /**
     * 若本次启动来自「无障碍自愈自测」，观察服务是否自动重新绑定并在界面弹出明确结论。
     * 这样纯点击即可验证 Guardian 僵死态兜底那条 force-stop + relaunch 链路是否生效。
     */
    private fun maybeReportAccessibilitySelfTest() {
        if (!AccessibilitySelfTestStore.consumePending(this)) return
        FileLogger.i(TAG, "Accessibility self-test pending detected, observing auto-recovery")
        val deadline = System.currentTimeMillis() + SELF_TEST_OBSERVE_MS
        val observer = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (NavBarAccessibilityService.isRunning) {
                    showAccessibilitySelfTestResult(recovered = true)
                } else if (System.currentTimeMillis() >= deadline) {
                    showAccessibilitySelfTestResult(recovered = false)
                } else {
                    bridgeStatusHandler.postDelayed(this, SELF_TEST_POLL_MS)
                }
            }
        }
        bridgeStatusHandler.postDelayed(observer, SELF_TEST_POLL_MS)
    }

    private fun showAccessibilitySelfTestResult(recovered: Boolean) {
        FileLogger.i(TAG, "Accessibility self-test result: recovered=$recovered")
        val title = if (recovered) "无障碍自愈自测通过" else "无障碍自愈自测未通过"
        val message = if (recovered) {
            "模拟应用被强制停止后，无障碍服务已自动重新绑定连接，悬浮球与语音按钮恢复正常。说明锁车后被杀可自动恢复。"
        } else {
            "强制重启后 ${SELF_TEST_OBSERVE_MS / 1000} 秒内无障碍服务未能自动重连。请点「上传诊断日志」，" +
                "或到应用详情强制关闭再打开测试是否为系统绑定僵死。"
        }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_PERMISSIONS = 1001
        private const val BRIDGE_STATUS_REFRESH_MS = 1000L
        private const val ACCESSIBILITY_AUTO_RECOVER_DELAY_MS = 900L
        private const val SELF_TEST_POLL_MS = 500L
        private const val SELF_TEST_OBSERVE_MS = 25_000L
    }
}
