package com.hubery.byd.auto.ui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AccessibilityRecoveryPolicy
import com.hubery.byd.auto.manager.AccessibilitySelfTestStore
import com.hubery.byd.auto.manager.KeyBindingManager
import com.hubery.byd.auto.manager.RuntimePermissionRequests
import com.hubery.byd.auto.manager.SetupGuidePrefs
import com.hubery.byd.auto.manager.SetupStatusChecker
import com.hubery.byd.auto.sdk.BYDReflectUtil
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.FloatVoiceBallManager

/**
 * 应用启动期的一次性初始化与自愈流程（原「驾驶舱总览」首页逻辑）。
 * 总览页删除后由当前入口页（语音助手）在 onCreate 中触发，
 * 进程级只执行一次，切换 tab 重建入口页时不会重复弹窗或重复自愈。
 */
object AppStartupController {
    private const val TAG = "AppStartupController"
    private const val REQ_PERMISSIONS = 1001
    private const val ACCESSIBILITY_AUTO_RECOVER_DELAY_MS = 900L
    private const val PERMISSION_REQUEST_DELAY_MS = 2500L
    private const val SELF_TEST_POLL_MS = 500L
    private const val SELF_TEST_OBSERVE_MS = 25_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var startupDone = false

    fun onAppOpened(activity: AppCompatActivity) {
        FileLogger.init(activity)
        KeyBindingManager.init(activity)
        activity.startService(Intent(activity, BYDCoreService::class.java))
        if (startupDone) return
        startupDone = true

        val appContext = activity.applicationContext
        val autoShowGuide = maybeAutoShowSetupGuide(activity)
        val carEnvironment = isBydCarEnvironment()
        if (carEnvironment) {
            // 车机环境下优先等待本地 ADB 完成静默授权，再检查是否仍有缺失权限需要弹窗兜底
            if (!autoShowGuide) {
                mainHandler.postDelayed({
                    if (activity.isFinishing || activity.isDestroyed) return@postDelayed
                    requestAllRuntimePermissions(activity)
                }, PERMISSION_REQUEST_DELAY_MS)
            }
        } else if (!autoShowGuide) {
            requestAllRuntimePermissions(activity)
        }

        // 用户打开应用时：确保悬浮球显示；若无障碍未运行则主动尝试修复
        mainHandler.postDelayed({
            FloatVoiceBallManager.ensureShown(appContext)
            val canSelfHeal = BYDReflectUtil.hasBydSdk() || BYDReflectUtil.isWaydroidEnv()
            val withinBootGrace = AccessibilityRecoveryPolicy.shouldDeferAfterBoot(
                SystemClock.elapsedRealtime()
            )
            if (canSelfHeal && !NavBarAccessibilityService.isRunning && !withinBootGrace) {
                startAccessibilityRecovery(activity, auto = true)
            } else if (canSelfHeal && withinBootGrace && !NavBarAccessibilityService.isRunning) {
                FileLogger.i(
                    TAG,
                    "Accessibility auto-recovery deferred during boot bind grace period"
                )
            }
            maybeReportAccessibilitySelfTest(activity)
        }, ACCESSIBILITY_AUTO_RECOVER_DELAY_MS)

        UpdatePromptController.scheduleStartupCheck(activity)
    }

    /**
     * 无障碍胶囊点击/自动修复入口。返回 false 表示当前无需修复。
     * 供入口页与系统页复用；修复结果通过 Toast 提示。
     */
    fun tryAccessibilityRecovery(activity: Activity): Boolean {
        if (NavBarAccessibilityService.isRunning) {
            FloatVoiceBallManager.ensureShown(activity)
            return false
        }
        startAccessibilityRecovery(activity, auto = false)
        return true
    }

