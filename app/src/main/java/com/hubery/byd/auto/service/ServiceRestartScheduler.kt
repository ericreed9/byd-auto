package com.hubery.byd.auto.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.hubery.byd.auto.receiver.CoreBootReceiver
import com.hubery.byd.auto.util.FileLogger

/**
 * 进程/任务被系统或用户清理后，通过 AlarmManager 延迟触发广播重新拉起核心服务与守护服务。
 * 使用 setAndAllowWhileIdle（无需精确闹钟权限），兼容 minSdk 26。
 */
internal object ServiceRestartScheduler {
    private const val TAG = "ServiceRestartScheduler"
    const val ACTION_RESTART_CORE = "com.hubery.byd.auto.action.RESTART_CORE"
    private const val REQUEST_CODE_RESTART = 9001
    private const val DEFAULT_DELAY_MS = 1_500L

    fun scheduleRestart(context: Context, delayMs: Long = DEFAULT_DELAY_MS) {
        val appContext = context.applicationContext
        try {
            val intent = Intent(appContext, CoreBootReceiver::class.java).setAction(ACTION_RESTART_CORE)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(appContext, REQUEST_CODE_RESTART, intent, flags)
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (alarmManager == null) {
                FileLogger.w(TAG, "AlarmManager unavailable; cannot schedule restart")
                return
            }
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs.coerceAtLeast(0L),
                pendingIntent
            )
            FileLogger.i(TAG, "Scheduled core/guardian restart in ${delayMs}ms")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to schedule restart", e)
            try {
                BYDCoreService.start(appContext)
                BYDGuardianService.start(appContext)
            } catch (fallbackError: Exception) {
                FileLogger.e(TAG, "Fallback immediate restart failed", fallbackError)
            }
        }
    }
}
