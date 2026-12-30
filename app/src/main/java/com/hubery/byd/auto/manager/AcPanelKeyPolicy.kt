package com.hubery.byd.auto.manager

import android.view.KeyEvent

internal object AcPanelKeyPolicy {
    private const val KEYCODE_PAN_REAR = 295
    private const val KEYCODE_PAN_FRONT = 296
    private const val KEYCODE_PAN_LEFT = 297
    private const val KEYCODE_PAN_RIGHT = 298
    private const val VOLUME_BRIDGE_GUARD_MS = 300L
    private const val VOLUME_STEP_CROSS_SOURCE_DEDUP_MS = 300L
    private const val VOLUME_STEP_RAPID_DEDUP_MS = 100L

    enum class Action {
        TEMP_UP,
        TEMP_DOWN,
        FAN_DOWN,
        FAN_UP
    }

    fun actionFor(keyCode: Int): Action? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP,
        KEYCODE_PAN_FRONT -> Action.TEMP_UP

        KeyEvent.KEYCODE_DPAD_DOWN,
        KEYCODE_PAN_REAR -> Action.TEMP_DOWN

        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KEYCODE_PAN_LEFT -> Action.FAN_DOWN

        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KEYCODE_PAN_RIGHT -> Action.FAN_UP

        else -> null
    }

    fun isTemperatureAction(action: Action): Boolean {
        return action == Action.TEMP_UP || action == Action.TEMP_DOWN
    }

    fun volumeTemperatureDelta(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> +1
        KeyEvent.KEYCODE_VOLUME_DOWN -> -1
        else -> null
    }

    fun shouldHandleVolumeChange(now: Long, lastTempKeyEventAt: Long): Boolean {
        return lastTempKeyEventAt <= 0L ||
            now < lastTempKeyEventAt ||
            now - lastTempKeyEventAt >= VOLUME_BRIDGE_GUARD_MS
    }

    /**
     * 同一次物理音量键可能同时通过 KeyEvent 与系统音量广播到达（顺序不定），
     * 或两个广播间隔超过别名去重窗口。若最近一步来自另一个来源、方向相同且仍在去重窗口内，
     * 则忽略这一次重复触发，避免风量/温度一次跳两档。
     */
    fun shouldIgnoreDuplicateVolumeStep(
        now: Long,
        lastStepAt: Long,
        lastStepDelta: Int,
        lastStepSource: String,
        delta: Int,
        source: String
    ): Boolean {
        return lastStepAt > 0L &&
            delta == lastStepDelta &&
            now >= lastStepAt &&
            (
                now - lastStepAt < VOLUME_STEP_RAPID_DEDUP_MS ||
                    (source != lastStepSource &&
                        now - lastStepAt < VOLUME_STEP_CROSS_SOURCE_DEDUP_MS)
                )
    }
}
