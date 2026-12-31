package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityRecoveryPolicyTest {

    private val long = AccessibilityRecoveryPolicy.SERVICE_LONG
    private val short = AccessibilityRecoveryPolicy.SERVICE_SHORT
    private val other = "com.byd.systemui/com.byd.systemui.BydAccessibilityService"

    @Test
    fun `detects our service in long short and fully qualified forms`() {
        assertTrue(AccessibilityRecoveryPolicy.containsService(long))
        assertTrue(AccessibilityRecoveryPolicy.containsService(short))
        assertTrue(AccessibilityRecoveryPolicy.containsService("$other:$long"))
        assertTrue(AccessibilityRecoveryPolicy.containsService("$other:$short:$other"))
        assertTrue(
            AccessibilityRecoveryPolicy.containsService(
                "com.hubery.byd.auto/com.hubery.byd.auto.service.NavBarAccessibilityService"
            )
        )
        assertFalse(AccessibilityRecoveryPolicy.containsService(""))
        assertFalse(AccessibilityRecoveryPolicy.containsService(null))
        assertFalse(AccessibilityRecoveryPolicy.containsService("null"))
        assertFalse(AccessibilityRecoveryPolicy.containsService(other))
        // 仅包名相同不算命中
        assertFalse(
            AccessibilityRecoveryPolicy.containsService(
                "com.hubery.byd.auto/com.hubery.byd.auto.service.OtherService"
            )
        )
        assertFalse(AccessibilityRecoveryPolicy.containsService("com.hubery.byd.auto.other/.Svc"))
    }

    @Test
    fun `append service preserves other enabled services and avoids duplicates`() {
        assertEquals(long, AccessibilityRecoveryPolicy.appendService(null))
        assertEquals(long, AccessibilityRecoveryPolicy.appendService(""))
        assertEquals(long, AccessibilityRecoveryPolicy.appendService("null"))
        assertEquals("$other:$long", AccessibilityRecoveryPolicy.appendService(other))
        assertEquals("$other:$long", AccessibilityRecoveryPolicy.appendService("$other:"))
        // 已存在（短写）时不重复追加
        val existing = "$other:$short"
        assertEquals("$other:$short", AccessibilityRecoveryPolicy.appendService(existing))
        // 保留其它服务顺序
        val twoOthers = "svc.a/.A:svc.b/.B"
        assertEquals("$twoOthers:$long", AccessibilityRecoveryPolicy.appendService(twoOthers))
    }

    @Test
    fun `remove service keeps other services and returns empty when only ours`() {
        assertEquals(other, AccessibilityRecoveryPolicy.removeService("$other:$long"))
        assertEquals(other, AccessibilityRecoveryPolicy.removeService("$short:$other"))
        assertEquals("", AccessibilityRecoveryPolicy.removeService(long))
        assertEquals("", AccessibilityRecoveryPolicy.removeService(short))
        assertEquals("", AccessibilityRecoveryPolicy.removeService(null))
        val twoOthers = "svc.a/.A:svc.b/.B"
        assertEquals(twoOthers, AccessibilityRecoveryPolicy.removeService("svc.a/.A:$long:svc.b/.B"))
    }

    @Test
    fun `sanitize shell output rejects null blank and error markers`() {
        assertNull(AccessibilityRecoveryPolicy.sanitizeSettingOutput(null))
        assertNull(AccessibilityRecoveryPolicy.sanitizeSettingOutput(""))
        assertNull(AccessibilityRecoveryPolicy.sanitizeSettingOutput("   \n"))
        assertNull(AccessibilityRecoveryPolicy.sanitizeSettingOutput("null\n"))
        assertNull(
            AccessibilityRecoveryPolicy.sanitizeSettingOutput(
                "Error: java.lang.SecurityException: Permission Denial"
            )
        )
        assertEquals(long, AccessibilityRecoveryPolicy.sanitizeSettingOutput("$long\n"))
        assertEquals("1", AccessibilityRecoveryPolicy.sanitizeSettingOutput("1\n"))
        assertEquals("0", AccessibilityRecoveryPolicy.sanitizeSettingOutput("0"))
    }

    @Test
    fun `enabled value requires exactly one`() {
        assertTrue(AccessibilityRecoveryPolicy.isEnabledValue("1"))
        assertTrue(AccessibilityRecoveryPolicy.isEnabledValue("1\n"))
        assertFalse(AccessibilityRecoveryPolicy.isEnabledValue("0"))
        assertFalse(AccessibilityRecoveryPolicy.isEnabledValue("null"))
        assertFalse(AccessibilityRecoveryPolicy.isEnabledValue(""))
        assertFalse(AccessibilityRecoveryPolicy.isEnabledValue(null))
        assertFalse(AccessibilityRecoveryPolicy.isEnabledValue("Error: not allowed"))
    }

    @Test
    fun `plan chooses action based on settings state and running flag`() {
        val enabledWithService = AccessibilityRecoveryPolicy.State("$other:$long", true)
        val enabledMissing = AccessibilityRecoveryPolicy.State(other, true)
        val disabledWithService = AccessibilityRecoveryPolicy.State(long, false)
        val disabledMissing = AccessibilityRecoveryPolicy.State("", false)

        assertEquals(
            AccessibilityRecoveryPolicy.Action.NONE,
            AccessibilityRecoveryPolicy.plan(enabledMissing, running = true, forceToggle = true)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.APPEND_SERVICE,
            AccessibilityRecoveryPolicy.plan(enabledMissing, running = false, forceToggle = false)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.APPEND_SERVICE,
            AccessibilityRecoveryPolicy.plan(enabledMissing, running = false, forceToggle = true)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.ENABLE_ACCESSIBILITY,
            AccessibilityRecoveryPolicy.plan(disabledWithService, running = false, forceToggle = false)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.APPEND_SERVICE,
            AccessibilityRecoveryPolicy.plan(disabledMissing, running = false, forceToggle = true)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.TOGGLE_ACCESSIBILITY,
            AccessibilityRecoveryPolicy.plan(enabledWithService, running = false, forceToggle = false)
        )
        assertEquals(
            AccessibilityRecoveryPolicy.Action.FORCE_TOGGLE,
            AccessibilityRecoveryPolicy.plan(enabledWithService, running = false, forceToggle = true)
        )
    }

    @Test
    fun `shell commands preserve list or delete when empty`() {
        assertEquals(
            "settings put secure enabled_accessibility_services $other:$long",
            AccessibilityRecoveryPolicy.commandPutServices("$other:$long")
        )
        assertEquals(
            "settings delete secure enabled_accessibility_services",
            AccessibilityRecoveryPolicy.commandPutServices("")
        )
        assertEquals("settings put secure accessibility_enabled 1", AccessibilityRecoveryPolicy.commandEnableAccessibility())
        assertEquals("settings put secure accessibility_enabled 0", AccessibilityRecoveryPolicy.commandDisableAccessibility())
    }

    @Test
    fun `force stop command clears our service and relaunches main activity`() {
        val cmd = AccessibilityRecoveryPolicy.commandForceStopAndRelaunch(long)
        assertTrue(cmd.startsWith("am force-stop com.hubery.byd.auto; "))
        assertTrue(cmd.contains("settings delete secure enabled_accessibility_services"))
        assertTrue(cmd.contains("settings put secure accessibility_enabled 0"))
        assertTrue(cmd.endsWith("am start -n com.hubery.byd.auto/.ui.VoiceAssistantConfigActivity"))
        // 不应对其它服务造成写入（此处当前仅启用本服务时走 delete）
        assertFalse(cmd.contains("settings put secure enabled_accessibility_services"))
    }

    @Test
    fun `force stop command preserves other accessibility services`() {
        val cmd = AccessibilityRecoveryPolicy.commandForceStopAndRelaunch("$other:$long")
        assertTrue(cmd.contains("settings put secure enabled_accessibility_services $other; "))
        assertFalse(cmd.contains("settings delete secure enabled_accessibility_services"))
    }

    @Test
    fun `boot bind grace defers only during startup window`() {
        val grace = AccessibilityRecoveryPolicy.BOOT_BIND_GRACE_MS
        assertTrue(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(0L))
        assertTrue(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(grace - 1))
        assertFalse(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(grace))
        assertFalse(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(grace + 1000L))
        assertFalse(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(-1L))
        assertTrue(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(5_000L, 10_000L))
        assertFalse(AccessibilityRecoveryPolicy.shouldDeferAfterBoot(15_000L, 10_000L))
    }
}
