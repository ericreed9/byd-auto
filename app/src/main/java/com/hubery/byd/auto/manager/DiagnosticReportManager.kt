package com.hubery.byd.auto.manager

import android.content.Context
import android.os.Build
import android.os.Process
import com.hubery.byd.auto.BuildConfig
import com.hubery.byd.auto.util.AppDiagnostics
import com.hubery.byd.auto.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

sealed interface DiagnosticUploadResult {
    data class Success(val reportId: String, val uploadedAt: String) : DiagnosticUploadResult
    data class Failed(val message: String, val cause: Throwable? = null) : DiagnosticUploadResult
}

object DiagnosticReportManager {
    private const val TAG = "DiagnosticReportManager"
    private const val GIST_ENDPOINT = "https://api.github.com/gists"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val GIST_MAX_FILE_CHARS = 900_000
    private const val GIST_MAX_TOTAL_CHARS = 6_000_000
    private const val GIST_MAX_SOURCE_BYTES_PER_ENTRY = 4L * 1024L * 1024L
    private const val GIST_MAX_BODY_BYTES = 12L * 1024L * 1024L
    private const val MAX_SOURCE_BYTES = 16L * 1024L * 1024L
    private const val MAX_SINGLE_TEXT_BYTES = 4L * 1024L * 1024L
    private const val RECENT_FILE_AGE_MS = 10L * 24L * 60L * 60L * 1000L
    // logcat 抓取最近 N 分钟的全系统日志（不限本进程 pid），覆盖锁车/重启/无障碍绑定等系统事件
    internal const val LOGCAT_RECENT_MINUTES = 10
    internal const val LOGCAT_MAX_LINES = 120_000
    private const val LOGCAT_READ_MAX_BYTES = 16L * 1024L * 1024L
    private const val LOGCAT_MAX_BYTES = 3L * 1024L * 1024L
    private val LOGCAT_TIME_PREFIX =
        Regex("^(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})")

    suspend fun createAndUpload(
        context: Context,
        reason: String = "manual"
    ): DiagnosticUploadResult = withContext(Dispatchers.IO) {
        var archive: File? = null
        try {
            FileLogger.i(TAG, "Diagnostic collection started reason=$reason")
            archive = createArchive(context.applicationContext, reason)
            FileLogger.i(
                TAG,
                "Diagnostic archive ready name=${archive.name} size=${archive.length()}"
            )
            uploadArchive(context.applicationContext, archive, reason)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            FileLogger.e(TAG, "Diagnostic upload failed", error)
            DiagnosticUploadResult.Failed(
                error.message ?: "诊断日志上传失败",
                error
            )
        } finally {
            archive?.delete()
        }
    }

