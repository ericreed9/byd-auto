package com.hubery.byd.auto.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.adb.LocalAdbClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自动提权管理器。
 *
 * 核心原则：
 * 1. 绝不清除/toggle 已有的 enabled_accessibility_services，只做"补充"（forceToggle 除外）
 * 2. 防止并发
 * 3. 提权完成后通过回调通知调用方，并返回真实生效状态而不是假设命令成功
 */
object PermissionAutoGrantManager {
    private const val TAG = "PermissionAutoGrantManager"
    private const val ACCESSIBILITY_SERVICE_LONG = AccessibilityRecoveryPolicy.SERVICE_LONG
    private const val PACKAGE_NAME = AccessibilityRecoveryPolicy.PACKAGE_NAME
    private const val DEFAULT_ADB_WAIT_ATTEMPTS = 30
    private const val ADB_WAIT_INTERVAL_MS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val backgroundHardened = AtomicBoolean(false)
    private val pendingCallbacks = mutableListOf<Callback>()

    data class GrantResult(
        val adbConnected: Boolean,
        val accessibilityInSettings: Boolean,
        val writeSecureSettingsGranted: Boolean,
        val overlayGranted: Boolean,
        val unknownInstallGranted: Boolean,
        val failedCommands: Int
    ) {
        val allApplied: Boolean
            get() = adbConnected &&
                accessibilityInSettings &&
                writeSecureSettingsGranted &&
                overlayGranted &&
                unknownInstallGranted &&
                failedCommands == 0
    }

    interface Callback {
        fun onGrantFinished(result: GrantResult)
    }

