package com.hubery.byd.auto.manager

/**
 * 系统包采集的纯逻辑：解析 `pm list packages -f` / `find` 输出、筛选比亚迪相关文件、生成安全且不重名的保存文件名。
 * 采集范围覆盖适配车控所需的 APK、SO、JAR、XML 与 build.prop。
 */
object SystemPackageCollectorPolicy {

    enum class Kind(val label: String) {
        APK("apk"),
        SO("so"),
        JAR("jar"),
        XML("xml"),
        PROP("prop")
    }

    data class Entry(
        val kind: Kind,
        val path: String,
        val packageName: String = ""
    ) {
        val fileName: String get() = path.substringAfterLast('/')
    }

    private val LINE_REGEX = Regex("^package:(.+)=([^=]+)$")
    private val BYD_PACKAGE_PREFIXES = listOf("com.byd", "com.dilink")
    private val BYD_PATH_KEYWORDS = listOf(
        "byd", "dilink", "dicar", "carserver", "carservice", "carsetting",
        "byddev", "devtools", "vehicle", "automotive", "mycore", "auto.default"
    )
    private val ESSENTIAL_JARS = setOf("framework.jar", "services.jar", "ext.jar")
    private val CONFIG_DIR_MARKERS = listOf("/etc/permissions/", "/etc/sysconfig/")
    private val GENERIC_DIR_NAMES = setOf(
        "system", "vendor", "product", "system_ext", "odm",
        "lib", "lib64", "etc", "framework", "permissions", "sysconfig", "app", "priv-app"
    )

    fun parsePackageList(output: String): List<Entry> {
        val result = LinkedHashMap<String, Entry>()
        output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val match = LINE_REGEX.matchEntire(line) ?: return@forEach
            val path = match.groupValues[1].trim()
            val pkg = match.groupValues[2].trim()
            if (pkg.isEmpty() || !path.endsWith(".apk", ignoreCase = true)) return@forEach
            result.putIfAbsent(path, Entry(Kind.APK, path, pkg))
        }
        return result.values.toList()
    }

    /** 解析 `find` 输出的绝对路径列表，按扩展名/文件名过滤并去重。 */
    fun parseFileList(output: String, kind: Kind): List<Entry> {
        val result = LinkedHashMap<String, Entry>()
        output.lineSequence().map { it.trim() }.filter { it.startsWith("/") }.forEach { path ->
            val name = path.substringAfterLast('/').lowercase()
            val matches = when (kind) {
                Kind.PROP -> name == "build.prop"
                else -> name.endsWith(".${kind.label}") && name.length > kind.label.length + 1
            }
            if (matches) result.putIfAbsent(path, Entry(kind, path))
        }
        return result.values.toList()
    }

    fun isBydRelated(entry: Entry): Boolean {
        val pkg = entry.packageName.lowercase()
        val path = entry.path.lowercase()
        if (entry.kind == Kind.APK &&
            BYD_PACKAGE_PREFIXES.any { pkg == it || pkg.startsWith("$it.") }
        ) {
            return true
        }
        if (BYD_PATH_KEYWORDS.any { path.contains(it) }) return true
        if (entry.kind == Kind.JAR && entry.fileName.lowercase() in ESSENTIAL_JARS) return true
        if (entry.kind == Kind.XML && CONFIG_DIR_MARKERS.any { path.contains(it) }) return true
        return false
    }

    /** 解析 `df -k` 输出的可用空间（字节），无法解析时返回 null（调用方跳过空间检查）。 */
    fun parseAvailableBytes(dfOutput: String): Long? {
        var available: Long? = null
        dfOutput.lineSequence().forEach { line ->
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size >= 5 && cols[4].endsWith("%")) {
                val kb = cols[3].toLongOrNull() ?: return@forEach
                available = kb.coerceAtLeast(0) * 1024L
            }
        }
        return available
    }

    fun uniqueFileName(entry: Entry, used: MutableSet<String>): String {
        val rawName = sanitize(entry.fileName.ifEmpty { entry.path.substringAfterLast('/') })
        if (rawName.isNotEmpty() && used.add(rawName)) return rawName
        val dot = rawName.lastIndexOf('.')
        val base = if (dot > 0) rawName.substring(0, dot) else rawName.ifEmpty { "file" }
        val ext = if (dot > 0) rawName.substring(dot) else ""
        val tag = sanitize(entry.packageName).ifEmpty { fallbackTag(entry.path) }.ifEmpty { "file" }
        var candidate = "${base}_$tag$ext"
        var index = 2
        while (!used.add(candidate)) {
            candidate = "${base}_${tag}_$index$ext"
            index++
        }
        return candidate
    }

    /** 非 APK 文件重名时使用来源目录（如 vendor/system）区分，跳过 lib64、etc 等通用目录名。 */
    private fun fallbackTag(path: String): String {
        val segments = path.split('/').filter { it.isNotEmpty() }.dropLast(1)
        val meaningful = segments.lastOrNull { it.lowercase() !in GENERIC_DIR_NAMES }
            ?: segments.firstOrNull()
            ?: return ""
        return sanitize(meaningful)
    }

    private fun sanitize(raw: String): String = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
