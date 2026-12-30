package com.hubery.byd.auto.manager

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.DoubaoVoiceEngineManager
import com.hubery.byd.auto.voice.FloatVoiceAssistantManager
import com.hubery.byd.auto.voice.VoiceAssistantConfigStore

/**
 * 方向盘原生语音键行为：
 *  - 单击：唤起/退出豆包语音（豆包未激活时为区分双击会延迟 DOUBLE_CLICK_WINDOW_MS 触发，
 *    已激活时单击立即退出）；
 *  - 双击：唤起原车小迪（原生语音助手），双击前若豆包仍在运行会先退出并停止收音。
 *
 * 通过无障碍服务的按键过滤（FLAG_REQUEST_FILTER_KEY_EVENTS）在系统窗口管理器之前吃掉
 * 原车语音键（304/312/327/328/231），因此单击不会再误触原车小迪。
 */
object NativeVoiceKeyManager {
    private const val TAG = "NativeVoiceKey"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var triggerState = NativeVoiceKeyPolicy.TriggerState()
    private var pendingSingle: Runnable? = null

    fun reset() {
        cancelPendingSingle()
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
                if (result.doubleClick) {
                    cancelPendingSingle()
                    FileLogger.i(TAG, "Native voice key double click -> launch native voice assistant")
                    if (FloatVoiceAssistantManager.isShowing ||
                        DoubaoVoiceEngineManager.isSessionActive()
                    ) {
                        FloatVoiceAssistantManager.dismissAndStop()
                    }
                    NativeVoiceAssistantLauncher.launch(appContext, event.keyCode)
                } else {
                    val wasActive = FloatVoiceAssistantManager.isShowing ||
                        DoubaoVoiceEngineManager.isSessionActive()
                    when {
                        // 原车小迪正在前台：单击 = 关闭小迪（模拟框架 STOP 广播），
                        // 不拉豆包，避免两个语音助手叠加争抢麦克风
                        NativeVoiceSessionTracker.isNativeVoiceForeground -> {
                            cancelPendingSingle()
                            FileLogger.i(
                                TAG,
                                "Native voice key keyCode=${event.keyCode} -> stop native voice (foreground)"
                            )
                            NativeVoiceAssistantLauncher.stopNativeVoice(appContext, "single_click")
                        }
                        wasActive -> {
                            cancelPendingSingle()
                            FileLogger.i(
                                TAG,
                                "Native voice key keyCode=${event.keyCode} -> exit Doubao voice"
                            )
                            FloatVoiceAssistantManager.toggle(appContext)
                        }
                        else -> {
                            // 豆包未激活：延迟触发单击，窗口内的第二次按下升级为双击（拉原生语音）
                            scheduleSingleToggle(appContext, event.keyCode)
                        }
                    }
                }
            } else {
                FileLogger.d(TAG, "Ignored paired native voice key keyCode=${event.keyCode}")
            }
        }
        // 无论是否触发，语音键的所有事件都要吞掉，避免单击误触原车语音。
        return true
    }

    private fun scheduleSingleToggle(appContext: Context, keyCode: Int) {
        cancelPendingSingle()
        val runnable = Runnable {
            pendingSingle = null
            FileLogger.i(
                TAG,
                "Native voice key keyCode=$keyCode single click -> toggle Doubao voice"
            )
            FloatVoiceAssistantManager.toggle(appContext)
        }
        pendingSingle = runnable
        mainHandler.postDelayed(runnable, NativeVoiceKeyPolicy.DOUBLE_CLICK_WINDOW_MS)
    }

    private fun cancelPendingSingle() {
        pendingSingle?.let { mainHandler.removeCallbacks(it) }
        pendingSingle = null
    }
}
