package com.hubery.byd.auto.manager

import android.content.Context
import android.util.Base64
import com.hubery.byd.auto.adb.LocalAdbClient
import com.hubery.byd.auto.manager.SystemPackageCollectorPolicy.Entry
import com.hubery.byd.auto.manager.SystemPackageCollectorPolicy.Kind
import com.hubery.byd.auto.util.FileLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 通过内置本地 ADB（shell 身份）把车机上适配车控所需的系统文件复制到 /sdcard/Download/ 下：
 * APK、SO、JAR、XML 以及 build.prop。不依赖 root；个别仅 root 可读的文件会尝试 su 回退，
 * 仍失败则记录在失败清单里。
 *
 * 容错处理：
 * - 长耗时命令绕过 LocalAdbClient.exec 的 5 秒上限，单独设置复制/扫描超时，并用完成标记判断是否超时截断
 * - 扫描结果不完整、su 不可用/超时、清单写入失败等都会作为提示返回，不静默丢数据
 * - 复制失败/超时会清理残缺目标文件；连续失败时探测 ADB 是否断开，断开则中止并保留已完成部分
 * - 启动前检查存储空间，空间不足直接提示；所有 shell 路径参数均安全转义
 */
object SystemPackageCollector {

    private const val TAG = "SystemPackageCollector"
    private const val DOWNLOAD_DIR = "/sdcard/Download"
    private const val PROBE_TIMEOUT_MS = 3000
    private const val SCAN_TIMEOUT_MS = 15000
    private const val COPY_TIMEOUT_MS = 60000
    private const val SU_TIMEOUT_MS = 15000
    private const val STAT_TIMEOUT_MS = 3000
    private const val MANIFEST_TIMEOUT_MS = 10000
    private const val MIN_FREE_BYTES = 32L * 1024 * 1024
    private const val MANIFEST_CHUNK_BYTES = 3000

    private const val SCAN_DONE = "__SCAN_DONE__"
    private const val CP_DONE = "__CP_DONE__"
    private const val MANIFEST_OK = "__MANIFEST_OK__"
    private const val SU_OK = "__SU_OK__"
    private val SIZE_REGEX = Regex("__SIZE__(\\d+)")

    private val LIB_DIRS = listOf(
        "/system/lib64", "/system/lib", "/vendor/lib64", "/vendor/lib",
        "/product/lib64", "/product/lib", "/system_ext/lib64", "/system_ext/lib",
        "/odm/lib64", "/odm/lib"
    )
    private val XML_DIRS = listOf(
        "/system/etc", "/vendor/etc", "/product/etc", "/system_ext/etc", "/odm/etc"
    )
    private val JAR_DIRS = listOf(
        "/system/framework", "/product/framework", "/system_ext/framework",
        "/vendor/framework", "/odm/framework"
    )
    private val PROP_DIRS = listOf("/system", "/vendor", "/product", "/system_ext", "/odm")

    data class Result(
        val ok: Boolean,
        val outputDir: String?,
        val collectedCount: Int,
        val failedCount: Int,
        val message: String,
        val failed: List<String> = emptyList()
    )

    private data class CopyResult(val size: Long, val failure: String? = null)

    private class SuState {
        var checked = false
        var available = false
        var disabled = false
    }

