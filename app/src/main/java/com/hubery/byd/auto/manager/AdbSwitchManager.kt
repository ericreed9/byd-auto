package com.hubery.byd.auto.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.hubery.byd.auto.util.FileLogger

/**
 * 本机 ADB 开关管理。
 *
 * 调研 BYD 车机系统组件确认：
 * - `com.byd.byddevelopmenttools.ADBSettingsActivity` 未导出，且页面只是“工厂服务”入口；
 * - 真正可用的开关逻辑位于同包 `LogControlAndTestToolsActivity`：直接写
 *   `Settings.Global` 的 `adb_enabled`（0/1），与 AOSP 开发者选项一致；
 * - `com.android.settingslib.development.AbstractEnableAdbPreferenceController`
 *   写同一个 key，但其可用性要求管理员用户，车机当前用户往往不满足；
 * - 车机已配置本地 adbd 监听端口（service.adb.tcp.port，日志显示 5555），
 *   写入 `adb_enabled=1` 后由系统 AdbService 启动 adbd，无需额外写属性。
 *
 * 应用已持有 android.permission.WRITE_SECURE_SETTINGS 时即可直接切换，
 * 不需要进入要求管理员用户的开发者选项页面。
 */
data class AdbSwitchResult(
    val ok: Boolean,
    val adbEnabled: Boolean,
    val message: String
) {
    companion object {
        fun success(enabled: Boolean): AdbSwitchResult = AdbSwitchResult(
            ok = true,
            adbEnabled = enabled,
            message = if (enabled) "ADB 已开启，等待系统 adbd 就绪" else "ADB 已关闭"
        )

        fun failure(currentEnabled: Boolean, message: String): AdbSwitchResult = AdbSwitchResult(
            ok = false,
            adbEnabled = currentEnabled,
            message = message
        )
    }
}

object AdbSwitchManager {
    private const val TAG = "AdbSwitchManager"

    /** 与 AOSP / BYD 开发工具一致的 Settings.Global 键，避免依赖 @hide 常量。 */
    const val KEY_ADB_ENABLED = "adb_enabled"

    fun hasWriteSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

    fun isAdbEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.contentResolver,
                KEY_ADB_ENABLED,
                0
            ) != 0
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed to read $KEY_ADB_ENABLED: ${e.message}")
            false
        }
    }

    /**
     * 写入 adb_enabled 并回读校验。失败时返回可展示原因，不抛异常。
     */
    fun setAdbEnabled(context: Context, enabled: Boolean): AdbSwitchResult {
        val appContext = context.applicationContext
        val current = isAdbEnabled(appContext)
        if (!hasWriteSecureSettings(appContext)) {
            val reason = "缺少系统设置权限（WRITE_SECURE_SETTINGS），无法在应用内切换 ADB"
            FileLogger.w(TAG, "setAdbEnabled($enabled) rejected: $reason")
            return AdbSwitchResult.failure(current, reason)
        }
        val target = if (enabled) 1 else 0
        return try {
            val written = Settings.Global.putInt(
                appContext.contentResolver,
                KEY_ADB_ENABLED,
                target
            )
            val actual = isAdbEnabled(appContext)
            FileLogger.i(
                TAG,
                "setAdbEnabled($enabled) putInt=$written readback=$actual"
            )
            if (actual != enabled) {
                AdbSwitchResult.failure(
                    actual,
                    if (enabled) "写入 ADB 开关失败，系统读回仍为关闭状态" else "写入 ADB 开关失败，系统读回仍为开启状态"
                )
            } else {
                AdbSwitchResult.success(enabled)
            }
        } catch (e: SecurityException) {
            val actual = isAdbEnabled(appContext)
            FileLogger.w(TAG, "setAdbEnabled($enabled) SecurityException: ${e.message}")
            AdbSwitchResult.failure(actual, "系统拒绝修改 ADB 开关：${e.message ?: "权限不足"}")
        } catch (e: Exception) {
            val actual = isAdbEnabled(appContext)
            FileLogger.w(TAG, "setAdbEnabled($enabled) failed: ${e.message}")
            AdbSwitchResult.failure(actual, "切换 ADB 开关失败：${e.message ?: "未知错误"}")
        }
    }

    fun toggleAdb(context: Context): AdbSwitchResult =
        setAdbEnabled(context, !isAdbEnabled(context))
}
