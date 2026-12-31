package com.hubery.byd.auto.manager

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.FloatVoiceAssistantManager
import com.hubery.byd.auto.voice.VoiceAssistantConfigStore

/**
 * 方向盘原生语音键行为（单击）：
 *  - 原车小迪在前台：单击 = 关闭小迪（模拟框架 STOP 广播），不拉豆包，
 *    避免两个语音助手叠加争抢麦克风；
 *  - 其他情况：单击立即唤起/退出豆包语音（无延迟；双击功能已移除，
 *    原车小迪由唤醒词唤起）。
 *
 * 通过无障碍服务的按键过滤（FLAG_REQUEST_FILTER_KEY_EVENTS）在系统窗口管理器之前吃掉
 * 原车语音键（304/312/327/328/231），因此单击不会再误触原车小迪。
 */
object NativeVoiceKeyManager {
    private const val TAG = "NativeVoiceKey"

    private var triggerState = NativeVoiceKeyPolicy.TriggerState()

    fun reset() {
        triggerState = NativeVoiceKeyPolicy.TriggerState()
    }

    /**
     * @return true 表示该事件已被本模块消费，调用方应返回 true 阻止系统继续分发。
     */
    fun handleKeyEvent(context: Context, event: KeyEvent): Boolean {
        if (!NativeVoiceKeyPolicy.isVoiceKeyCode(event.keyCode)) return false
        if (!VoiceAssistantConfigStore.isNativeVoiceKeyEnabled(context)) return false

        val isFirstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (isFirstDown) {
            val now = SystemClock.elapsedRealtime()
            val result = NativeVoiceKeyPolicy.registerDown(event.keyCode, now, triggerState)
            triggerState = result.state
            if (result.shouldTrigger) {
                val appContext = context.applicationContext
                when {
                    // 原车小迪正在前台：单击 = 关闭小迪（模拟框架 STOP 广播）
                    NativeVoiceSessionTracker.isNativeVoiceForeground -> {
                        FileLogger.i(
                            TAG,
                            "Native voice key keyCode=${event.keyCode} -> stop native voice (foreground)"
                        )
                        NativeVoiceAssistantLauncher.stopNativeVoice(appContext, "single_click")
                    }
                    else -> {
                        FileLogger.i(
                            TAG,
                            "Native voice key keyCode=${event.keyCode} single click -> toggle Doubao voice"
                        )
                        FloatVoiceAssistantManager.toggle(appContext)
                    }
                }
            } else {
                FileLogger.d(TAG, "Ignored paired native voice key keyCode=${event.keyCode}")
            }
        }
        // 无论是否触发，语音键的所有事件都要吞掉，避免单击误触原车语音。
        return true
    }
}