    private suspend fun createArchive(context: Context, reason: String): File {
        val diagnosticsDirectory = File(context.cacheDir, "diagnostics").also {
            it.mkdirs()
        }
        diagnosticsDirectory.listFiles()?.forEach { stale ->
            if (System.currentTimeMillis() - stale.lastModified() > TimeUnit.DAYS.toMillis(1)) {
                stale.delete()
            }
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val archive = File(diagnosticsDirectory, "hubery-diagnostic-$stamp.zip")
        val sourceFiles = selectSourceFiles(
            FileLogger.getPrivateLogFiles() + AppDiagnostics.getCrashFiles(context)
        )
        ZipOutputStream(BufferedOutputStream(archive.outputStream(), 128 * 1024)).use { zip ->
            addTextEntry(zip, "diagnostic-manifest.json", buildManifest(context, reason))
            addTextEntry(
                zip,
                "compatibility/compatibility.txt",
                AppDiagnostics.buildCompatibilitySummary(context)
            )
            addTextEntry(zip, "binding/key-mappings.txt", buildBindingSummary(context))
            addTextEntry(zip, "runtime/logcat.txt", collectLogcat())

            sourceFiles.forEach { source ->
                coroutineContext.ensureActive()
                val type = if (source.name.startsWith("crash-")) "crashes" else "logs"
                addSanitizedFile(zip, "$type/${source.name}", source)
            }
        }
        return archive
    }

    private fun selectSourceFiles(files: List<File>): List<File> {
        val cutoff = System.currentTimeMillis() - RECENT_FILE_AGE_MS
        var selectedBytes = 0L
        val selected = mutableListOf<File>()
        files.filter { it.isFile && it.lastModified() >= cutoff }
            .sortedByDescending { it.lastModified() }
            .forEach { file ->
                val bytes = minOf(file.length(), MAX_SINGLE_TEXT_BYTES)
                if (selectedBytes + bytes <= MAX_SOURCE_BYTES) {
                    selected += file
                    selectedBytes += bytes
                }
            }
        return selected.sortedBy { it.lastModified() }
    }

    private fun buildManifest(context: Context, reason: String): String {
        return JSONObject()
            .put("schemaVersion", 1)
            .put("createdAt", isoTimestamp())
            .put("reason", reason)
            .put("installId", AppDiagnostics.installId(context))
            .put("packageName", BuildConfig.APPLICATION_ID)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("processId", Process.myPid())
            .toString(2)
    }

    private fun buildBindingSummary(context: Context): String {
        val mappings = KeyBindingManager.getMappings().toSortedMap()
        return buildString {
            appendLine("mappingCount=${mappings.size}")
            mappings.forEach { (mappingKey, commandId) ->
                val packageName = if (commandId == 100) {
                    KeyBindingManager.getMappedPackage(context, mappingKey)
                } else {
                    ""
                }
                append("mapping=")
                append(mappingKey)
                append(" commandId=")
                append(commandId)
                if (packageName.isNotBlank()) {
                    append(" package=")
                    append(packageName)
                }
                appendLine()
            }
        }
    }

    private fun collectLogcat(): String {
        return try {
            val process = ProcessBuilder(
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "-t",
                LOGCAT_MAX_LINES.toString()
            )
                .redirectErrorStream(true)
                .start()
            val lines = process.inputStream.bufferedReader(Charsets.UTF_8).useLines { seq ->
                val result = ArrayList<String>()
                var totalBytes = 0L
                for (raw in seq) {
                    val redacted = redact(raw)
                    val lineBytes = redacted.toByteArray(Charsets.UTF_8).size + 1
                    // 读阶段只做内存上限保护，真正的「最近 N 分钟 + 保留尾部」在窗口过滤里完成
                    if (totalBytes + lineBytes > LOGCAT_READ_MAX_BYTES) break
                    result.add(redacted)
                    totalBytes += lineBytes
                }
                result
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy()
            }
            keepRecentLogcat(
                lines = lines,
                nowMillis = System.currentTimeMillis(),
                recentMinutes = LOGCAT_RECENT_MINUTES,
                maxBytes = LOGCAT_MAX_BYTES
            )
        } catch (error: Exception) {
            "logcatUnavailable=${error.javaClass.simpleName}:${error.message}"
        }
    }

    /**
     * 只保留最近 [recentMinutes] 分钟的 logcat 行，并在 [maxBytes] 预算内保留最新的尾部。
     * 无法解析 threadtime 时间戳的行（如 "--------- beginning of main"）原样保留。
     */
    internal fun keepRecentLogcat(
        lines: List<String>,
        nowMillis: Long,
        recentMinutes: Int,
        maxBytes: Long
    ): String {
        val windowMs = recentMinutes * 60_000L
        val kept = ArrayList<String>()
        for (line in lines) {
            val timestamp = parseThreadTimeMillis(line, nowMillis)
            if (timestamp == null) {
                kept += line
                continue
            }
            val delta = nowMillis - timestamp
            if (delta in -60_000L..windowMs) {
                kept += line
            }
        }
        if (kept.isEmpty()) return ""

        var totalBytes = 0L
        var start = kept.size
        while (start > 0) {
            val lineBytes = kept[start - 1].toByteArray(Charsets.UTF_8).size + 1
            if (totalBytes + lineBytes > maxBytes) break
            totalBytes += lineBytes
            start--
        }
        val truncated = start > 0
        return buildString {
            if (truncated) {
                appendLine("...(logcat truncated to tail, recent ${recentMinutes}min)")
            }
            for (i in start until kept.size) {
                appendLine(kept[i])
            }
        }
    }

    private fun parseThreadTimeMillis(line: String, nowMillis: Long): Long? {
        val match = LOGCAT_TIME_PREFIX.find(line) ?: return null
        val month = match.groupValues[1].toIntOrNull() ?: return null
        val day = match.groupValues[2].toIntOrNull() ?: return null
        val hour = match.groupValues[3].toIntOrNull() ?: return null
        val minute = match.groupValues[4].toIntOrNull() ?: return null
        val second = match.groupValues[5].toIntOrNull() ?: return null
        val millis = match.groupValues[6].toIntOrNull() ?: return null
        val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val cal = Calendar.getInstance().apply {
            set(now.get(Calendar.YEAR), month - 1, day, hour, minute, second)
            set(Calendar.MILLISECOND, millis)
        }
        var ts = cal.timeInMillis
        // 跨年：12-31 的日志在以 01-01 为「今天」解析时会落在未来约 1 年，回退一年
        if (ts - nowMillis > 180L * 24L * 60L * 60L * 1000L) {
            cal.add(Calendar.YEAR, -1)
            ts = cal.timeInMillis
        }
        return ts
    }

    /** gzip + Base64，用于把完整日志压缩后作为 gist 文本文件上传（Gist 仅接受文本）。 */
    internal fun gzipBase64(text: String): String {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            gzip.write(text.toByteArray(Charsets.UTF_8))
        }
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    /** 若压缩结果超过单文件字符上限，逐步丢弃最旧内容再压，保证完整 gzip 可解压。 */
    internal fun gzipBase64Bounded(text: String, maxChars: Int): String {
        var content = text
        while (true) {
            val encoded = gzipBase64(content)
            if (encoded.length <= maxChars || content.length < 1024) return encoded
            content = content.takeLast(content.length * 9 / 10)
        }
    }

    private fun addTextEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        val bytes = redact(content).toByteArray(Charsets.UTF_8)
        zip.write(bytes, 0, minOf(bytes.size, MAX_SINGLE_TEXT_BYTES.toInt()))
        zip.closeEntry()
    }

