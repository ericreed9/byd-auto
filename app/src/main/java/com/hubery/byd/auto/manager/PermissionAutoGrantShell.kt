package com.hubery.byd.auto.manager

/**
 * 纯逻辑构造免 Root 本地 ADB 静默授权与后台保活白名单命令，便于单测验证。
 */
internal object PermissionAutoGrantShell {
    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    private const val PERM_WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

    /**
     * 可安全通过 `pm grant` 在本进程存活时静默授予的权限。
     *
     * 只放不会改变应用进程附加 GID 的权限（WRITE_SECURE_SETTINGS 没有对应 GID）。
     * 危险运行时权限（ACCESS_FINE_LOCATION / RECORD_AUDIO / 存储）以及 READ_LOGS
     * 在被 `pm grant` / `pm revoke` 时会触发 Android 13 的
     * "permission grant or revoke changed gids"，系统会直接杀掉本应用进程（adj 0），
     * 首次安装时会导致初始化向导被 Force removing、后续 AppOps（悬浮窗）与无障碍写入全部丢失。
     * 这类权限必须改由系统运行时权限弹窗授予（用户在弹窗中同意，系统不会杀进程）。
     */
    private val SILENT_GRANT_PERMISSIONS = listOf(
        PERM_WRITE_SECURE_SETTINGS
    )

    private val ERROR_MARKERS = listOf(
        "error:",
        "exception",
        "not a changeable permission type",
        "failure [",
        "permission denial",
        "unknown operation",
        "operation not allowed"
    )

    fun requireValidPackageName(packageName: String): String {
        require(PACKAGE_NAME_REGEX.matches(packageName)) {
            "Invalid package name: $packageName"
        }
        return packageName
    }

    fun getSilentGrantPermissions(@Suppress("UNUSED_PARAMETER") sdkInt: Int): List<String> {
        return SILENT_GRANT_PERMISSIONS
    }

    fun buildSilentGrantEntries(
        packageName: String,
        sdkInt: Int
    ): List<Pair<String, String>> {
        val validPkg = requireValidPackageName(packageName)
        return getSilentGrantPermissions(sdkInt).map { permission ->
            permission to "pm grant $validPkg $permission"
        }
    }

    fun buildSilentGrantCommands(packageName: String, sdkInt: Int): List<String> {
        return buildSilentGrantEntries(packageName, sdkInt).map { it.second }
    }

    fun buildAppOpsAndWhitelistCommands(packageName: String, sdkInt: Int): List<String> {
        val validPkg = requireValidPackageName(packageName)
        val commands = mutableListOf(
            "appops set $validPkg SYSTEM_ALERT_WINDOW allow",
            "appops set $validPkg REQUEST_INSTALL_PACKAGES allow",
            "appops set $validPkg RUN_IN_BACKGROUND allow",
            "appops set $validPkg RUN_ANY_IN_BACKGROUND allow"
        )
        if (sdkInt >= 30) {
            commands += "appops set $validPkg MANAGE_EXTERNAL_STORAGE allow"
        }
        commands += "dumpsys deviceidle whitelist +$validPkg"
        return commands
    }

    /**
     * ADB shell 命令成功时通常返回空串；只有明确的错误文本才算失败。
     * 注意不能把空输出当失败，否则 settings put / appops set 会被误判。
     */
    fun isCommandOutputFailure(output: String?): Boolean {
        if (output.isNullOrBlank()) return false
        return output.lineSequence().any { line ->
            ERROR_MARKERS.any { marker -> line.contains(marker, ignoreCase = true) }
        }
    }

}
