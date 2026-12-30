package com.hubery.byd.auto.manager

import android.view.KeyEvent

/**
 * 比亚迪方向盘原生语音键的识别与配对去重策略。
 *
 * 实车上一次按压语音键可能先后上报两组键值（间隔约 460ms）：
 *  - DiLink 3 的 CarPlay 语音键：327（短按）/ 328（长按）
 *  - BYD 自定义语音键 / 通用语音键：304（短按）/ 312（长按）
 * 部分车型只上报标准 KEYCODE_VOICE_ASSIST(231)。
 * 两组键值来自同一次物理按键，只让第一组触发一次豆包语音，另一组在配对窗口内吞掉；
 * 配对键被吞掉后，下一个按下一定是新的一次按压，立即触发（用于“再按一下退出”）。
 */
internal object NativeVoiceKeyPolicy {
    const val KEYCODE_BYD_VOICE_SHORT = 304
    const val KEYCODE_BYD_VOICE_LONG = 312
    const val KEYCODE_BYD_CARPLAY_VOICE_SHORT = 327
    const val KEYCODE_BYD_CARPLAY_VOICE_LONG = 328

    /** 同一次按压中两组键值的最大间隔，超过则视为另一次按压。 */
    const val PAIR_WINDOW_MS = 1_500L

    private const val FAMILY_BYD = 0
    private const val FAMILY_CARPLAY = 1
    private const val FAMILY_SYSTEM = 2

    /** 语音键触发的去重状态：记录上次触发家族/时间，以及本次按压的配对键是否已吞掉。 */
    internal data class TriggerState(
        val lastTriggerFamily: Int? = null,
        val lastTriggerAtMs: Long = 0L,
        val pairConsumed: Boolean = false
    )

    internal data class TriggerResult(
        val shouldTrigger: Boolean,
        val state: TriggerState
    )

    fun isVoiceKeyCode(keyCode: Int): Boolean = familyOf(keyCode) != null

    fun familyOf(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_VOICE_ASSIST -> FAMILY_SYSTEM
        KEYCODE_BYD_VOICE_SHORT, KEYCODE_BYD_VOICE_LONG -> FAMILY_BYD
        KEYCODE_BYD_CARPLAY_VOICE_SHORT, KEYCODE_BYD_CARPLAY_VOICE_LONG -> FAMILY_CARPLAY
        else -> null
    }

    /**
     * 处理一次语音键按下（ACTION_DOWN 且 repeatCount=0），返回是否应触发切换及最新状态。
     *
     * - 327/328 与 304/312 属于不同家族，同一次按压中后到的一组会被吞掉一次；
     * - 配对键吞掉后 [TriggerState.pairConsumed] 置 true，下一次按下立即触发，
     *   不会被配对窗口误吞，确保“再按一下退出”可靠；
     * - 同家族连续按下始终触发；
     * - 系统语音键（231）不参与配对，每次按下都触发。
     */
    fun registerDown(
        keyCode: Int,
        nowMs: Long,
        state: TriggerState
    ): TriggerResult {
        val family = familyOf(keyCode) ?: return TriggerResult(false, state)
        val lastFamily = state.lastTriggerFamily
        val elapsed = nowMs - state.lastTriggerAtMs
        val crossFamilyPair = lastFamily != null &&
            lastFamily != family &&
            lastFamily != FAMILY_SYSTEM &&
            family != FAMILY_SYSTEM
        if (crossFamilyPair && !state.pairConsumed && elapsed in 0 until PAIR_WINDOW_MS) {
            return TriggerResult(
                shouldTrigger = false,
                state = state.copy(pairConsumed = true)
            )
        }
        return TriggerResult(
            shouldTrigger = true,
            state = TriggerState(
                lastTriggerFamily = family,
                lastTriggerAtMs = nowMs,
                pairConsumed = false
            )
        )
    }
}