    private fun addSanitizedFile(zip: ZipOutputStream, name: String, source: File) {
        zip.putNextEntry(ZipEntry(name))
        var writtenBytes = 0L
        source.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                if (writtenBytes >= MAX_SINGLE_TEXT_BYTES) return@forEach
                val bytes = (redact(line) + "\n").toByteArray(Charsets.UTF_8)
                val remaining = MAX_SINGLE_TEXT_BYTES - writtenBytes
                val count = minOf(bytes.size.toLong(), remaining).toInt()
                zip.write(bytes, 0, count)
                writtenBytes += count
            }
        }
        zip.closeEntry()
    }

    private suspend fun uploadArchive(
        context: Context,
        archive: File,
        reason: String
    ): DiagnosticUploadResult {
        val token = BuildConfig.DIAGNOSTIC_UPLOAD_TOKEN.trim()
        if (token.isEmpty()) {
            throw IOException("未配置 GitHub Token（local.properties 中 diagnostic.upload.token）")
        }
        val files = buildGistFiles(archive)
        val description =
            "BydAuto 诊断日志 · ${Build.MANUFACTURER} ${Build.MODEL} · " +
                "v${BuildConfig.VERSION_NAME} · $reason · " +
                "logcat 最近${LOGCAT_RECENT_MINUTES}分钟(全系统)，" +
                "runtime__logcat.txt.gz.base64 解压: base64 -d | gunzip"
        val payload = JSONObject()
            .put("description", description)
            .put("public", false)
            .put("files", files)
            .toString()
        val bytes = payload.toByteArray(Charsets.UTF_8)
        if (bytes.size > GIST_MAX_BODY_BYTES) {
            throw IOException("诊断日志过大，无法上传到 GitHub Gist")
        }

        val connection = (URL(GIST_ENDPOINT).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "POST"
            doOutput = true
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty(
                "User-Agent",
                "HuberyBYDAuto/${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            )
        }

        try {
            connection.outputStream.use { output ->
                output.write(bytes)
                output.flush()
            }
            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val responseBody = stream
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            if (responseCode != HttpURLConnection.HTTP_CREATED &&
                responseCode != HttpURLConnection.HTTP_OK
            ) {
                val message = runCatching {
                    JSONObject(responseBody).optString("message")
                }.getOrNull().orEmpty().trim()
                throw IOException(
                    when (responseCode) {
                        401 -> "GitHub Token 无效或已过期"
                        403 -> message.takeIf { it.isNotEmpty() }?.let {
                            "GitHub 拒绝上传：$it"
                        } ?: "GitHub 拒绝上传（Token 缺少 gist 权限或触发限流）"
                        422 -> message.takeIf { it.isNotEmpty() } ?: "诊断内容被 GitHub 拒绝"
                        else -> message.takeIf { it.isNotEmpty() } ?: "GitHub 返回 $responseCode"
                    }
                )
            }
            val payloadJson = JSONObject(responseBody)
            val gistId = payloadJson.optString("id").ifBlank {
                payloadJson.optString("html_url")
            }
            if (gistId.isBlank()) {
                throw IOException("GitHub 未返回 Gist 编号")
            }
            val htmlUrl = payloadJson.optString("html_url").ifBlank { gistId }
            FileLogger.i(TAG, "Diagnostic upload succeeded gist=$htmlUrl")
            return DiagnosticUploadResult.Success(
                reportId = gistId,
                uploadedAt = payloadJson.optString("updated_at").ifBlank { isoTimestamp() }
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun buildGistFiles(archive: File): JSONObject {
        val files = JSONObject()
        var totalChars = 0
        ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory }
                .sortedBy { it.name }
                .toList()
            for (entry in entries) {
                if (totalChars >= GIST_MAX_TOTAL_CHARS) break
                val limit = minOf(
                    GIST_MAX_FILE_CHARS.toLong(),
                    (GIST_MAX_TOTAL_CHARS - totalChars).toLong(),
                    GIST_MAX_SOURCE_BYTES_PER_ENTRY
                ).toInt()
                val text = readZipEntryText(zip, entry, limit)
                val fileName = entry.name.replace("/", "__").ifBlank { "content.txt" }
                files.put(
                    fileName,
                    JSONObject().put("content", text.ifEmpty { "(empty)" })
                )
                totalChars += text.length
                // 明文 logcat 可能受单文件字符上限截断，附一份完整 gzip+Base64 压缩副本
                if (entry.name == "runtime/logcat.txt") {
                    val full = readZipEntryText(zip, entry, MAX_SINGLE_TEXT_BYTES.toInt())
                    val compressed = gzipBase64Bounded(full, GIST_MAX_FILE_CHARS)
                    if (compressed.isNotEmpty()) {
                        files.put(
                            "runtime__logcat.txt.gz.base64",
                            JSONObject().put("content", compressed)
                        )
                        totalChars += compressed.length
                    }
                }
            }
        }
        if (files.length() == 0) {
            files.put("diagnostic.txt", JSONObject().put("content", "(empty diagnostic archive)"))
        }
        return files
    }

    private fun readZipEntryText(zip: ZipFile, entry: ZipEntry, maxChars: Int): String {
        return zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
            val builder = StringBuilder()
            val buffer = CharArray(8192)
            while (builder.length < maxChars) {
                val want = minOf(buffer.size, maxChars - builder.length)
                val read = reader.read(buffer, 0, want)
                if (read < 0) break
                builder.append(buffer, 0, read)
            }
            val truncated = reader.read() >= 0
            if (truncated) {
                val marker = "…(truncated, showing tail)\n"
                val budget = maxOf(0, maxChars - marker.length)
                marker + builder.toString().takeLast(budget)
            } else {
                builder.toString()
            }
        }
    }

    private fun redact(value: String): String {
        return value
            .replace(
                Regex("(?i)(password|passwd|token|authorization|secret)(\\s*[:=]\\s*)[^\\s,;]+"),
                "$1$2[REDACTED]"
            )
            .replace(
                Regex("(?i)\\b(?:[0-9A-F]{2}:){5}[0-9A-F]{2}\\b"),
                "[MAC]"
            )
            .replace(
                Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b"),
                "[IP]"
            )
    }

    private fun isoTimestamp(): String {
        return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
    }
}
