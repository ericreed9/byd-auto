package com.hubery.byd.auto.manager

import android.view.accessibility.AccessibilityEvent
import com.hubery.byd.auto.util.FileLogger

/**
 * 跟踪原车小迪（com.byd.autovoice）语音是否处于前台。
 *
 * 依据两类信号：
 *  1. 无障碍 TYPE_WINDOW_STATE_CHANGED：小迪窗口出现 → 前台；其他窗口接管前台 → 退出；
 *  2. WakeMonitor 收到的车机语音广播：START → 前台；STOP → 退出。
 *
 * 用于语音键策略：小迪在前台时单击不应再拉起豆包（避免两个语音助手叠加争抢麦克风），
 * 而是转发为框架 STOP 广播关闭小迪。
 */
object NativeVoiceSessionTracker {
    private const val TAG = "NativeVoiceSession"

    /** 真车原车语音包名（反编译 BydAutoVoice.apk 确认）。 */
    const val NATIVE_VOICE_PACKAGE = "com.byd.autovoice"

    @Volatile
    private var foreground = false

    /**
     * 优先实时查询无障碍活动窗口（权威）；查不到时回退事件驱动状态。
     * 实时查询的原因：小迪 UI 关闭时系统未必产生新的 TYPE_WINDOW_STATE_CHANGED，
     * 纯事件状态可能残留 true，导致后续单击误发 STOP 而不拉豆包。
     */
    val isNativeVoiceForeground: Boolean
        get() {
            val service = com.hubery.byd.auto.service.NavBarAccessibilityService.instance
            if (service != null) {
                val windows = try {
                    service.windows
                } catch (e: Exception) {
                    FileLogger.w(TAG, "Live window query failed, fallback to event state: ${e.message}")
                    null
                }
                // 窗口列表非空才有裁决意义：空列表说明拿不到窗口内容，回退事件状态
                if (!windows.isNullOrEmpty()) {
                    val live = windows.any { it.root?.packageName?.toString() == NATIVE_VOICE_PACKAGE }
                    if (live != foreground) {
                        foreground = live
                    }
                    return live
                }
            }
            return foreground
        }

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString().orEmpty()
        val next = NativeVoiceSessionState.apply(foreground, pkg)
        if (next != foreground) {
            foreground = next
            FileLogger.i(TAG, "Native voice foreground=$next windowPkg=$pkg")
        }
    }

    /** WakeMonitor 收到语音 START/STOP 广播时同步状态。 */
    fun onVoiceBroadcast(action: String?) {
        val next = NativeVoiceSessionState.applyToBroadcast(foreground, action)
        if (next != foreground) {
            foreground = next
            FileLogger.i(TAG, "Native voice foreground=$next broadcast=$action")
        }
    }

    fun reset() {
        foreground = false
    }
}

/** 纯函数状态机，便于单元测试。 */
object NativeVoiceSessionState {
    fun apply(current: Boolean, windowPackage: String?): Boolean = when {
        windowPackage == NativeVoiceSessionTracker.NATIVE_VOICE_PACKAGE -> true
        windowPackage.isNullOrEmpty() -> current
        else -> false
    }

    fun applyToBroadcast(current: Boolean, action: String?): Boolean = when {
        action == NativeVoiceAssistantLauncher.ACTION_FRAMEWORK_VOICE_START ||
            action == "com.notifyservice.START_AUTO_VOICE_ACTION" -> true
        action == NativeVoiceAssistantLauncher.ACTION_FRAMEWORK_VOICE_STOP -> false
        else -> current
    }
}
