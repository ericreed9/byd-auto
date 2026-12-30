package com.hubery.byd.auto.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.adb.LocalAdbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 首次安装/日常自检共用的初始化状态模型。
 *
 * 核心功能（车控、实体按键、语音与空调浮窗）只依赖：
 * 悬浮窗 + 无障碍服务。
 * 本地 ADB、系统设置权限、未知来源安装属于高级能力，缺失时只影响
 * 自动授权、沉浸式策略、静默安装/应用冻结等功能。
 */
enum class SetupItem(val label: String) {
    ADB("本地 ADB"),
    SECURE_SETTINGS("系统设置权限"),
    OVERLAY("悬浮窗"),
    ACCESSIBILITY("无障碍服务"),
    UNKNOWN_INSTALL("未知来源安装")
}

data class SetupStatus(
    val adbConnected: Boolean,
    val adbPort: Int,
    val writeSecureSettings: Boolean,
    val overlay: Boolean,
    val accessibilityInSettings: Boolean,
    val accessibilityRunning: Boolean,
    val unknownInstall: Boolean
) {
    val accessibilityReady: Boolean
        get() = accessibilityRunning || accessibilityInSettings

    val coreReady: Boolean
        get() = overlay && accessibilityReady

    val fullyReady: Boolean
        get() = coreReady && adbConnected && writeSecureSettings && unknownInstall

    fun isReady(item: SetupItem): Boolean = when (item) {
        SetupItem.ADB -> adbConnected
        SetupItem.SECURE_SETTINGS -> writeSecureSettings
        SetupItem.OVERLAY -> overlay
        SetupItem.ACCESSIBILITY -> accessibilityReady
        SetupItem.UNKNOWN_INSTALL -> unknownInstall
    }

    val missingItems: List<SetupItem>
        get() = SetupItem.values().filter { !isReady(it) }

    val missingCoreItems: List<SetupItem>
        get() = listOf(
            SetupItem.OVERLAY,
            SetupItem.ACCESSIBILITY
        ).filter { !isReady(it) }
}

object SetupStatusChecker {

    fun captureLocal(
        context: Context,
        adbConnected: Boolean = false,
        adbPort: Int = 0
    ): SetupStatus {
        val appContext = context.applicationContext
        return SetupStatus(
            adbConnected = adbConnected,
            adbPort = adbPort,
            writeSecureSettings = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED,
            overlay = Settings.canDrawOverlays(appContext),
            accessibilityInSettings = PermissionAutoGrantManager.isAccessibilityServiceInSettings(appContext),
            accessibilityRunning = NavBarAccessibilityService.isRunning,
            unknownInstall = isUnknownInstallReady(appContext)
        )
    }

    /**
     * 在 IO 线程检测本地 ADB，再把完整状态返回给 UI。
     */
    suspend fun capture(context: Context): SetupStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val adb = LocalAdbClient.getInstance(appContext)
        val connected = try {
            adb.generateConnection()
        } catch (_: Exception) {
            false
        }
        captureLocal(appContext, connected, adb.resolvedPort)
    }

    fun isUnknownInstallReady(context: Context): Boolean {
        val appContext = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }
}

/**
 * 统一运行时权限缺失列表，避免 MainActivity / SetupGuideActivity 各维护一份。
 */
object RuntimePermissionRequests {
    fun missing(context: Context): List<String> {
        val appContext = context.applicationContext
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        return needed
    }
}

object SetupGuidePrefs {
    const val PREFS_NAME = "app_prefs"
    const val KEY_AUTO_SHOWN = "setup_guide_auto_shown"
    const val KEY_COMPLETED = "setup_guide_completed"
    const val KEY_GRANT_INTERRUPTED = "setup_guide_grant_interrupted"

    fun isAutoShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SHOWN, false)

    fun markAutoShown(context: Context) {
        prefs(context).edit().putBoolean(KEY_AUTO_SHOWN, true).apply()
    }

    fun isCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_COMPLETED, false)

    fun markCompleted(context: Context) {
        prefs(context).edit().putBoolean(KEY_COMPLETED, true).apply()
    }

    /**
     * 自动授权开始前写标记、正常结束（回调）后清除。
     * 若进程在中途被杀/被系统移除，标记会残留，下次启动时首页会重新拉起向导并自动续跑授权。
     */
    fun isGrantInterrupted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GRANT_INTERRUPTED, false)

    fun markGrantInterrupted(context: Context) {
        prefs(context).edit().putBoolean(KEY_GRANT_INTERRUPTED, true).apply()
    }

    fun clearGrantInterrupted(context: Context) {
        prefs(context).edit().putBoolean(KEY_GRANT_INTERRUPTED, false).apply()
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