    /**
     * 启动自动提权流程。
     * @param context Context
     * @param forceToggle 如果服务已经在设置里但无法绑定，设为 true 会强制"清除再写入"来重启服务
     * @param callback 可选回调，在提权完成后主线程通知
     * @param forceReapplyAll 为 true 时强制重新执行全部 AppOps 与 Doze 白名单命令
     * @param adbWaitAttempts 等待本地 ADB 就绪的秒数，首次安装向导/守护服务可按场景缩短
     */
    @JvmStatic
    @JvmOverloads
    fun startAutoGrantProcess(
        context: Context,
        forceToggle: Boolean = false,
        callback: Callback? = null,
        forceReapplyAll: Boolean = false,
        adbWaitAttempts: Int = DEFAULT_ADB_WAIT_ATTEMPTS
    ) {
        if (!running.compareAndSet(false, true)) {
            FileLogger.i(TAG, "Auto-grant already in progress, queueing callback.")
            if (callback != null) {
                synchronized(pendingCallbacks) {
                    pendingCallbacks.add(callback)
                }
            }
            return
        }

        val appContext = context.applicationContext
        val waitAttempts = adbWaitAttempts.coerceAtLeast(1)

        scope.launch {
            var result: GrantResult? = null
            try {
                FileLogger.i(TAG, "Starting ADB auto-grant process...")
                val adbCmd = LocalAdbClient.getInstance(appContext)

                var connected = false
                for (i in 0 until waitAttempts) {
                    if (adbCmd.generateConnection()) {
                        connected = true
                        break
                    }
                    FileLogger.d(TAG, "ADB not ready, waiting... (${i + 1}/$waitAttempts)")
                    Thread.sleep(ADB_WAIT_INTERVAL_MS)
                }

                if (!connected) {
                    FileLogger.e(TAG, "Failed to connect to local ADB server after ${waitAttempts}s.")
                    result = buildResult(appContext, adbConnected = false, failedCommands = 0)
                    return@launch
                }

                var failedCommands = 0

                // 1. 先完成初始化真正依赖的步骤：悬浮窗/未知来源/后台保活 AppOps 与 Doze 白名单。
                //    这些命令走 appops/dumpsys，不会改变本应用进程的 GID，不会被系统杀进程。
                val unknownInstallBefore = isUnknownInstallReady(appContext)
                val shouldApplyHardening = forceReapplyAll ||
                    !Settings.canDrawOverlays(appContext) ||
                    !unknownInstallBefore ||
                    !backgroundHardened.get()
                if (shouldApplyHardening) {
                    val opsCommands = PermissionAutoGrantShell.buildAppOpsAndWhitelistCommands(
                        PACKAGE_NAME,
                        Build.VERSION.SDK_INT
                    )
                    for (command in opsCommands) {
                        failedCommands += runCommand(adbCmd, command, "hardening")
                    }
                    backgroundHardened.set(true)
                    RotationManager.ensureApplied(appContext)
                    com.hubery.byd.auto.voice.FloatVoiceBallManager.ensureShown(appContext)
                } else {
                    FileLogger.d(TAG, "AppOps and background whitelist already applied")
                }

                // 2. 确保无障碍服务在设置里；已运行且不要求 forceToggle 时不打扰它
                if (NavBarAccessibilityService.isRunning && !forceToggle) {
                    FileLogger.i(TAG, "Accessibility service already running, skip settings writes")
                } else {
                    var currentServices = Settings.Secure.getString(
                        appContext.contentResolver,
                        "enabled_accessibility_services"
                    ) ?: ""
                    var serviceInSettingsStatus = AccessibilityRecoveryPolicy.containsService(currentServices)

                    if (forceToggle) {
                        FileLogger.i(TAG, "Force toggle requested, cleaning our service from settings first")
                        val cleanServices = AccessibilityRecoveryPolicy.removeService(currentServices)
                        val cleanCommand = AccessibilityRecoveryPolicy.commandPutServices(cleanServices)
                        failedCommands += runCommand(adbCmd, cleanCommand, "force-toggle clean")
                        Thread.sleep(500)
                        currentServices = Settings.Secure.getString(
                            appContext.contentResolver,
                            "enabled_accessibility_services"
                        ) ?: ""
                        serviceInSettingsStatus = AccessibilityRecoveryPolicy.containsService(currentServices)
                    }

                    if (!serviceInSettingsStatus) {
                        val servicesToSet = AccessibilityRecoveryPolicy.appendService(currentServices)
                        failedCommands += runCommand(
                            adbCmd,
                            AccessibilityRecoveryPolicy.commandPutServices(servicesToSet),
                            "accessibility add"
                        )
                        failedCommands += runCommand(
                            adbCmd,
                            AccessibilityRecoveryPolicy.commandDisableAccessibility(),
                            "accessibility disable"
                        )
                        Thread.sleep(200)
                        failedCommands += runCommand(
                            adbCmd,
                            AccessibilityRecoveryPolicy.commandEnableAccessibility(),
                            "accessibility enable"
                        )
                        FileLogger.i(TAG, "Service added/re-added to settings")
                    } else {
                        // 已在设置里且不需要 forceToggle，确保 accessibility_enabled=1 即可
                        failedCommands += runCommand(
                            adbCmd,
                            AccessibilityRecoveryPolicy.commandDisableAccessibility(),
                            "accessibility disable"
                        )
                        Thread.sleep(200)
                        failedCommands += runCommand(
                            adbCmd,
                            AccessibilityRecoveryPolicy.commandEnableAccessibility(),
                            "accessibility enable"
                        )
                        FileLogger.i(TAG, "Service already in settings, ensured accessibility_enabled=1")
                    }
                }

                // 3. 最后才做静默 pm grant：仅限不改变 GID、不会触发系统杀进程的权限。
                //    危险运行时权限由界面通过系统运行时权限弹窗授予，避免 "permission grant
                //    or revoke changed gids" 杀进程把向导/初始化流程腰斩。
                val silentGrants = PermissionAutoGrantShell.buildSilentGrantEntries(
                    PACKAGE_NAME,
                    Build.VERSION.SDK_INT
                )
                for ((permission, command) in silentGrants) {
                    if (forceReapplyAll ||
                        appContext.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
                    ) {
                        failedCommands += runCommand(adbCmd, command, "grant [$permission]")
                    }
                }

                // 关键：以回读到的真实结果为准，而不是假设命令成功。
                result = buildResult(appContext, adbConnected = true, failedCommands = failedCommands)
                if (!result.accessibilityInSettings) {
                    FileLogger.e(
                        TAG,
                        "Accessibility service NOT present after grant, actual=" +
                            Settings.Secure.getString(
                                appContext.contentResolver,
                                "enabled_accessibility_services"
                            ).orEmpty()
                    )
                } else {
                    FileLogger.i(TAG, "Accessibility service verified in settings")
                }
                FileLogger.i(
                    TAG,
                    "Auto-grant completed. secure=${result.writeSecureSettingsGranted}" +
                        " overlay=${result.overlayGranted}" +
                        " install=${result.unknownInstallGranted}" +
                        " failedCommands=${result.failedCommands}"
                )
            } catch (e: Exception) {
                FileLogger.e(TAG, "Error in auto-grant", e)
                result = buildResult(appContext, adbConnected = false, failedCommands = 0)
            } finally {
                running.set(false)
                val finalResult = result ?: buildResult(appContext, adbConnected = false, failedCommands = 0)
                val callbacks = mutableListOf<Callback>()
                if (callback != null) {
                    callbacks += callback
                }
                synchronized(pendingCallbacks) {
                    callbacks += pendingCallbacks
                    pendingCallbacks.clear()
                }
                if (callbacks.isNotEmpty()) {
                    Handler(Looper.getMainLooper()).post {
                        callbacks.forEach { it.onGrantFinished(finalResult) }
                    }
                }
            }
        }
    }

    private fun runCommand(adbCmd: LocalAdbClient, command: String, label: String): Int {
        val output = adbCmd.exec(command)
        val failed = PermissionAutoGrantShell.isCommandOutputFailure(output)
        FileLogger.i(
            TAG,
            "Executed [$label] -> ${output?.trim().orEmpty()}"
        )
        return if (failed) 1 else 0
    }

    private fun buildResult(
        context: Context,
        adbConnected: Boolean,
        failedCommands: Int
    ): GrantResult {
        val appContext = context.applicationContext
        return GrantResult(
            adbConnected = adbConnected,
            accessibilityInSettings = isAccessibilityServiceInSettings(appContext),
            writeSecureSettingsGranted = appContext.checkSelfPermission(
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED,
            overlayGranted = Settings.canDrawOverlays(appContext),
            unknownInstallGranted = isUnknownInstallReady(appContext),
            failedCommands = failedCommands
        )
    }

    private fun isUnknownInstallReady(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun isAccessibilityServiceInSettings(context: Context): Boolean {
        return try {
            val services = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            AccessibilityRecoveryPolicy.containsService(services)
        } catch (e: Exception) {
            false
        }
    }
}