    private fun startAccessibilityRecovery(activity: Activity, auto: Boolean) {
        if (NavBarAccessibilityService.isRunning) return
        val appContext = activity.applicationContext
        FileLogger.i(TAG, "Accessibility recovery triggered auto=$auto")
        showToast(
            appContext,
            if (auto) "检测到无障碍服务未连接，正在尝试自动恢复…" else "正在尝试恢复无障碍服务…"
        )

        AccessibilityRecoveryManager.recoverAsync(
            context = appContext,
            forceToggle = true,
            adbWaitMs = 3_000L
        ) { outcome ->
            FloatVoiceBallManager.ensureShown(appContext)
            FileLogger.i(
                TAG,
                "Accessibility recovery finished action=${outcome.action}" +
                    " adb=${outcome.adbConnected} running=${outcome.runningAfter}" +
                    " hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}"
            )
            if (outcome.success) {
                showToast(appContext, "无障碍服务已恢复连接")
            } else {
                val reason = when {
                    !outcome.adbConnected -> "本地 ADB 未就绪，无法自动修复"
                    !outcome.hasServiceAfter -> "无障碍服务未能写入系统设置"
                    else -> "系统尚未重新绑定无障碍服务"
                }
                if (auto) {
                    showToast(
                        appContext,
                        "无障碍服务未连接（$reason）；可在「系统与更新」页点击无障碍胶囊重试"
                    )
                } else {
                    showToast(
                        appContext,
                        "无障碍服务自动修复未成功（$reason），已打开引导页"
                    )
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            activity.startActivity(
                                Intent(activity, SetupGuideActivity::class.java)
                            )
                        }
                    }
                }
            }
        }
    }

    private fun showToast(context: android.content.Context, message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    /**
     * 首次启动或升级后首次打开时，如果核心授权还没完成，自动进入初始化向导。
     * 只自动弹一次，之后由系统页横幅持续提醒；
     * 例外：上次自动授权被中断（进程被杀/系统移除向导）时，无论是否弹过都重新拉起向导续跑。
     */
    private fun maybeAutoShowSetupGuide(activity: Activity): Boolean {
        val interrupted = SetupGuidePrefs.isGrantInterrupted(activity)
        if (SetupGuidePrefs.isAutoShown(activity) && !interrupted) return false
        SetupGuidePrefs.markAutoShown(activity)
        val status = SetupStatusChecker.captureLocal(activity)
        if (status.coreReady) {
            if (interrupted) SetupGuidePrefs.clearGrantInterrupted(activity)
            return false
        }
        FileLogger.i(TAG, "Core setup incomplete, opening setup guide interrupted=$interrupted")
        activity.startActivity(Intent(activity, SetupGuideActivity::class.java))
        return true
    }

    fun isBydCarEnvironment(): Boolean {
        val identity = listOf(Build.MANUFACTURER, Build.BRAND, Build.MODEL)
            .joinToString(" ")
        return identity.contains("byd", ignoreCase = true)
    }

    private fun requestAllRuntimePermissions(activity: Activity) {
        val needed = RuntimePermissionRequests.missing(activity)
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    /**
     * 若本次启动来自「无障碍自愈自测」，观察服务是否自动重新绑定并在界面弹出明确结论。
     */
    private fun maybeReportAccessibilitySelfTest(activity: Activity) {
        val appContext = activity.applicationContext
        if (!AccessibilitySelfTestStore.consumePending(appContext)) return
        FileLogger.i(TAG, "Accessibility self-test pending detected, observing auto-recovery")
        val deadline = System.currentTimeMillis() + SELF_TEST_OBSERVE_MS
        val observer = object : Runnable {
            override fun run() {
                if (activity.isFinishing || activity.isDestroyed) return
                if (NavBarAccessibilityService.isRunning) {
                    showAccessibilitySelfTestResult(activity, recovered = true)
                } else if (System.currentTimeMillis() >= deadline) {
                    showAccessibilitySelfTestResult(activity, recovered = false)
                } else {
                    mainHandler.postDelayed(this, SELF_TEST_POLL_MS)
                }
            }
        }
        mainHandler.postDelayed(observer, SELF_TEST_POLL_MS)
    }

    private fun showAccessibilitySelfTestResult(activity: Activity, recovered: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        FileLogger.i(TAG, "Accessibility self-test result: recovered=$recovered")
        val title = if (recovered) "无障碍自愈自测通过" else "无障碍自愈自测未通过"
        val message = if (recovered) {
            "模拟应用被强制停止后，无障碍服务已自动重新绑定连接，悬浮球与语音按钮恢复正常。说明锁车后被杀可自动恢复。"
        } else {
            "强制重启后 ${SELF_TEST_OBSERVE_MS / 1000} 秒内无障碍服务未能自动重连。请点「上传诊断日志」，" +
                "或到应用详情强制关闭再打开测试是否为系统绑定僵死。"
        }
        MaterialAlertDialogBuilder(activity, com.hubery.byd.auto.R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
