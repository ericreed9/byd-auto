package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAcControlPolicyTest {

    @Test
    fun `quick key cycles temperature then fan then hide`() {
        assertEquals(
            QuickAcControlPolicy.Step.Select(QuickAcControlPolicy.Focus.TEMP),
            QuickAcControlPolicy.nextStep(showing = false, quickMode = false, focus = null)
        )
        assertEquals(
            QuickAcControlPolicy.Step.Select(QuickAcControlPolicy.Focus.FAN),
            QuickAcControlPolicy.nextStep(
                showing = true,
                quickMode = true,
                focus = QuickAcControlPolicy.Focus.TEMP
            )
        )
        assertEquals(
            QuickAcControlPolicy.Step.Hide,
            QuickAcControlPolicy.nextStep(
                showing = true,
                quickMode = true,
                focus = QuickAcControlPolicy.Focus.FAN
            )
        )
    }

    @Test
    fun `regular minimal panel switches to quick mode on first press`() {
        assertEquals(
            QuickAcControlPolicy.Step.Select(QuickAcControlPolicy.Focus.TEMP),
            QuickAcControlPolicy.nextStep(showing = true, quickMode = false, focus = null)
        )
    }

    @Test
    fun `quick mode auto hides after five seconds while regular stays at three`() {
        assertEquals(5_000L, QuickAcControlPolicy.autoHideDelayMs(quickMode = true))
        assertEquals(3_000L, QuickAcControlPolicy.autoHideDelayMs(quickMode = false))
    }

    @Test
    fun `volume keys adjust fan only when fan is focused`() {
        assertFalse(
            QuickAcControlPolicy.volumeAdjustsFan(
                quickMode = false,
                focus = QuickAcControlPolicy.Focus.FAN
            )
        )
        assertFalse(
            QuickAcControlPolicy.volumeAdjustsFan(
                quickMode = true,
                focus = QuickAcControlPolicy.Focus.TEMP
            )
        )
        assertTrue(
            QuickAcControlPolicy.volumeAdjustsFan(
                quickMode = true,
                focus = QuickAcControlPolicy.Focus.FAN
            )
        )
    }

    @Test
    fun `long press toggles defrost only when single click is bound to quick control`() {
        assertEquals(
            154,
            QuickAcControlPolicy.longPressFallbackCommand(
                singleClickCommandId = 153,
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.longPressFallbackCommand(
                singleClickCommandId = 151,
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.longPressFallbackCommand(
                singleClickCommandId = null,
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `defrost long press toggles on and off`() {
        assertEquals(1, QuickAcControlPolicy.nextDefrostState(0))
        assertEquals(1, QuickAcControlPolicy.nextDefrostState(-1))
        assertEquals(0, QuickAcControlPolicy.nextDefrostState(1))
    }

    @Test
    fun `missing long press mapping falls back to front defrost for quick ac single click`() {
        val mappings = mapOf("simulate-keys_289_0" to 153)
        assertEquals(
            154,
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mappings,
                fullKey = "simulate-keys_289_2",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `explicit long press mapping overrides defrost fallback`() {
        val mappings = mapOf(
            "simulate-keys_289_0" to 153,
            "simulate-keys_289_2" to 152
        )
        assertEquals(
            152,
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mappings,
                fullKey = "simulate-keys_289_2",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `missing double click mapping falls back to front defrost for quick ac single click`() {
        val mappings = mapOf("simulate-keys_289_0" to 153)
        assertEquals(
            154,
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mappings,
                fullKey = "simulate-keys_289_1",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `explicit double click mapping overrides defrost fallback`() {
        val mappings = mapOf(
            "simulate-keys_289_0" to 153,
            "simulate-keys_289_1" to 152
        )
        assertEquals(
            152,
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mappings,
                fullKey = "simulate-keys_289_1",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `no fallback when single click is not quick ac or trigger is single`() {
        assertNull(
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mapOf("simulate-keys_289_0" to 151),
                fullKey = "simulate-keys_289_2",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mapOf("simulate-keys_289_0" to 151),
                fullKey = "simulate-keys_289_1",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = mapOf("simulate-keys_290_0" to 153),
                fullKey = "simulate-keys_289_0",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = emptyMap(),
                fullKey = "simulate-keys_289_2",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
        assertNull(
            QuickAcControlPolicy.resolveMappingCommand(
                mappings = emptyMap(),
                fullKey = "simulate-keys_289_1",
                quickCommandId = 153,
                defrostToggleCommandId = 154
            )
        )
    }

    @Test
    fun `defrost toggle prefers device state and falls back to cache or default`() {
        val fromDeviceOn = QuickAcControlPolicy.decideDefrostToggle(deviceState = 1, cachedState = 0)
        assertEquals(1, fromDeviceOn.current)
        assertEquals(0, fromDeviceOn.next)
        assertEquals(QuickAcControlPolicy.DefrostStateSource.DEVICE, fromDeviceOn.source)

        val fromDeviceOff = QuickAcControlPolicy.decideDefrostToggle(deviceState = 0, cachedState = 1)
        assertEquals(0, fromDeviceOff.current)
        assertEquals(1, fromDeviceOff.next)
        assertEquals(QuickAcControlPolicy.DefrostStateSource.DEVICE, fromDeviceOff.source)

        val fromCache = QuickAcControlPolicy.decideDefrostToggle(deviceState = -1, cachedState = 1)
        assertEquals(1, fromCache.current)
        assertEquals(0, fromCache.next)
        assertEquals(QuickAcControlPolicy.DefrostStateSource.CACHE, fromCache.source)

        val fallback = QuickAcControlPolicy.decideDefrostToggle(deviceState = -1, cachedState = -1)
        assertEquals(0, fallback.current)
        assertEquals(1, fallback.next)
        assertEquals(QuickAcControlPolicy.DefrostStateSource.DEFAULT, fallback.source)
    }

    @Test
    fun `switch toggle prefers device state then cache then fallback`() {
        assertEquals(1, QuickAcControlPolicy.effectiveSwitchState(1, 0))
        assertEquals(0, QuickAcControlPolicy.effectiveSwitchState(0, 1))
        assertEquals(1, QuickAcControlPolicy.effectiveSwitchState(-1, 1))
        assertEquals(0, QuickAcControlPolicy.effectiveSwitchState(-1, -1))
        assertEquals(1, QuickAcControlPolicy.effectiveSwitchState(-1, -1, fallback = 1))
        assertEquals(0, QuickAcControlPolicy.nextSwitchState(1, 0))
        assertEquals(1, QuickAcControlPolicy.nextSwitchState(0, 1))
        assertEquals(1, QuickAcControlPolicy.nextSwitchState(-1, -1))
    }

    @Test
    fun `auto mode toggle switches between auto zero and manual one`() {
        // AUTO=0, MANUAL=1
        assertEquals(1, QuickAcControlPolicy.nextAutoMode(0, -1))
        assertEquals(0, QuickAcControlPolicy.nextAutoMode(1, -1))
        assertEquals(0, QuickAcControlPolicy.nextAutoMode(-1, 1))
        assertEquals(1, QuickAcControlPolicy.nextAutoMode(-1, 0))
        // 未知状态按手动处理，首次按键进入自动
        assertEquals(0, QuickAcControlPolicy.nextAutoMode(-1, -1))
    }

    @Test
    fun `temperature adjustment clamps to 17 through 33 and falls back to cache`() {
        assertEquals(24, QuickAcControlPolicy.effectiveTemperature(-1, -1))
        assertEquals(22, QuickAcControlPolicy.effectiveTemperature(22, 30))
        assertEquals(30, QuickAcControlPolicy.effectiveTemperature(-1, 30))
        assertEquals(25, QuickAcControlPolicy.nextTemperature(24, -1, +1))
        assertEquals(23, QuickAcControlPolicy.nextTemperature(24, -1, -1))
        assertEquals(33, QuickAcControlPolicy.nextTemperature(33, -1, +1))
        assertEquals(17, QuickAcControlPolicy.nextTemperature(17, -1, -1))
        assertEquals(18, QuickAcControlPolicy.nextTemperature(-1, 17, +1))
    }

    @Test
    fun `wind level adjustment clamps to 1 through 7 and falls back to third level`() {
        assertEquals(3, QuickAcControlPolicy.effectiveWindLevel(-1, -1))
        assertEquals(5, QuickAcControlPolicy.effectiveWindLevel(5, 1))
        assertEquals(2, QuickAcControlPolicy.effectiveWindLevel(-1, 2))
        assertEquals(4, QuickAcControlPolicy.stepWindLevel(3, -1, +1))
        assertEquals(2, QuickAcControlPolicy.stepWindLevel(3, -1, -1))
        assertEquals(7, QuickAcControlPolicy.stepWindLevel(7, -1, +1))
        assertEquals(1, QuickAcControlPolicy.stepWindLevel(1, -1, -1))
        assertEquals(3, QuickAcControlPolicy.stepWindLevel(-1, -1, 0))
    }

    @Test
    fun `wind mode cycle goes through all seven modes and wraps to face`() {
        assertEquals(2, QuickAcControlPolicy.nextWindMode(1, -1))
        assertEquals(3, QuickAcControlPolicy.nextWindMode(2, -1))
        assertEquals(4, QuickAcControlPolicy.nextWindMode(3, -1))
        assertEquals(5, QuickAcControlPolicy.nextWindMode(4, -1))
        assertEquals(6, QuickAcControlPolicy.nextWindMode(5, -1))
        assertEquals(7, QuickAcControlPolicy.nextWindMode(6, -1))
        assertEquals(1, QuickAcControlPolicy.nextWindMode(7, -1))
        assertEquals(1, QuickAcControlPolicy.nextWindMode(-1, -1))
        assertEquals(6, QuickAcControlPolicy.nextWindMode(-1, 5))
    }
}
