package com.hubery.byd.auto.manager

/**
 * 无障碍服务启用状态的解析、写回与恢复动作规划（纯逻辑，可单测）。
 *
 * 系统设置 `secure enabled_accessibility_services` 是以 `:` 分隔的 ComponentName 列表，
 * 形如 `com.foo/com.foo.Svc:com.hubery.byd.auto/.service.NavBarAccessibilityService`。
 * 任何写回操作都必须保留其它已启用服务，只追加/移除本应用自己的服务。
 */
internal object AccessibilityRecoveryPolicy {
    const val PACKAGE_NAME = "com.hubery.byd.auto"
    const val SERVICE_LONG =
        "com.hubery.byd.auto/com.hubery.byd.auto.service.NavBarAccessibilityService"
    const val SERVICE_SHORT =
        "com.hubery.byd.auto/.service.NavBarAccessibilityService"

    private const val SETTING_NULL = "null"

    /**
     * 开机后给系统自行绑定无障碍服务的静默观察窗口（毫秒）。
     * 开机初期 AccessibilityManagerService 仍在加载服务列表并绑定，
     * 若此时 Guardian 立刻反复 toggle settings，反而会打断正常绑定、把「慢绑定」搅成「僵死态」。
     * 因此开机 [BOOT_BIND_GRACE_MS] 内只观察不写设置，超时仍不运行再按分级恢复介入。
     */
    const val BOOT_BIND_GRACE_MS = 60_000L

    /**
     * 纯逻辑：是否仍处于开机绑定静默窗口。
     * @param elapsedRealtimeMs 系统开机至今的毫秒数（SystemClock.elapsedRealtime()）
     */
    fun shouldDeferAfterBoot(
        elapsedRealtimeMs: Long,
        graceMs: Long = BOOT_BIND_GRACE_MS
    ): Boolean = elapsedRealtimeMs >= 0L && elapsedRealtimeMs < graceMs

    enum class Action {
        NONE,
        APPEND_SERVICE,
        ENABLE_ACCESSIBILITY,
        TOGGLE_ACCESSIBILITY,
        FORCE_TOGGLE
    }

    data class State(
        val servicesRaw: String?,
        val accessibilityEnabled: Boolean
    ) {
        val services: List<String>
            get() = parseServices(servicesRaw)
        val hasService: Boolean
            get() = containsService(servicesRaw)
    }

    /**
     * 解析 shell `settings get secure ...` 输出。
     * null / 空 / "null" / 明确错误文本都视为无效值（调用方可回退到 Settings 读取）。
     */
    fun sanitizeSettingOutput(output: String?): String? {
        if (output == null) return null
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals(SETTING_NULL, ignoreCase = true)) return null
        if (PermissionAutoGrantShell.isCommandOutputFailure(trimmed)) return null
        return trimmed
    }

    fun isEnabledValue(raw: String?): Boolean {
        return sanitizeSettingOutput(raw)?.trim() == "1"
    }

    fun parseServices(raw: String?): List<String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.equals(SETTING_NULL, ignoreCase = true)) {
            return emptyList()
        }
        return value
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * 统一 ComponentName 写法：`pkg/.Cls` 与 `pkg/pkg.Cls` 归一为完整形式再比较，
     * 避免系统设置里短写/全写不同导致误判“服务不在列表”。
     */
    fun normalizeComponent(component: String): String {
        val trimmed = component.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.length - 1) return trimmed
        val pkg = trimmed.substring(0, slash)
        val cls = trimmed.substring(slash + 1)
        return if (cls.startsWith(".")) "$pkg/$pkg$cls" else "$pkg/$cls"
    }

    fun isOurService(component: String): Boolean {
        return normalizeComponent(component) == SERVICE_LONG
    }

    fun containsService(raw: String?): Boolean {
        return parseServices(raw).any { isOurService(it) }
    }

    /**
     * 保留其它服务并追加本服务；已存在时原样保留（规范化去重后的列表）。
     */
    fun appendService(raw: String?): String {
        val services = parseServices(raw).toMutableList()
        if (services.none { isOurService(it) }) {
            services += SERVICE_LONG
        }
        return services.joinToString(":")
    }

    /**
     * 仅移除本服务，保留其它服务；结果为空串表示应删除该设置项。
     */
    fun removeService(raw: String?): String {
        return parseServices(raw)
            .filterNot { isOurService(it) }
            .joinToString(":")
    }

    fun commandPutServices(services: String): String {
        return if (services.isBlank()) {
            "settings delete secure enabled_accessibility_services"
        } else {
            "settings put secure enabled_accessibility_services $services"
        }
    }

    fun commandEnableAccessibility(): String = "settings put secure accessibility_enabled 1"

    fun commandDisableAccessibility(): String = "settings put secure accessibility_enabled 0"

    /**
     * 僵死态兜底：强制停止本应用进程并重新拉起。
     *
     * 当系统设置里 enabled_accessibility_services 已含本服务、accessibility_enabled=1，
     * 但 AccessibilityManagerService 侧绑定已僵死（onServiceConnected 不回调）时，
     * 单纯改 settings 无法触发重新绑定；只有 am force-stop 清除进程与绑定记录、
     * 再重新拉起，系统才会重新 bind 无障碍服务。与用户“应用管理强制关闭再打开”等价。
     *
     * 先清空本服务的启用标记再拉起，让新进程的 auto recovery 从“未启用”重新走
     * APPEND_SERVICE（从无到有）完成绑定。
     */
    fun commandForceStopAndRelaunch(remainingServices: String): String {
        val clearServices = commandPutServices(removeService(remainingServices))
        return "am force-stop $PACKAGE_NAME; " +
            "sleep 1; " +
            "$clearServices; " +
            commandDisableAccessibility() + "; " +
            "am start -n $PACKAGE_NAME/.ui.VoiceAssistantConfigActivity"
    }

    /**
     * 根据“设置里的真实状态”和“服务是否已运行”决定恢复动作：
     * - 服务不在设置里：写回并追加（即使 forceToggle 也只需追加，无需先删）；
     * - 在设置里但 accessibility_enabled=0：直接置 1；
     * - 在设置里且已开启但未运行：
     *   - forceToggle=true：完整重写（先从列表移除再写回）并 0→1；
     *   - forceToggle=false：仅尝试 0→1 轻量重连，失败后再升级为完整重写。
     */
    fun plan(state: State, running: Boolean, forceToggle: Boolean = false): Action {
        if (running) return Action.NONE
        return when {
            !state.hasService -> Action.APPEND_SERVICE
            !state.accessibilityEnabled -> Action.ENABLE_ACCESSIBILITY
            forceToggle -> Action.FORCE_TOGGLE
            else -> Action.TOGGLE_ACCESSIBILITY
        }
    }
}
