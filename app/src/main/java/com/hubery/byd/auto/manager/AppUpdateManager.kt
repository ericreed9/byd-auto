package com.hubery.byd.auto.manager

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.hubery.byd.auto.BuildConfig
import com.hubery.byd.auto.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class AppRelease(
    val versionCode: Int,
    val versionName: String,
    val changelog: String,
    val force: Boolean,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val publishedAt: String
)

sealed interface UpdateCheckResult {
    data class Available(val release: AppRelease) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val message: String, val cause: Throwable? = null) : UpdateCheckResult
}

/** 升级服务（GitHub Releases）连通状态，供全局状态胶囊展示。 */
enum class UpdateServerStatus {
    UNKNOWN,
    CHECKING,
    ONLINE,
    UNAVAILABLE
}

/**
 * 通过 GitHub Releases API 检查并下载新版本。
 * 仓库由 BuildConfig.GITHUB_REPO 决定（默认 ericreed9/byd-auto）。
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private val GITHUB_REPO = BuildConfig.GITHUB_REPO.trim().trim('/')
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000
    private const val MAX_APK_BYTES = 350L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5

    private val ALLOWED_DOWNLOAD_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    /** 最近一次升级服务连通状态（内存态，进程级）。 */
    @Volatile
    var lastServerStatus: UpdateServerStatus = UpdateServerStatus.UNKNOWN

    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var probeStarted = false

    /** 进程内首次启动时后台探测一次升级服务连通性，供全局状态胶囊显示。 */
    fun ensureServerProbed() {
        synchronized(this) {
            if (probeStarted) return
            probeStarted = true
        }
        lastServerStatus = UpdateServerStatus.CHECKING
        probeScope.launch {
            lastServerStatus = when (checkForUpdate()) {
                is UpdateCheckResult.Failed -> UpdateServerStatus.UNAVAILABLE
                else -> UpdateServerStatus.ONLINE
            }
        }
    }

    suspend fun checkForUpdate(): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (GITHUB_REPO.isBlank() || !GITHUB_REPO.contains('/')) {
            return@withContext UpdateCheckResult.Failed("未配置 GitHub 仓库")
        }
        val endpoint = URL("https://api.github.com/repos/$GITHUB_REPO/releases/latest")

        try {
            val connection = openConnection(endpoint, READ_TIMEOUT_MS)
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            try {
                val responseCode = connection.responseCode
                if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withContext UpdateCheckResult.Failed("GitHub 仓库暂无 Release 发布")
                }
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext UpdateCheckResult.Failed(
                        githubErrorMessage(connection, responseCode)
                    )
                }

                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
                val root = JSONObject(body)
                val release = parseGithubRelease(root)
                if (release == null) {
                    UpdateCheckResult.UpToDate
                } else {
                    UpdateCheckResult.Available(release)
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to check app update", e)
            UpdateCheckResult.Failed(e.message ?: "无法连接 GitHub 升级服务", e)
        }
    }

    suspend fun downloadUpdate(
        context: Context,
        release: AppRelease,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var partial: File? = null
        var activeConnection: HttpURLConnection? = null
        try {
            val target = downloadedApk(context, release.versionCode)
            val dir = target.parentFile
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                throw IOException("无法创建升级文件目录")
            }
            val partFile = File(target.parentFile, "${target.name}.part").also {
                partial = it
                it.delete()
            }

            var currentUrl = validateDownloadUrl(release.apkUrl)
            var redirects = 0
            var connection: HttpURLConnection? = null
            while (true) {
                val candidate = openConnection(currentUrl, DOWNLOAD_READ_TIMEOUT_MS)
                val code = candidate.responseCode
                if (code in 300..399) {
                    val location = candidate.getHeaderField("Location")
                    candidate.disconnect()
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                        throw IOException("APK 下载重定向异常")
                    }
                    currentUrl = validateDownloadUrl(URL(currentUrl, location).toString())
                    redirects++
                    continue
                }
                connection = candidate
                activeConnection = candidate
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IOException("APK 下载失败：$code")
                }
                break
            }
            val active = connection ?: throw IOException("APK 下载连接失败")

            val responseLength = active.contentLengthLong
            val expectedLength = when {
                release.sizeBytes > 0 -> release.sizeBytes
                responseLength > 0 -> responseLength
                else -> -1L
            }
            if (expectedLength > MAX_APK_BYTES) {
                throw IOException("APK 文件超过允许大小")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            active.inputStream.buffered(128 * 1024).use { input ->
                partFile.outputStream().buffered(128 * 1024).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        downloaded += count
                        if (downloaded > MAX_APK_BYTES) {
                            throw IOException("APK 文件超过允许大小")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        onProgress(downloaded, expectedLength)
                    }
                }
            }

            if (release.sizeBytes > 0 && downloaded != release.sizeBytes) {
                throw IOException("APK 大小不一致，请重新下载")
            }
            val actualSha256 = digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            if (release.sha256.isNotEmpty() &&
                !actualSha256.equals(release.sha256, ignoreCase = true)
            ) {
                throw IOException("APK 校验失败，请重新下载")
            }
            if (!verifyApkSignature(context, partFile)) {
                throw IOException("APK 签名校验失败，请重新下载")
            }

            target.delete()
            if (!partFile.renameTo(target)) {
                throw IOException("无法保存下载完成的 APK")
            }
            partial = null
            Result.success(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to download app update", e)
            Result.failure(e)
        } finally {
            activeConnection?.disconnect()
            partial?.delete()
        }
    }

    fun downloadedApk(context: Context, versionCode: Int): File {
        val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "updates")
        return File(directory, "hubery-update-$versionCode.apk")
    }

    /**
     * 解析 GitHub Release。若版本不高于当前版本返回 null。
     * 标签形如 v2.0.2 或 2.0.2（可带额外后缀），versionCode 按 major*10000+minor*100+patch 推导。
     */
    private fun parseGithubRelease(json: JSONObject): AppRelease? {
        val tag = json.optString("tag_name").trim()
        val versionName = extractVersionName(tag)
        val versionCode = versionCodeFromName(versionName)
        if (versionName.isEmpty() || versionCode <= 0) {
            throw IOException("Release 标签版本号无法识别：$tag")
        }
        if (versionCode <= BuildConfig.VERSION_CODE) {
            return null
        }

        val assets = json.optJSONArray("assets") ?: JSONArray()
        var preferred: JSONObject? = null
        var fallback: JSONObject? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (fallback == null) fallback = asset
            if (name.contains("byd-auto", ignoreCase = true) ||
                name.contains("bydauto", ignoreCase = true)
            ) {
                preferred = asset
                break
            }
        }
        val asset = preferred ?: fallback
            ?: throw IOException("Release $tag 未上传 APK 安装包")

        val changelog = json.optString("body").trim().ifEmpty { "新版本 $versionName" }
        val sizeBytes = asset.optLong("size", -1L)
        if (sizeBytes !in 1..MAX_APK_BYTES) {
            throw IOException("APK 大小无效")
        }
        val apkUrl = asset.optString("browser_download_url").trim()
        if (apkUrl.isEmpty()) throw IOException("APK 下载地址缺失")
        validateDownloadUrl(apkUrl)

        val digest = asset.optString("digest").trim()
        var sha256 = if (digest.startsWith("sha256:", ignoreCase = true)) {
            digest.substringAfter(':').trim().lowercase()
        } else {
            ""
        }
        if (sha256.isEmpty()) {
            sha256 = Regex("(?i)sha-?256[:：\\s]+([0-9a-f]{64})")
                .find(changelog)
                ?.groupValues
                ?.get(1)
                ?.lowercase()
                .orEmpty()
        }
        if (!sha256.matches(Regex("^[0-9a-f]{64}$"))) {
            sha256 = ""
        }

        return AppRelease(
            versionCode = versionCode,
            versionName = versionName,
            changelog = changelog,
            force = false,
            apkUrl = apkUrl,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            publishedAt = json.optString("published_at", "")
        )
    }

    private fun extractVersionName(tag: String): String {
        val trimmed = tag.trim().removePrefix("v").removePrefix("V")
        val match = Regex("^(\\d+(?:\\.\\d+){0,3})").find(trimmed) ?: return trimmed
        return match.groupValues[1]
    }

    private fun versionCodeFromName(name: String): Int {
        if (name.isBlank()) return 0
        val parts = name.split('.').map { it.toIntOrNull() ?: return 0 }
        val major = parts.getOrElse(0) { 0 }
        val minor = parts.getOrElse(1) { 0 }
        val patch = parts.getOrElse(2) { 0 }
        return major * 10000 + minor * 100 + patch
    }

    private fun validateDownloadUrl(value: String): URL {
        val url = URL(value)
        require(url.protocol == "https") { "APK 下载协议无效" }
        val host = url.host.lowercase()
        require(
            host in ALLOWED_DOWNLOAD_HOSTS || host.endsWith(".githubusercontent.com")
        ) { "APK 下载地址无效" }
        val defaultPort = 443
        require(url.port == -1 || url.port == defaultPort) { "APK 下载端口无效" }
        return url
    }

    private fun githubErrorMessage(connection: HttpURLConnection, code: Int): String {
        val body = runCatching {
            connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull().orEmpty()
        val message = runCatching { JSONObject(body).optString("message") }
            .getOrNull()
            .orEmpty()
            .trim()
        return when {
            message.isNotEmpty() -> "GitHub 返回异常：$message"
            code == 403 -> "GitHub 访问受限（可能触发限流）"
            code == 404 -> "GitHub 仓库暂无 Release 发布"
            else -> "GitHub 返回 $code"
        }
    }

    private fun verifyApkSignature(context: Context, apkFile: File): Boolean {
        val expected = BuildConfig.UPDATE_SIGNING_CERT_SHA256
            .replace(":", "")
            .replace(" ", "")
            .lowercase()

        val packageManager = context.packageManager
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNATURES
            )
        } ?: return false
        if (archiveInfo.packageName != context.packageName) return false
        if (expected.isEmpty()) return true

        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.signatures
        } ?: return false
        return signatures.any { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) } == expected
        }
    }

    private fun openConnection(url: URL, readTimeout: Int): HttpURLConnection {
        return (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            this.readTimeout = readTimeout
            requestMethod = "GET"
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty(
                "User-Agent",
                "HuberyBYDAuto/${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            )
        }
    }
}
