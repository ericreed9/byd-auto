package com.hubery.byd.auto.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.hubery.byd.auto.manager.FloatAcWindowManager
import com.hubery.byd.auto.manager.FloatMinimalAcWindowManager
import com.hubery.byd.auto.manager.PanoramaKeyManager
import com.hubery.byd.auto.util.FileLogger

class NavBarAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERFORM_BACK -> {
                    FileLogger.i(TAG, "Executing GLOBAL_ACTION_BACK")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                ACTION_PERFORM_HOME -> {
                    FileLogger.i(TAG, "Executing GLOBAL_ACTION_HOME")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
                ACTION_PERFORM_RECENTS -> {
                    FileLogger.i(TAG, "Executing GLOBAL_ACTION_RECENTS")
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
                ACTION_PERFORM_SPLIT_SCREEN -> {
                    FileLogger.i(TAG, "Executing GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN")
                    performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                }
                ACTION_PERFORM_LOCK_SCREEN -> {
                    FileLogger.i(TAG, "Executing ACTION_PERFORM_LOCK_SCREEN")
                    com.hubery.byd.auto.manager.LockScreenManager.performLockScreen(context)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        FileLogger.i(TAG, ">>> onServiceConnected <<<")

        serviceInfo?.let { info ->
            if ((info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) == 0) {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                serviceInfo = info
            }
            FileLogger.i(TAG, "Accessibility key filter flags=${info.flags}")
        }

        val filter = IntentFilter().apply {
            addAction(ACTION_PERFORM_BACK)
            addAction(ACTION_PERFORM_HOME)
            addAction(ACTION_PERFORM_RECENTS)
            addAction(ACTION_PERFORM_SPLIT_SCREEN)
            addAction(ACTION_PERFORM_LOCK_SCREEN)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            actionReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        isRunning = true
        com.hubery.byd.auto.manager.NativeVoiceKeyManager.reset()
        com.hubery.byd.auto.manager.NativeVoiceSessionTracker.reset()
        // 记录车机语音启动/停止广播（语音键、界面按钮、唤醒词恢复的路径诊断）
        com.hubery.byd.auto.manager.NativeVoiceAssistantLauncher.registerWakeMonitor(this)
        com.hubery.byd.auto.manager.RotationManager.onAccessibilityServiceConnected(this)
        PanoramaKeyManager.onServiceConnected(this)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // 记录方向盘设备按键原始事件（含 repeat，频率低），便于真车排查长按等按键时序。
        if (com.hubery.byd.auto.manager.KeyDeviceClassifier.isDirectionDevice(event.device?.name)) {
            FileLogger.i(
                TAG,
                "Steering key event keyCode=${event.keyCode} action=${event.action}" +
                    " eventTime=${event.eventTime} downTime=${event.downTime}" +
                    " repeat=${event.repeatCount} flags=${event.flags} isLongPress=${event.isLongPress}"
            )
        }
        if (FloatMinimalAcWindowManager.isShowing || FloatAcWindowManager.isShowing) {
            FileLogger.d(
                TAG,
                "AC panel key event device=${event.device?.name} keyCode=${event.keyCode}" +
                    " action=${event.action} repeat=${event.repeatCount}"
            )
        }
        // 方向盘原生语音键可改为唤起/退出豆包语音；开启时在系统处理前吃掉语音键事件。
        if (com.hubery.byd.auto.manager.NativeVoiceKeyManager.handleKeyEvent(this, event)) {
            return true
        }
        // 空调浮窗显示期间优先响应温度/风量按键；关闭后回到 360 全景与自定义按键映射。
        if (FloatMinimalAcWindowManager.handleDirectionalKeyEvent(event)) {
            return true
        }
        if (FloatAcWindowManager.handleDirectionalKeyEvent(event)) {
            return true
        }
        // 360 全景显示时，方向盘方向键优先交给全景应用控制视角；
        // 已绑定的方向盘按键和全景退出后的按键继续走下面的原有映射。
        if (PanoramaKeyManager.handleKeyEvent(this, event)) {
            return true
        }
        if (com.hubery.byd.auto.manager.KeyBindingManager.onKeyEvent(event)) {
            return true
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        PanoramaKeyManager.onAccessibilityEvent(event)
        com.hubery.byd.auto.manager.NativeVoiceSessionTracker.onAccessibilityEvent(event)
    }

    override fun onInterrupt() {
        FileLogger.i(TAG, "onInterrupt called")
        dismissAcOverlays()
        isRunning = false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        FileLogger.i(TAG, "onUnbind called")
        try {
            unregisterReceiver(actionReceiver)
        } catch (_: Exception) {}
        dismissAcOverlays()
        isRunning = false
        if (instance == this) {
            instance = null
        }
        // 返回 false：若系统重新绑定会走完整 onDestroy/onServiceConnected 生命周期，
        // 避免 onRebind 时 receiver 与 Panorama/Rotation 监听未重新注册。
        return super.onUnbind(intent)
    }

    override fun onRebind(intent: Intent?) {
        FileLogger.i(TAG, "onRebind called")
        super.onRebind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        FileLogger.i(TAG, "onDestroy called")
        try {
            unregisterReceiver(actionReceiver)
        } catch (_: Exception) {}
        PanoramaKeyManager.onServiceDestroyed()
        com.hubery.byd.auto.manager.RotationManager.onAccessibilityServiceDestroyed(this)
        dismissAcOverlays()
        isRunning = false
        if (instance == this) {
            instance = null
        }
    }

    /**
     * 无障碍服务被系统停用/中断时，按键已无法继续响应，主动收起空调悬浮窗，
     * 避免悬浮窗因为失去按键通道而滞留。
     */
    private fun dismissAcOverlays() {
        runCatching { FloatMinimalAcWindowManager.hide() }
            .onFailure { FileLogger.w(TAG, "Failed to hide minimal AC panel: ${it.message}") }
        runCatching { FloatAcWindowManager.hide() }
            .onFailure { FileLogger.w(TAG, "Failed to hide full AC panel: ${it.message}") }
    }

    companion object {
        private const val TAG = "NavBarService"
        const val ACTION_PERFORM_BACK = "com.hubery.byd.auto.ACTION_PERFORM_BACK"
        const val ACTION_PERFORM_HOME = "com.hubery.byd.auto.ACTION_PERFORM_HOME"
        const val ACTION_PERFORM_RECENTS = "com.hubery.byd.auto.ACTION_PERFORM_RECENTS"
        const val ACTION_PERFORM_SPLIT_SCREEN = "com.hubery.byd.auto.ACTION_PERFORM_SPLIT_SCREEN"
        const val ACTION_PERFORM_LOCK_SCREEN = "com.hubery.byd.auto.ACTION_PERFORM_LOCK_SCREEN"

        @Volatile
        var isRunning = false

        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile
        var instance: NavBarAccessibilityService? = null
    }
}
