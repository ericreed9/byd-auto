package com.hubery.byd.auto.manager

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.DoubaoVoiceEngineManager
import com.hubery.byd.auto.voice.FloatVoiceAssistantManager
import com.hubery.byd.auto.voice.VoiceAssistantConfigStore

/**
 * 把方向盘原生语音键改为唤起/退出豆包语音：
 * 按一下唤起，再按一下退出并停止收音。
 *
 * 通过无障碍服务的按键过滤（FLAG_REQUEST_FILTER_KEY_EVENTS）在系统窗口管理器之前吃掉
 * 原车语音键（304/312/327/328/231），因此原车小迪不会再被触发。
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
                val wasActive = FloatVoiceAssistantManager.isShowing ||
                    DoubaoVoiceEngineManager.isSessionActive()
                FileLogger.i(
                    TAG,
                    "Native voice key keyCode=${event.keyCode} -> " +
                        (if (wasActive) "exit Doubao voice" else "open Doubao voice")
                )
                FloatVoiceAssistantManager.toggle(context.applicationContext)
            } else {
                FileLogger.d(TAG, "Ignored paired native voice key keyCode=${event.keyCode}")
            }
        }
        // 无论是否触发，语音键的所有事件都要吞掉，避免原车语音被拉起。
        return true
    }
}
