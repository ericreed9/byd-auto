package com.hubery.byd.auto.manager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionAutoGrantShellTest {

    private val pkg = "com.hubery.byd.auto"

    @Test
    fun `silent grants only include write secure settings on all api levels`() {
        listOf(28, 29, 30, 33, 34).forEach { sdk ->
            val commands = PermissionAutoGrantShell.buildSilentGrantCommands(pkg, sdkInt = sdk)

            assertTrue(commands.contains("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS"))
            assertFalse(commands.any { it.contains("ACCESS_FINE_LOCATION") })
            assertFalse(commands.any { it.contains("RECORD_AUDIO") })
            assertFalse(commands.any { it.contains("READ_LOGS") })
            assertFalse(commands.any { it.contains("READ_EXTERNAL_STORAGE") })
            assertFalse(commands.any { it.contains("WRITE_EXTERNAL_STORAGE") })
            assertFalse(commands.any { it.contains("BLUETOOTH_SCAN") })
            assertFalse(commands.any { it.contains("BLUETOOTH_CONNECT") })
            assertFalse(commands.any { it.contains("BLUETOOTH_ADVERTISE") })
        }
    }

    @Test
    fun `gid changing permissions are never silently granted`() {
        // 这些权限的 pm grant/revoke 会触发 Android 13 "changed gids" 杀进程，
        // 首次安装会把向导腰斩、初始化停在半路，必须走系统运行时权限弹窗。
        val gidChanging = listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_LOGS",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE"
        )
        listOf(28, 29, 30, 33, 34).forEach { sdk ->
            val permissions = PermissionAutoGrantShell.getSilentGrantPermissions(sdk)
            gidChanging.forEach { permission ->
                assertFalse("SDK $sdk must not silently grant $permission", permissions.contains(permission))
            }
        }
    }

    @Test
    fun `appops and whitelist commands cover overlay install background and doze`() {
        val commands29 = PermissionAutoGrantShell.buildAppOpsAndWhitelistCommands(pkg, sdkInt = 29)
        assertTrue(commands29.contains("appops set $pkg SYSTEM_ALERT_WINDOW allow"))
        assertTrue(commands29.contains("appops set $pkg REQUEST_INSTALL_PACKAGES allow"))
        assertTrue(commands29.contains("appops set $pkg RUN_IN_BACKGROUND allow"))
        assertTrue(commands29.contains("appops set $pkg RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(commands29.contains("dumpsys deviceidle whitelist +$pkg"))
        assertFalse(commands29.any { it.contains("MANAGE_EXTERNAL_STORAGE") })

        val commands31 = PermissionAutoGrantShell.buildAppOpsAndWhitelistCommands(pkg, sdkInt = 31)
        assertTrue(commands31.contains("appops set $pkg MANAGE_EXTERNAL_STORAGE allow"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects unsafe package name`() {
        PermissionAutoGrantShell.buildSilentGrantCommands("com.bad;rm -rf /", 29)
    }

    @Test
    fun `empty command output is success but explicit errors are failures`() {
        assertFalse(PermissionAutoGrantShell.isCommandOutputFailure(null))
        assertFalse(PermissionAutoGrantShell.isCommandOutputFailure(""))
        assertFalse(PermissionAutoGrantShell.isCommandOutputFailure("Success"))

        assertTrue(
            PermissionAutoGrantShell.isCommandOutputFailure(
                "Error: java.lang.SecurityException: Permission Denial"
            )
        )
        assertTrue(
            PermissionAutoGrantShell.isCommandOutputFailure(
                "Failure [not a changeable permission type]"
            )
        )
    }
}
