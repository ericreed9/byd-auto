package com.hubery.byd.auto.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.service.BYDGuardianService
import com.hubery.byd.auto.service.ServiceRestartScheduler
import com.hubery.byd.auto.util.FileLogger

class CoreBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == null) return
        if (action !in ALLOWED_ACTIONS) {
            FileLogger.w(TAG, "Ignored unexpected action=$action")
            return
        }
        // 自定义重启广播只允许本应用发出，避免三方应用伪造广播拉起前台服务
        if (action == ServiceRestartScheduler.ACTION_RESTART_CORE &&
            intent.`package` != context.packageName
        ) {
            FileLogger.w(TAG, "Ignored foreign restart broadcast from=${intent.`package`}")
            return
        }
        Log.d(TAG, "Received intent: $action")
        try {
            // 1. 初始化日志
            FileLogger.init(context)
            val isRestartAlarm = action == ServiceRestartScheduler.ACTION_RESTART_CORE
            FileLogger.i(
                TAG,
                if (isRestartAlarm) {
                    "Restart alarm received. Relaunching core and guardian services!"
                } else {
                    "Boot received ($action). Launching BYDCoreService as Foreground Service immediately!"
                }
            )

            // 2. 在 Android 8.0+ 的限制下，广播接收器必须在收到开机广播后立刻拉起前台服务，
            // 否则系统会迅速判定为闲置进程并进行查杀。
            // 无障碍恢复、悬浮球重建与 ADB 等待逻辑由 BYDCoreService + BYDGuardianService 接管。
            startForegroundServiceSafely(context, Intent(context, BYDCoreService::class.java))
            // 同时确保守护服务被拉起：即使 BYDCoreService 创建过程异常也能继续自愈
            startForegroundServiceSafely(context, Intent(context, BYDGuardianService::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "Error during boot initialization", e)
            FileLogger.e(TAG, "Error during boot initialization for action=$action", e)
        }
    }

    private fun startForegroundServiceSafely(context: Context, intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            // Android 12+ 后台启动前台服务受限时记录并忽略，由下一次广播/闹钟重试
            Log.e(TAG, "Failed to start ${intent.component?.className}", e)
            FileLogger.e(TAG, "Failed to start ${intent.component?.className}", e)
        }
    }

    companion object {
        private const val TAG = "CoreBootReceiver"
        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ServiceRestartScheduler.ACTION_RESTART_CORE
        )
    }
}
