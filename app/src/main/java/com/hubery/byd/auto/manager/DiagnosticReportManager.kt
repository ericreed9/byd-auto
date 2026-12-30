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
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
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
    private const val GIST_MAX_FILE_CHARS = 120_000
    private const val GIST_MAX_TOTAL_CHARS = 900_000
    private const val GIST_MAX_SOURCE_BYTES_PER_ENTRY = 4L * 1024L * 1024L
    private const val GIST_MAX_BODY_BYTES = 8L * 1024L * 1024L
    private const val MAX_SOURCE_BYTES = 16L * 1024L * 1024L
    private const val MAX_SINGLE_TEXT_BYTES = 4L * 1024L * 1024L
    private const val RECENT_FILE_AGE_MS = 10L * 24L * 60L * 60L * 1000L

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
                "--pid=${Process.myPid()}",
                "-t",
                "2000"
            )
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val result = StringBuilder()
                var totalBytes = 0L
                while (true) {
                    val line = reader.readLine() ?: break
                    val redacted = redact(line)
                    val lineBytes = redacted.toByteArray(Charsets.UTF_8).size + 1
                    if (totalBytes + lineBytes > MAX_SINGLE_TEXT_BYTES) break
                    result.appendLine(redacted)
                    totalBytes += lineBytes
                }
                result.toString()
            }
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroy()
            }
            output
        } catch (error: Exception) {
            "logcatUnavailable=${error.javaClass.simpleName}:${error.message}"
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
                "v${BuildConfig.VERSION_NAME} · $reason"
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