    fun collect(
        context: Context,
        onProgress: (String) -> Unit
    ): Result {
        val warnings = mutableListOf<String>()
        fun progress(message: String) {
            runCatching { onProgress(message) }
        }
        return try {
            val adb = LocalAdbClient.getInstance(context.applicationContext)
            if (!adb.isConnected()) {
                val connected = runCatching { adb.generateConnection() }.getOrDefault(false)
                if (!connected) {
                    return Result(false, null, 0, 0, "本地 ADB 未连接，请先在车机上开启 ADB 调试")
                }
            }
            if (!execLong(adb, "echo __ADB_OK__", PROBE_TIMEOUT_MS).contains("__ADB_OK__")) {
                return Result(false, null, 0, 0, "本地 ADB 未连接，请先在车机上开启 ADB 调试")
            }

            val freeBytes = parseAvailableBytes(adb)
            if (freeBytes != null && freeBytes < MIN_FREE_BYTES) {
                val availableMb = freeBytes / (1024 * 1024)
                return Result(
                    false, null, 0, 0,
                    "车机存储空间不足（可用约 ${availableMb}MB），请清理 /sdcard/Download 后重试"
                )
            }

            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val outDir = "$DOWNLOAD_DIR/byd-system-$stamp"
            val mkdir = execLong(adb, "mkdir -p ${shQuote(outDir)} && echo __MKDIR_OK__", PROBE_TIMEOUT_MS)
            if (!mkdir.contains("__MKDIR_OK__")) {
                return Result(false, null, 0, 0, "创建输出目录失败：$outDir")
            }

            val entries = gatherEntries(adb, ::progress, warnings)
            if (entries.isEmpty()) {
                val message = buildString {
                    append("没有找到可采集的系统文件")
                    appendWarnings(this, warnings)
                }
                return Result(false, outDir, 0, 0, message)
            }

            val usedNames = mutableSetOf<String>()
            val collected = mutableListOf<String>()
            val collectedByKind = mutableMapOf<Kind, Int>()
            val failed = mutableListOf<String>()
            val manifestLines = mutableListOf<String>()
            val suState = SuState()
            var abortReason: String? = null
            var consecutiveFailures = 0

            for ((index, entry) in entries.withIndex()) {
                val savedName = SystemPackageCollectorPolicy.uniqueFileName(entry, usedNames)
                val dest = "$outDir/$savedName"
                progress(
                    "正在采集 ${index + 1}/${entries.size}（${entry.kind.label.uppercase()}）：${entry.fileName}"
                )
                val copied = copyFile(adb, entry.path, dest, suState, warnings)
                if (copied.size > 0) {
                    collected += savedName
                    collectedByKind[entry.kind] = (collectedByKind[entry.kind] ?: 0) + 1
                    manifestLines += "$savedName\t${copied.size}\t${entry.kind.label}\t" +
                        "${entry.packageName.ifEmpty { "-" }}\t${entry.path}"
                    consecutiveFailures = 0
                } else {
                    failed += "${entry.path}（${copied.failure ?: "采集失败"}）"
                    consecutiveFailures++
                    if (consecutiveFailures >= 3) {
                        if (!execLong(adb, "echo __ADB_OK__", PROBE_TIMEOUT_MS).contains("__ADB_OK__")) {
                            abortReason = "ADB 连接中断"
                            break
                        }
                        consecutiveFailures = 0
                    }
                }
            }

            val manifestOk = writeManifest(
                adb, outDir, collected.size, entries.size, collectedByKind,
                manifestLines, failed, abortReason
            )
            if (!manifestOk) warnings += "manifest.txt 写入失败，请检查存储空间"

            val kindSummary = Kind.values().mapNotNull { kind ->
                collectedByKind[kind]?.takeIf { it > 0 }?.let { "${kind.label.uppercase()} $it" }
            }.joinToString(" / ")
            val summary = buildString {
                if (abortReason != null) {
                    append("已中断（$abortReason）：已保存 ${collected.size} 个，失败 ${failed.size} 个\n")
                } else {
                    append("完成：成功 ${collected.size} 个")
                    if (kindSummary.isNotEmpty()) append("（$kindSummary）")
                    append("，失败 ${failed.size} 个\n")
                }
                append("保存路径：$outDir\n")
                append("电脑拉取：adb pull $outDir")
                if (failed.isNotEmpty()) {
                    append("\n失败（无读取权限/复制异常）：")
                    append(failed.take(6).joinToString("、"))
                    if (failed.size > 6) append(" 等 ${failed.size} 个")
                }
                appendWarnings(this, warnings)
            }
            FileLogger.i(
                TAG,
                "collect done dir=$outDir ok=${collected.size} failed=${failed.size} aborted=$abortReason"
            )
            Result(abortReason == null, outDir, collected.size, failed.size, summary, failed)
        } catch (t: Throwable) {
            FileLogger.e(TAG, "collect failed", t)
            Result(false, null, 0, 0, "采集异常：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 直接调用底层命令通道，避免 LocalAdbClient.exec 把超时钳制在 5 秒导致大文件被误判失败。 */
    private fun execLong(adb: LocalAdbClient, command: String, timeoutMs: Int): String {
        return runCatching { adb._execAdbCmd(command, timeoutMs) }.getOrNull().orEmpty()
    }

    private fun parseAvailableBytes(adb: LocalAdbClient): Long? {
        val output = execLong(adb, "df -k ${shQuote(DOWNLOAD_DIR)} 2>/dev/null", STAT_TIMEOUT_MS)
        if (output.isBlank()) return null
        return SystemPackageCollectorPolicy.parseAvailableBytes(output)
    }

    private fun gatherEntries(
        adb: LocalAdbClient,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>
    ): List<Entry> {
        val merged = LinkedHashMap<String, Entry>()
        fun add(list: List<Entry>) {
            list.filter { SystemPackageCollectorPolicy.isBydRelated(it) }
                .forEach { merged.putIfAbsent(it.path, it) }
        }

        onProgress("正在读取已安装应用列表…")
        add(
            SystemPackageCollectorPolicy.parsePackageList(
                scan(adb, "pm list packages -f", "已安装应用列表", warnings)
            )
        )

        onProgress("正在扫描系统库（SO）…")
        add(
            SystemPackageCollectorPolicy.parseFileList(
                scan(adb, findCommand(LIB_DIRS, 2, "*.so"), "系统库（SO）", warnings),
                Kind.SO
            )
        )

        onProgress("正在扫描框架包（JAR）…")
        add(
            SystemPackageCollectorPolicy.parseFileList(
                scan(adb, findCommand(JAR_DIRS, 2, "*.jar"), "框架包（JAR）", warnings),
                Kind.JAR
            )
        )

        onProgress("正在扫描配置与权限（XML）…")
        add(
            SystemPackageCollectorPolicy.parseFileList(
                scan(adb, findCommand(XML_DIRS, 4, "*.xml"), "配置与权限（XML）", warnings),
                Kind.XML
            )
        )

        onProgress("正在扫描系统属性（build.prop）…")
        add(
            SystemPackageCollectorPolicy.parseFileList(
                scan(adb, findCommand(PROP_DIRS, 1, "build.prop"), "build.prop", warnings),
                Kind.PROP
            )
        )
        return merged.values.toList()
    }

    /** 扫描命令追加完成标记，用于发现超时导致的列表截断，避免静默漏采。 */
    private fun scan(
        adb: LocalAdbClient,
        command: String,
        label: String,
        warnings: MutableList<String>
    ): String {
        val output = execLong(adb, "$command; echo $SCAN_DONE", SCAN_TIMEOUT_MS)
        if (!output.contains(SCAN_DONE)) {
            warnings += "${label}扫描超时，结果可能不完整"
        }
        return output
    }

    private fun findCommand(dirs: List<String>, maxDepth: Int, name: String): String {
        val quotedDirs = dirs.joinToString(" ") { shQuote(it) }
        return "for d in $quotedDirs; do " +
            "if [ -d \"\$d\" ]; then " +
            "find \"\$d\" -maxdepth $maxDepth -type f -name ${shQuote(name)} 2>/dev/null; " +
            "fi; done"
    }

    private fun copyFile(
        adb: LocalAdbClient,
        src: String,
        dest: String,
        suState: SuState,
        warnings: MutableList<String>
    ): CopyResult {
        val qSrc = shQuote(src)
        val qDest = shQuote(dest)
        val direct = execLong(
            adb,
            "rm -f $qDest; cp $qSrc $qDest 2>/dev/null; " +
                "if [ -s $qDest ]; then stat -c __SIZE__%s $qDest 2>/dev/null; fi; echo $CP_DONE",
            COPY_TIMEOUT_MS
        )
        parseSize(direct)?.let { return CopyResult(it) }

        if (!direct.contains(CP_DONE)) {
            // 超时而非明确失败：确认目标是否已完整写完，避免误删已完成的大文件
            val destSize = remoteSize(adb, qDest)
            if (destSize != null) {
                val srcSize = remoteSize(adb, qSrc)
                if (srcSize != null && destSize == srcSize) return CopyResult(destSize)
            }
            cleanup(adb, qDest)
            return CopyResult(0, "复制超时")
        }
        cleanup(adb, qDest)

        if (!ensureSu(adb, suState, warnings)) return CopyResult(0, "无读取权限（无 su）")
        if (suState.disabled) return CopyResult(0, "无读取权限（su 已禁用）")

        // su 参数通过 base64 传给 sh，避免路径中的引号/空格/$ 等字符破坏命令
        val script = "rm -f $qDest; cp $qSrc $qDest && chmod 644 $qDest"
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val rootOut = execLong(
            adb,
            "su -c \"echo $encoded | base64 -d | sh\" 2>/dev/null; " +
                "if [ -s $qDest ]; then stat -c __SIZE__%s $qDest 2>/dev/null; fi; echo $CP_DONE",
            SU_TIMEOUT_MS
        )
        parseSize(rootOut)?.let { return CopyResult(it) }
        if (!rootOut.contains(CP_DONE)) {
            suState.disabled = true
            cleanup(adb, qDest)
            warnings += "su 提权超时，已跳过后续 root 回退"
            return CopyResult(0, "提权超时")
        }
        cleanup(adb, qDest)
        return CopyResult(0, "无读取权限")
    }

    private fun ensureSu(
        adb: LocalAdbClient,
        suState: SuState,
        warnings: MutableList<String>
    ): Boolean {
        if (suState.checked) return suState.available && !suState.disabled
        suState.checked = true
        val out = execLong(adb, "command -v su >/dev/null 2>&1 && echo $SU_OK", STAT_TIMEOUT_MS)
        suState.available = out.contains(SU_OK)
        if (!suState.available) warnings += "未检测到 su，受保护系统文件可能无法读取"
        return suState.available
    }

    private fun remoteSize(adb: LocalAdbClient, quotedPath: String): Long? {
        val out = execLong(
            adb,
            "if [ -s $quotedPath ]; then stat -c __SIZE__%s $quotedPath 2>/dev/null; fi",
            STAT_TIMEOUT_MS
        )
        return parseSize(out)
    }

    private fun cleanup(adb: LocalAdbClient, quotedPath: String) {
        runCatching { execLong(adb, "rm -f $quotedPath", STAT_TIMEOUT_MS) }
    }

    private fun writeManifest(
        adb: LocalAdbClient,
        outDir: String,
        collectedCount: Int,
        totalCount: Int,
        collectedByKind: Map<Kind, Int>,
        manifestLines: List<String>,
        failed: List<String>,
        abortReason: String?
    ): Boolean {
        val kindSummary = Kind.values().mapNotNull { kind ->
            collectedByKind[kind]?.takeIf { it > 0 }?.let { "${kind.label}=$it" }
        }.joinToString(" ")
        val content = buildString {
            appendLine("mode=byd")
            appendLine("total=$totalCount collected=$collectedCount failed=${failed.size}")
            if (kindSummary.isNotEmpty()) appendLine("kinds=$kindSummary")
            if (abortReason != null) appendLine("aborted=$abortReason")
            appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("saved_name\tsize\ttype\tpackage\tremote_path")
            manifestLines.forEach { appendLine(it) }
            if (failed.isNotEmpty()) {
                appendLine("# failed")
                failed.forEach { appendLine(it) }
            }
        }
        // 分块写入，避免清单很长时单个 shell 命令过长被截断
        val bytes = content.toByteArray(Charsets.UTF_8)
        val target = shQuote("$outDir/manifest.txt")
        var offset = 0
        var first = true
        while (offset < bytes.size) {
            val end = minOf(offset + MANIFEST_CHUNK_BYTES, bytes.size)
            val encoded = Base64.encodeToString(bytes.copyOfRange(offset, end), Base64.NO_WRAP)
            val redirect = if (first) ">" else ">>"
            val out = execLong(
                adb,
                "echo $encoded | base64 -d $redirect $target && echo $MANIFEST_OK",
                MANIFEST_TIMEOUT_MS
            )
            if (!out.contains(MANIFEST_OK)) return false
            first = false
            offset = end
        }
        return true
    }

    private fun appendWarnings(sb: StringBuilder, warnings: List<String>) {
        val distinct = warnings.distinct()
        if (distinct.isNotEmpty()) {
            sb.append("\n提示：")
            sb.append(distinct.joinToString("；"))
        }
    }

    private fun parseSize(output: String): Long? {
        val match = SIZE_REGEX.find(output) ?: return null
        return match.groupValues[1].toLongOrNull()?.takeIf { it > 0 }
    }

    private fun shQuote(raw: String): String = "'" + raw.replace("'", "'\"'\"'") + "'"
}
