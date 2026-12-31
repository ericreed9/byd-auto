package com.hubery.byd.auto.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AdbSwitchManager
import com.hubery.byd.auto.manager.BydSettingsLauncher
import com.hubery.byd.auto.manager.PermissionAutoGrantManager
import com.hubery.byd.auto.manager.RuntimePermissionRequests
import com.hubery.byd.auto.manager.SetupGuidePrefs
import com.hubery.byd.auto.manager.SetupStatus
import com.hubery.byd.auto.manager.SetupStatusChecker
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.FloatVoiceBallManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 全新车机首次安装向导：
 * 1. 引导开启车机本地 ADB（持有 WRITE_SECURE_SETTINGS 时由本应用直接切换）
 * 2. 通过本地 ADB 一键自动授权
 * 3. ADB 不可用时给出手动授权入口
 */
class SetupGuideActivity : BaseActivity() {

    private lateinit var tvAdbStatus: TextView
    private lateinit var tvAdbDetail: TextView
    private lateinit var tvPermAdb: TextView
    private lateinit var tvPermSecure: TextView
    private lateinit var tvPermOverlay: TextView
    private lateinit var tvPermAcc: TextView
    private lateinit var tvPermInstall: TextView
    private lateinit var tvGrantProgress: TextView
    private lateinit var tvSummary: TextView
    private lateinit var btnOpenAdb: MaterialButton
    private lateinit var btnAutoGrant: MaterialButton
    private lateinit var btnRecoverAccessibility: MaterialButton

