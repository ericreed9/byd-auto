package com.hubery.byd.auto.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.sdk.BYDAutoBodyworkDevice
import com.hubery.byd.auto.sdk.BYDAutoDoorLockDevice
import com.hubery.byd.auto.sdk.BYDAutoSettingDevice
import com.hubery.byd.auto.util.FileLogger

class BYDCoreService : Service() {
    override fun onCreate() {
        super.onCreate()
        isRunning = true
        FileLogger.i(TAG, "Core service created")
        
        startForegroundService()

        acDevice = BYDAutoAcDevice(this)
        bodyworkDevice = BYDAutoBodyworkDevice(this)
        doorLockDevice = BYDAutoDoorLockDevice(this)
        settingDevice = BYDAutoSettingDevice(this)
        FileLogger.i(
            TAG,
            "Vehicle SDK wrappers created ac=${acDevice != null}" +
                " bodywork=${bodyworkDevice != null}" +
                " door=${doorLockDevice != null} setting=${settingDevice != null}"
        )
        
        // 启动时自动强制系统横屏（遵循用户开关配置）
        com.hubery.byd.auto.manager.RotationManager.ensureApplied(this)
        
        // 初始化按键映射管理器
        com.hubery.byd.auto.manager.KeyBindingManager.init(this)
        // 默认把方向盘右侧滚轮按下键（293，原静音键）作为透明底盘切换快捷键
        com.hubery.byd.auto.manager.PanoramaKeyManager.ensureDefaultShortcut(this)

        // 启动 Guardian 守护进程，负责持续监控和 ADB 强杀复活闭环
        BYDGuardianService.start(this)
        
        // 触发一次性启动流程 (GuardianService 将负责无障碍服务兜底)
        com.hubery.byd.auto.voice.FloatVoiceBallManager.ensureShown(this)
        // 开机/重启后系统窗口可能尚未完全就绪，延迟再确保一次悬浮球显示
        mainHandler.postDelayed(ballEnsureRunnable, BALL_ENSURE_RETRY_DELAY_MS)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ballEnsureRunnable = Runnable {
        if (isRunning) {
            com.hubery.byd.auto.voice.FloatVoiceBallManager.ensureShown(applicationContext)
        }
    }

    private fun startForegroundService() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channelId = "byd_core_channel"
                val channelName = "Hubery 核心服务"
                val channel = android.app.NotificationChannel(channelId, channelName, android.app.NotificationManager.IMPORTANCE_MIN)
                channel.description = "保持车机无障碍服务和底层通讯不被系统杀掉"
                val manager = getSystemService(android.app.NotificationManager::class.java)
                manager?.createNotificationChannel(channel)

                val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
                    .setContentTitle("Hubery 车机助手")
                    .setContentText("核心保活服务正在运行...")
                    .setSmallIcon(com.hubery.byd.auto.R.drawable.ic_launcher)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
                    .build()

                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    startForeground(1111, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(1111, notification)
                }
                FileLogger.i(TAG, "Foreground service started successfully")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to start foreground service", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isRunning) {
            com.hubery.byd.auto.voice.FloatVoiceBallManager.ensureShown(applicationContext)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        FileLogger.w(TAG, "Core task removed; scheduling restart")
        ServiceRestartScheduler.scheduleRestart(applicationContext)
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacks(ballEnsureRunnable)
        FileLogger.i(TAG, "Core service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    companion object {
        private const val TAG = "BYDCoreService"
        private const val BALL_ENSURE_RETRY_DELAY_MS = 3_000L

        fun start(context: android.content.Context) {
            try {
                val appContext = context.applicationContext
                val intent = Intent(appContext, BYDCoreService::class.java)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed to start BYDCoreService", e)
            }
        }
        @Volatile
        @JvmField
        var isRunning = false
        @JvmField
        var acDevice: BYDAutoAcDevice? = null
        @JvmField
        var bodyworkDevice: BYDAutoBodyworkDevice? = null
        @JvmField
        var doorLockDevice: BYDAutoDoorLockDevice? = null
        @JvmField
        var settingDevice: BYDAutoSettingDevice? = null
    }
}
