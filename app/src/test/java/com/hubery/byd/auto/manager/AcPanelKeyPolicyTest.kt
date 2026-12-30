package com.hubery.byd.auto.manager

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcPanelKeyPolicyTest {

    @Test
    fun `up and down keys control temperature`() {
        assertEquals(AcPanelKeyPolicy.Action.TEMP_UP, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(AcPanelKeyPolicy.Action.TEMP_UP, AcPanelKeyPolicy.actionFor(296))

        assertEquals(AcPanelKeyPolicy.Action.TEMP_DOWN, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(AcPanelKeyPolicy.Action.TEMP_DOWN, AcPanelKeyPolicy.actionFor(295))
    }

    @Test
    fun `left and right keys control fan speed`() {
        assertEquals(AcPanelKeyPolicy.Action.FAN_DOWN, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(AcPanelKeyPolicy.Action.FAN_DOWN, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(AcPanelKeyPolicy.Action.FAN_DOWN, AcPanelKeyPolicy.actionFor(297))

        assertEquals(AcPanelKeyPolicy.Action.FAN_UP, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(AcPanelKeyPolicy.Action.FAN_UP, AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(AcPanelKeyPolicy.Action.FAN_UP, AcPanelKeyPolicy.actionFor(298))
    }

    @Test
    fun `volume keys are handled separately from directional key mapping`() {
        assertNull(AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(1, AcPanelKeyPolicy.volumeTemperatureDelta(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(-1, AcPanelKeyPolicy.volumeTemperatureDelta(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertNull(AcPanelKeyPolicy.volumeTemperatureDelta(KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun `temperature action classifier excludes fan actions`() {
        assertTrue(AcPanelKeyPolicy.isTemperatureAction(AcPanelKeyPolicy.Action.TEMP_UP))
        assertTrue(AcPanelKeyPolicy.isTemperatureAction(AcPanelKeyPolicy.Action.TEMP_DOWN))
        assertFalse(AcPanelKeyPolicy.isTemperatureAction(AcPanelKeyPolicy.Action.FAN_UP))
        assertFalse(AcPanelKeyPolicy.isTemperatureAction(AcPanelKeyPolicy.Action.FAN_DOWN))
    }

    @Test
    fun `volume change bridge ignores duplicates from a recent directional key`() {
        assertFalse(AcPanelKeyPolicy.shouldHandleVolumeChange(now = 10_000L, lastTempKeyEventAt = 9_900L))
        assertTrue(AcPanelKeyPolicy.shouldHandleVolumeChange(now = 10_200L, lastTempKeyEventAt = 9_900L))
        assertTrue(AcPanelKeyPolicy.shouldHandleVolumeChange(now = 10_000L, lastTempKeyEventAt = 0L))
    }

    @Test
    fun `unrelated keys are not handled`() {
        assertNull(AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_ENTER))
        assertNull(AcPanelKeyPolicy.actionFor(KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun `duplicate volume step from alias broadcast or key event is ignored`() {
        // 100ms 内同方向重复（例如两个别名音量流广播）直接忽略
        assertTrue(
            AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = 10_050L,
                lastStepAt = 10_000L,
                lastStepDelta = 1,
                lastStepSource = "volumeBroadcast",
                delta = 1,
                source = "volumeBroadcast"
            )
        )
        // 不同来源（音量广播与 KeyEvent）在较长时间内同方向也视为同一次按键
        assertTrue(
            AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = 10_250L,
                lastStepAt = 10_000L,
                lastStepDelta = -1,
                lastStepSource = "volumeBroadcast",
                delta = -1,
                source = "keyEvent"
            )
        )
        // 超过窗口后的同向快速连按应生效
        assertFalse(
            AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = 10_200L,
                lastStepAt = 10_000L,
                lastStepDelta = 1,
                lastStepSource = "volumeBroadcast",
                delta = 1,
                source = "volumeBroadcast"
            )
        )
        // 反方向立即生效
        assertFalse(
            AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = 10_040L,
                lastStepAt = 10_000L,
                lastStepDelta = 1,
                lastStepSource = "volumeBroadcast",
                delta = -1,
                source = "keyEvent"
            )
        )
        assertFalse(
            AcPanelKeyPolicy.shouldIgnoreDuplicateVolumeStep(
                now = 10_000L,
                lastStepAt = 0L,
                lastStepDelta = 0,
                lastStepSource = "",
                delta = 1,
                source = "volumeBroadcast"
            )
        )
    }

    @Test
    fun `quick ac key 289 is never consumed by ac panel key handling`() {
        assertEquals(289, KeyBindingManager.DEFAULT_QUICK_AC_KEYCODE)
        assertNull(AcPanelKeyPolicy.actionFor(KeyBindingManager.DEFAULT_QUICK_AC_KEYCODE))
        assertNull(AcPanelKeyPolicy.volumeTemperatureDelta(KeyBindingManager.DEFAULT_QUICK_AC_KEYCODE))
    }
}