    private var grantInProgress = false
    private var recoverInProgress = false
    private var resumeChecked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SetupGuidePrefs.markAutoShown(this)
        setContentView(R.layout.activity_setup_guide)
        bindViews()
        bindActions()
    }

    override fun onResume() {
        super.onResume()
        if (::tvAdbStatus.isInitialized) {
            refreshStatus()
        }
        if (!resumeChecked) {
            resumeChecked = true
            maybeResumeInterruptedGrant()
        }
    }

    /**
     * 上次自动授权被中断（例如进程被系统杀掉）时，重新进入向导后自动续跑，
     * 不需要用户重新点击“开始自动授权”。
     */
    private fun maybeResumeInterruptedGrant() {
        if (!SetupGuidePrefs.isGrantInterrupted(this)) return
        if (grantInProgress) return
        FileLogger.i(TAG, "Detected interrupted auto-grant, resuming setup flow")
        tvGrantProgress.text = "检测到上次初始化未完成，正在自动继续…"
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            startAutoGrant()
        }
    }

    private fun bindViews() {
        tvAdbStatus = findViewById(R.id.tv_guide_adb_status)
        tvAdbDetail = findViewById(R.id.tv_guide_adb_detail)
        tvPermAdb = findViewById(R.id.tv_guide_perm_adb)
        tvPermSecure = findViewById(R.id.tv_guide_perm_secure)
        tvPermOverlay = findViewById(R.id.tv_guide_perm_overlay)
        tvPermAcc = findViewById(R.id.tv_guide_perm_acc)
        tvPermInstall = findViewById(R.id.tv_guide_perm_install)
        tvGrantProgress = findViewById(R.id.tv_guide_grant_progress)
        tvSummary = findViewById(R.id.tv_guide_summary)
        btnOpenAdb = findViewById(R.id.btn_guide_open_adb)
        btnAutoGrant = findViewById(R.id.btn_guide_auto_grant)
        btnRecoverAccessibility = findViewById(R.id.btn_guide_recover_accessibility)
    }

    private fun bindActions() {
        btnOpenAdb.setOnClickListener { toggleAdbFromUi() }
        findViewById<MaterialButton>(R.id.btn_guide_recheck).setOnClickListener {
            tvSummary.text = "正在检测本地 ADB 与权限状态…"
            refreshStatus()
        }
        btnAutoGrant.setOnClickListener { startAutoGrant() }
        btnRecoverAccessibility.setOnClickListener { recoverAccessibilityFromUi() }

        findViewById<MaterialButton>(R.id.btn_guide_request_runtime).setOnClickListener {
            requestRuntimePermissions()
        }
        findViewById<MaterialButton>(R.id.btn_guide_open_accessibility).setOnClickListener {
            if (!BydSettingsLauncher.openAccessibilitySettings(this)) {
                Toast.makeText(this, "未找到无障碍设置入口", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btn_guide_open_overlay).setOnClickListener {
            if (!BydSettingsLauncher.openOverlaySettings(this)) {
                Toast.makeText(this, "未找到悬浮窗权限入口", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btn_guide_open_autostart).setOnClickListener {
            if (!BydSettingsLauncher.openAutoStartSettings(this)) {
                Toast.makeText(this, "未找到自启动管理入口，请在应用详情中手动设置", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btn_guide_open_unknown_install).setOnClickListener {
            if (!BydSettingsLauncher.openUnknownInstallSettings(this)) {
                Toast.makeText(this, "未找到未知来源安装入口", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btn_guide_open_app_details).setOnClickListener {
            if (!BydSettingsLauncher.openAppDetails(this)) {
                Toast.makeText(this, "无法打开应用详情", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btn_guide_finish).setOnClickListener {
            SetupGuidePrefs.markCompleted(this)
            finish()
        }
        findViewById<MaterialButton>(R.id.btn_guide_skip).setOnClickListener {
            finish()
        }
    }

    private fun refreshStatus() {
        lifecycleScope.launch {
            val status = SetupStatusChecker.capture(this@SetupGuideActivity)
            if (isFinishing || isDestroyed) return@launch
            render(status)
        }
    }

    private fun render(status: SetupStatus) {
        val adbEnabled = AdbSwitchManager.isAdbEnabled(this)
        val canToggleAdb = AdbSwitchManager.hasWriteSecureSettings(this)
        // 缺少系统设置权限时上方权限芯片与说明文字已提示，按钮只显示动作并置灰。
        btnOpenAdb.isEnabled = canToggleAdb
        btnOpenAdb.alpha = if (canToggleAdb) 1f else 0.55f
        btnOpenAdb.text = if (adbEnabled) "关闭 ADB 开关" else "一键开启 ADB"
        if (status.adbConnected) {
            tvAdbStatus.text = "● 本地 ADB 已连接 (${status.adbPort})"
            tvAdbStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_mint)
            tvAdbStatus.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
            tvAdbDetail.text = "127.0.0.1:${status.adbPort}"
            tvAdbDetail.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
        } else {
            tvAdbStatus.setText(R.string.setup_guide_adb_disconnected)
            tvAdbStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_amber)
            tvAdbStatus.setTextColor(ContextCompat.getColor(this, R.color.cockpit_amber_text))
            tvAdbDetail.text = when {
                adbEnabled -> "等待 adbd 就绪，可点击“重新检测”"
                canToggleAdb -> "点击“一键开启 ADB”，或在系统设置中手动开启"
                else -> "缺少系统设置权限，请先完成自动授权"
            }
            tvAdbDetail.setTextColor(ContextCompat.getColor(this, R.color.cockpit_amber_text))
        }

        renderPerm(tvPermAdb, "本地 ADB", status.adbConnected)
        renderPerm(tvPermSecure, "系统设置", status.writeSecureSettings)
        renderPerm(tvPermOverlay, "悬浮窗", status.overlay)
        val accRunning = NavBarAccessibilityService.isRunning
        when {
            accRunning -> renderPerm(tvPermAcc, "无障碍服务", true)
            status.accessibilityInSettings -> {
                tvPermAcc.text = "⟳ 无障碍等待重连"
                tvPermAcc.setTextColor(ContextCompat.getColor(this, R.color.cockpit_amber_text))
            }
            else -> renderPerm(tvPermAcc, "无障碍服务", false)
        }
        renderPerm(tvPermInstall, "未知来源安装", status.unknownInstall)

        if (grantInProgress) {
            btnAutoGrant.isEnabled = false
            btnAutoGrant.text = "正在自动授权…"
        } else if (status.adbConnected) {
            btnAutoGrant.isEnabled = true
            btnAutoGrant.text = "开始自动授权"
        } else {
            btnAutoGrant.isEnabled = false
            btnAutoGrant.text = "请先完成第 1 步"
        }

        val missingCore = status.missingCoreItems
        if (status.coreReady) {
            if (status.accessibilityInSettings && !accRunning) {
                tvSummary.text = "核心授权已完成 · 无障碍等待重连，可点击“一键修复”"
            } else {
                tvSummary.text = "核心授权已完成，可进入驾驶舱"
            }
            tvSummary.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
        } else {
            // 具体缺失项在 Step 02 的权限芯片中已逐项标出，底部只汇总数量。
            tvSummary.text = "还有 ${missingCore.size} 项核心授权未完成"
            tvSummary.setTextColor(ContextCompat.getColor(this, R.color.cockpit_amber_text))
        }
    }

    private fun toggleAdbFromUi() {
        if (!AdbSwitchManager.hasWriteSecureSettings(this)) {
            Toast.makeText(
                this,
                "应用缺少系统设置权限，无法切换 ADB；请先在下方完成自动授权",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val target = !AdbSwitchManager.isAdbEnabled(this)
        FileLogger.i(TAG, "Setup guide ADB switch requested: target=$target")
        btnOpenAdb.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                AdbSwitchManager.setAdbEnabled(this@SetupGuideActivity, target)
            }
            if (isFinishing || isDestroyed) return@launch
            btnOpenAdb.isEnabled = true
            Toast.makeText(this@SetupGuideActivity, result.message, Toast.LENGTH_SHORT).show()
            refreshStatus()
            if (result.ok && result.adbEnabled) {
                // 给 adbd 留出启动时间后自动重试本地 ADB 检测
                repeat(3) {
                    delay(1400)
                    if (!isFinishing && !isDestroyed) {
                        refreshStatus()
                    }
                }
            }
        }
    }

    private fun renderPerm(view: TextView, label: String, ok: Boolean) {
        view.text = if (ok) "✓ $label" else "✗ $label"
        view.setTextColor(ContextCompat.getColor(this, if (ok) R.color.cockpit_mint_text else R.color.cockpit_amber_text))
    }

    private fun recoverAccessibilityFromUi() {
        if (recoverInProgress) return
        if (NavBarAccessibilityService.isRunning) {
            FloatVoiceBallManager.ensureShown(this)
            Toast.makeText(this, "无障碍服务已连接，悬浮球已刷新", Toast.LENGTH_SHORT).show()
            refreshStatus()
            return
        }
        recoverInProgress = true
        btnRecoverAccessibility.isEnabled = false
        btnRecoverAccessibility.text = "正在修复无障碍服务…"
        tvGrantProgress.text = "正在通过本地 ADB 重写无障碍设置、触发系统重新绑定并回读校验，请稍候…"
        FileLogger.i(TAG, "Setup guide accessibility recovery started")

        AccessibilityRecoveryManager.recoverAsync(
            context = this,
            forceToggle = true,
            adbWaitMs = 3_000L
        ) { outcome ->
            recoverInProgress = false
            if (isFinishing || isDestroyed) return@recoverAsync
            btnRecoverAccessibility.isEnabled = true
            btnRecoverAccessibility.text = "一键修复无障碍服务"
            val message = when {
                outcome.success -> "无障碍服务已恢复连接"
                !outcome.adbConnected ->
                    "本地 ADB 未就绪，无法自动修复；请点击“打开无障碍设置”手动确认已开启后返回重试"
                else ->
                    "自动修复未成功（hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}），" +
                        "请点击“打开无障碍设置”重新开关一次本应用的无障碍服务"
            }
            tvGrantProgress.text = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            FileLogger.i(
                TAG,
                "Setup guide accessibility recovery finished action=${outcome.action}" +
                    " adb=${outcome.adbConnected} running=${outcome.runningAfter}" +
                    " hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}" +
                    " failed=${outcome.failedCommands}"
            )
            FloatVoiceBallManager.ensureShown(this)
            refreshStatus()
        }
    }

    private fun startAutoGrant() {
        if (grantInProgress) return
        // 危险运行时权限（定位/录音/存储）不能再走本地 ADB 的 pm grant：
        // Android 13 会因 GID 变化直接杀掉本应用进程，向导被系统移除、初始化半途而废。
        // 改由系统运行时权限弹窗授予（系统不会杀进程），拿到结果后继续跑 ADB 授权。
        val missingRuntime = RuntimePermissionRequests.missing(this)
        if (missingRuntime.isNotEmpty()) {
            grantInProgress = true
            btnAutoGrant.isEnabled = false
            btnAutoGrant.text = "正在申请运行时权限…"
            tvGrantProgress.text = "请在系统弹窗中允许定位/麦克风等权限，允许后会自动继续完成初始化…"
            FileLogger.i(
                TAG,
                "Setup guide requesting runtime permissions before auto-grant count=${missingRuntime.size}"
            )
            ActivityCompat.requestPermissions(
                this,
                missingRuntime.toTypedArray(),
                REQ_RUNTIME_BEFORE_GRANT
            )
            return
        }
        beginAutoGrant()
    }

    private fun beginAutoGrant() {
        if (grantInProgress) return
        grantInProgress = true
        btnAutoGrant.isEnabled = false
        btnAutoGrant.text = "正在自动授权…"
        tvGrantProgress.text = "正在等待本地 ADB 并执行授权命令，请稍候…"
        // 记录“授权进行中”，若进程意外被杀，下一次进入首页/向导会自动续跑
        SetupGuidePrefs.markGrantInterrupted(this)
        val accNeedsForceToggle = NavBarAccessibilityService.isRunning.not() &&
            PermissionAutoGrantManager.isAccessibilityServiceInSettings(this)
        FileLogger.i(TAG, "Setup guide auto-grant started forceToggle=$accNeedsForceToggle")

        PermissionAutoGrantManager.startAutoGrantProcess(
            context = this,
            forceToggle = accNeedsForceToggle,
            callback = object : PermissionAutoGrantManager.Callback {
                override fun onGrantFinished(result: PermissionAutoGrantManager.GrantResult) {
                    SetupGuidePrefs.clearGrantInterrupted(this@SetupGuideActivity)
                    grantInProgress = false
                    if (isFinishing || isDestroyed) return
                    tvGrantProgress.text = buildGrantSummary(result)
                    FileLogger.i(
                        TAG,
                        "Setup guide auto-grant finished adb=${result.adbConnected}" +
                            " acc=${result.accessibilityInSettings}" +
                            " overlay=${result.overlayGranted}" +
                            " secure=${result.writeSecureSettingsGranted}" +
                            " failed=${result.failedCommands}"
                    )
                    refreshStatus()
                }
            },
            forceReapplyAll = true,
            adbWaitAttempts = 10
        )
    }

    private fun buildGrantSummary(result: PermissionAutoGrantManager.GrantResult): String {
        if (!result.adbConnected) {
            return "本地 ADB 未连接，自动授权未执行。请先完成第 1 步，或使用第 3 步手动授权。"
        }
        val notes = mutableListOf<String>()
        if (!result.accessibilityInSettings) {
            notes += "无障碍服务未写入系统设置，请使用第 3 步手动开启。"
        }
        if (!result.overlayGranted) {
            notes += "悬浮窗权限仍未生效，请手动开启。"
        }
        if (!result.writeSecureSettingsGranted) {
            notes += "系统设置权限未授予，沉浸式策略等高级功能将不可用。"
        }
        if (RuntimePermissionRequests.missing(this).isNotEmpty()) {
            notes += "定位/麦克风等运行时权限未授予，语音与定位功能可能不可用，请点击“请求运行时权限”。"
        }
        if (result.failedCommands > 0) {
            notes += "有 ${result.failedCommands} 条命令返回错误，请检查下方权限状态。"
        }
        return if (notes.isEmpty()) {
            "自动授权完成，权限状态已刷新。"
        } else {
            "自动授权已执行：\n" + notes.joinToString("\n")
        }
    }

    private fun requestRuntimePermissions() {
        val needed = RuntimePermissionRequests.missing(this)
        if (needed.isEmpty()) {
            Toast.makeText(this, "运行时权限已全部授予", Toast.LENGTH_SHORT).show()
            return
        }
        ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_RUNTIME_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_RUNTIME_PERMISSIONS -> refreshStatus()
            REQ_RUNTIME_BEFORE_GRANT -> {
                // 无论用户同意还是拒绝，都继续执行本地 ADB 授权（未授予的运行时权限会提示手动补授）
                grantInProgress = false
                if (isFinishing || isDestroyed) return
                val remaining = RuntimePermissionRequests.missing(this)
                FileLogger.i(
                    TAG,
                    "Setup guide runtime permission result remaining=${remaining.size}, continue auto-grant"
                )
                beginAutoGrant()
            }
        }
    }

    companion object {
        private const val TAG = "SetupGuideActivity"
        private const val REQ_RUNTIME_PERMISSIONS = 2001
        private const val REQ_RUNTIME_BEFORE_GRANT = 2002
    }
}
