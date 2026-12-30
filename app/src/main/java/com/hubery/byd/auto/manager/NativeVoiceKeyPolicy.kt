package com.hubery.byd.auto.manager

import android.view.KeyEvent

/**
 * 比亚迪方向盘原生语音键的识别、配对去重与单击/双击判定策略。
 *
 * 实车上一次按压语音键可能先后上报两组键值（间隔约 460ms）：
 *  - DiLink 3 的 CarPlay 语音键：327（短按）/ 328（长按）
 *  - BYD 自定义语音键 / 通用语音键：304（短按）/ 312（长按）
 * 部分车型只上报标准 KEYCODE_VOICE_ASSIST(231)。
 * 两组键值来自同一次物理按键，只让第一组触发一次，另一组在配对窗口内吞掉；
 * 配对键被吞掉后，下一个按下一定是新的一次按压，立即触发。
 *
 * 单击/双击语义（[NativeVoiceKeyManager] 消费）：
 *  - 单击：唤起/退出豆包语音。为区分双击，豆包未激活时单击延迟 [DOUBLE_CLICK_WINDOW_MS]
 *    再触发；豆包已激活时单击立即退出（此时双击的第二次按下会在窗口内到达，转拉原生语音）。
 *  - 双击：唤起原车小迪（原生语音助手）。
 * 判定规则：同家族的第二次有效触发在 [DOUBLE_CLICK_WINDOW_MS] 内视为双击；
 * 跨家族按键在配对窗口内视为同一次按压的配对键，参与去重、不影响双击判定。
 */
internal object NativeVoiceKeyPolicy {
    const val KEYCODE_BYD_VOICE_SHORT = 304
    const val KEYCODE_BYD_VOICE_LONG = 312
    const val KEYCODE_BYD_CARPLAY_VOICE_SHORT = 327
    const val KEYCODE_BYD_CARPLAY_VOICE_LONG = 328

    /** 同一次按压中两组键值的最大间隔，超过则视为另一次按压。 */
    const val PAIR_WINDOW_MS = 1_500L

    /**
     * 双击判定窗口：同家族第二次触发在该窗口内视为双击（也是单击的延迟触发时长）。
     * 真车 2026-12-31 日志实测用户自然双击间隔 215~245ms，400ms 留有充足余量。
     */
    const val DOUBLE_CLICK_WINDOW_MS = 400L

    private const val FAMILY_BYD = 0
    private const val FAMILY_CARPLAY = 1
    private const val FAMILY_SYSTEM = 2

    /** 语音键触发的去重与单击/双击状态。 */
    internal data class TriggerState(
        val lastTriggerFamily: Int? = null,
        val lastTriggerAtMs: Long = 0L,
        val pairConsumed: Boolean = false,
        /** 待确认的单击触发时间；同家族第二次触发在窗口内到达则升级为双击。 */
        val pendingSingleSinceMs: Long? = null,
        /** 最近一次双击触发时间，用于吞掉双击后两串配对键中的第二串。 */
        val lastDoubleClickAtMs: Long = 0L
    )

    internal data class TriggerResult(
        val shouldTrigger: Boolean,
        val doubleClick: Boolean,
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
     * 处理一次语音键按下（ACTION_DOWN 且 repeatCount=0），返回触发决策与最新状态。
     *
     * - 327/328 与 304/312 属于不同家族，同一次按压中后到的一组会被吞掉一次；
     * - 刚发生双击后，配对窗口内的跨家族按键（两串配对键）一律吞掉；
     * - 同家族连续按下始终触发；距上次待确认单击在 [DOUBLE_CLICK_WINDOW_MS] 内为双击；
     * - 系统语音键（231）不参与配对，每次按下都触发。
     */
    fun registerDown(
        keyCode: Int,
        nowMs: Long,
        state: TriggerState
    ): TriggerResult {
        val family = familyOf(keyCode) ?: return TriggerResult(false, false, state)
        val lastFamily = state.lastTriggerFamily
        val elapsed = nowMs - state.lastTriggerAtMs
        val crossFamilyPair = lastFamily != null &&
            lastFamily != family &&
            lastFamily != FAMILY_SYSTEM &&
            family != FAMILY_SYSTEM
        if (crossFamilyPair && elapsed in 0 until PAIR_WINDOW_MS) {
            val afterDoubleClick = state.lastDoubleClickAtMs > 0L &&
                nowMs - state.lastDoubleClickAtMs < PAIR_WINDOW_MS
            if (!state.pairConsumed || afterDoubleClick) {
                return TriggerResult(
                    shouldTrigger = false,
                    doubleClick = false,
                    state = state.copy(pairConsumed = true)
                )
            }
        }
        val isDouble = state.pendingSingleSinceMs != null &&
            nowMs - state.pendingSingleSinceMs!! <= DOUBLE_CLICK_WINDOW_MS
        return TriggerResult(
            shouldTrigger = true,
            doubleClick = isDouble,
            state = TriggerState(
                lastTriggerFamily = family,
                lastTriggerAtMs = nowMs,
                pairConsumed = false,
                pendingSingleSinceMs = if (isDouble) null else nowMs,
                lastDoubleClickAtMs = if (isDouble) nowMs else state.lastDoubleClickAtMs
            )
        )
    }
}
