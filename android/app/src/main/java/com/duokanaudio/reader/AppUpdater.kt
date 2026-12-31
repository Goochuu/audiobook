package com.duokanaudio.reader

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AppUpdater(
    private val context: Context,
    private val bookEngine: BookEngine,
    private val onRequestInstallApk: (File) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val cancelFlag = AtomicBoolean(false)

    @Volatile private var status: String = "idle" // idle | checking | available | up_to_date | downloading | ready | error
    @Volatile private var hasUpdate: Boolean = false
    @Volatile private var latestVersion: String = ""
    @Volatile private var releaseName: String = ""
    @Volatile private var releaseNotes: String = ""
    @Volatile private var publishedAt: String = ""
    @Volatile private var htmlUrl: String = ""
    @Volatile private var apkName: String = ""
    @Volatile private var apkSize: Long = 0L
    @Volatile private var downloadUrl: String = ""
    @Volatile private var downloadedBytes: Long = 0L
    @Volatile private var totalBytes: Long = 0L
    @Volatile private var pct: Int = 0
    @Volatile private var downloadedFilePath: String = ""
    @Volatile private var errorMsg: String = ""

    companion object {
        const val DEFAULT_REPO = "Goochuu/audiobook"

        fun normalizeVersion(raw: String): String {
            return raw.trim().removePrefix("v").removePrefix("V").trim()
        }

        /**
         * 语义化版本号对比：若 latest > current 返回 > 0，相等返回 0，否则 < 0。
         */
        fun compareVersions(latestRaw: String, currentRaw: String): Int {
            val a = normalizeVersion(latestRaw).split('.', '-', '_').mapNotNull { it.toIntOrNull() }
            val b = normalizeVersion(currentRaw).split('.', '-', '_').mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                val va = if (i < a.size) a[i] else 0
                val vb = if (i < b.size) b[i] else 0
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        fun normalizeRepoSlug(raw: String): String {
            val trimmed = raw.trim()
                .removePrefix("https://github.com/")
                .removePrefix("http://github.com/")
                .removePrefix("github.com/")
                .removeSuffix(".git")
                .trim('/')
            val parts = trimmed.split('/')
            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                throw BookToolException("GitHub 仓库格式不正确，请填如 Goochuu/audiobook")
            }
            val safeRe = Regex("^[A-Za-z0-9_.-]+$")
            if (!safeRe.matches(parts[0]) || !safeRe.matches(parts[1])) {
                throw BookToolException("GitHub 仓库名包含非法字符。")
            }
            return "${parts[0]}/${parts[1]}"
        }

        fun applyOptionalProxy(rawUrl: String, proxyPrefix: String): String {
            val p = proxyPrefix.trim()
            if (p.isEmpty()) return rawUrl
            if (!p.startsWith("http://", true) && !p.startsWith("https://", true)) {
                throw BookToolException("加速前缀必须以 http:// 或 https:// 开头。")
            }
            val normalized = if (p.endsWith("/")) p else "$p/"
            return normalized + rawUrl
        }
    }

    private fun getPackageInfo(): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getCurrentVersionName(): String = getPackageInfo()?.versionName ?: "1.0.0"

    fun getCurrentVersionCode(): Long = getPackageInfo()?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 1L

    fun snapshotJson(): JSONObject = synchronized(lock) {
        val cfg = bookEngine.loadConfig()
        val readyFile = if (downloadedFilePath.isNotBlank()) File(downloadedFilePath) else null
        JSONObject()
            .put("current_version", getCurrentVersionName())
            .put("current_version_code", getCurrentVersionCode())
            .put("github_repo", cfg.optString("github_repo", DEFAULT_REPO))
            .put("github_proxy", cfg.optString("github_proxy", ""))
            .put("status", status)
            .put("has_update", hasUpdate)
            .put("latest_version", latestVersion)
            .put("release_name", releaseName)
            .put("release_notes", releaseNotes)
            .put("published_at", publishedAt)
            .put("html_url", htmlUrl)
            .put("apk_name", apkName)
            .put("apk_size", apkSize)
            .put("download_url", downloadUrl)
            .put("downloaded_bytes", downloadedBytes)
            .put("total_bytes", totalBytes)
            .put("pct", pct)
            .put("apk_ready", readyFile?.exists() == true && readyFile.length() > 100_000L)
            .put("error", errorMsg)
    }

    fun checkLatestRelease(repoOverride: String? = null, proxyOverride: String? = null): JSONObject {
        val cfg = bookEngine.loadConfig()
        val repo = normalizeRepoSlug(repoOverride?.takeIf { it.isNotBlank() } ?: cfg.optString("github_repo", DEFAULT_REPO))
        val proxy = (proxyOverride ?: cfg.optString("github_proxy", "")).trim()
        val currentVer = getCurrentVersionName()

        synchronized(lock) {
            status = "checking"
            errorMsg = ""
        }

        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 20000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DuokanAudioAndroid/$currentVer")
        }

        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val rawText = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()

            if (code == 404) {
                synchronized(lock) {
                    status = "up_to_date"
                    hasUpdate = false
                    latestVersion = currentVer
                    errorMsg = "该仓库还没有发布任何 GitHub Release（等你上传第一个 Release 并附上 .apk 后就能检测更新）。"
                }
                return snapshotJson()
            }
            if (code !in 200..299) {
                val hint = when (code) {
                    403 -> "（GitHub 访问受限或触发匿名限流，请稍后再试）"
                    else -> ""
                }
                throw BookToolException("检查更新失败（HTTP $code）$hint")
            }

            val rel = JSONObject(rawText)
            val tag = normalizeVersion(rel.optString("tag_name", ""))
            val rName = rel.optString("name", "").ifBlank { "v$tag" }
            val rNotes = rel.optString("body", "").trim()
            val pub = rel.optString("published_at", "").take(10)
            val pageUrl = rel.optString("html_url", "https://github.com/$repo/releases")

            var pickedName = ""
            var pickedUrl = ""
            var pickedSize = 0L
            val assets = rel.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val aName = a.optString("name", "")
                    if (aName.lowercase(Locale.ROOT).endsWith(".apk")) {
                        val aUrl = a.optString("browser_download_url", "")
                        if (pickedUrl.isEmpty() || aName.contains("听书")) {
                            pickedName = aName
                            pickedUrl = aUrl
                            pickedSize = a.optLong("size", 0L)
                        }
                    }
                }
            }

            val newer = tag.isNotEmpty() && compareVersions(tag, currentVer) > 0
            val existingFile = File(File(context.cacheDir, "updates"), "update_${BookEngine.sanitizeFilename(tag, "latest")}.apk")
            val alreadyDownloaded = newer && existingFile.exists() && (pickedSize <= 0L || existingFile.length() == pickedSize)

            synchronized(lock) {
                latestVersion = tag.ifEmpty { currentVer }
                releaseName = rName
                releaseNotes = rNotes
                publishedAt = pub
                htmlUrl = pageUrl
                apkName = pickedName
                apkSize = pickedSize
                downloadUrl = pickedUrl
                hasUpdate = newer
                if (alreadyDownloaded) {
                    downloadedFilePath = existingFile.absolutePath
                    downloadedBytes = existingFile.length()
                    totalBytes = existingFile.length()
                    pct = 100
                    status = "ready"
                } else {
                    status = if (newer) "available" else "up_to_date"
                    pct = 0
                }
                errorMsg = if (newer && pickedUrl.isEmpty()) {
                    "检测到新版本 v$tag，但该 Release 下还没上传 .apk 安装包文件。"
                } else ""
            }
            // 同时记住用户手动输入的仓库和代理
            if (repoOverride != null || proxyOverride != null) {
                bookEngine.saveConfig(
                    JSONObject()
                        .put("github_repo", repo)
                        .put("github_proxy", proxy)
                )
            }
            return snapshotJson()
        } catch (e: BookToolException) {
            synchronized(lock) {
                status = "error"
                errorMsg = e.message ?: "检查更新失败"
            }
            throw e
        } catch (e: Exception) {
            val msg = "连接 GitHub 失败（请检查网络，国内网络偶尔波动可稍后重试）：${e.message}"
            synchronized(lock) {
                status = "error"
                errorMsg = msg
            }
            throw BookToolException(msg)
        } finally {
            conn.disconnect()
        }
    }

    fun startDownloadAndInstall(proxyOverride: String? = null) {
        val (targetUrl, verTag, expectedSize) = synchronized(lock) {
            if (status == "downloading") throw BookToolException("正在下载更新包，请稍候。")
            if (downloadUrl.isBlank()) throw BookToolException("请先点「检查更新」，且确保 Release 中已附上 .apk 文件。")
            Triple(downloadUrl, latestVersion.ifBlank { "latest" }, apkSize)
        }

        val cfg = bookEngine.loadConfig()
        val proxy = (proxyOverride ?: cfg.optString("github_proxy", "")).trim()
        val finalUrl = applyOptionalProxy(targetUrl, proxy)

        cancelFlag.set(false)
        synchronized(lock) {
            status = "downloading"
            downloadedBytes = 0L
            totalBytes = expectedSize
            pct = 1
            errorMsg = ""
        }

        executor.submit {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeVer = BookEngine.sanitizeFilename(verTag, "latest")
            val finalFile = File(updatesDir, "update_$safeVer.apk")
            val tmpFile = File(updatesDir, "update_$safeVer.tmp")

            var conn: HttpURLConnection? = null
            try {
                // 手动跟随重定向（兼容 GitHub CDN 302 跳转）
                var currentUrl = finalUrl
                var redirects = 0
                while (redirects < 6) {
                    conn?.disconnect()
                    val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15000
                        readTimeout = 45000
                        setRequestProperty("User-Agent", "DuokanAudioAndroid/${getCurrentVersionName()}")
                    }
                    conn = c
                    val code = c.responseCode
                    if (code in 300..399) {
                        val loc = c.getHeaderField("Location") ?: break
                        currentUrl = URL(URL(currentUrl), loc).toString()
                        redirects += 1
                        continue
                    }
                    if (code !in 200..299) {
                        throw BookToolException("下载安装包失败（HTTP $code），如国内直连较慢可填写加速前缀重试。")
                    }
                    break
                }

                val activeConn = conn ?: throw BookToolException("下载连接初始化失败。")
                val contentLen = if (activeConn.contentLengthLong > 0L) activeConn.contentLengthLong else expectedSize
                synchronized(lock) { totalBytes = contentLen }

                activeConn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var copied = 0L
                        while (true) {
                            if (cancelFlag.get()) {
                                throw BookToolException("已取消下载。")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            copied += n
                            val progressPct = if (contentLen > 0L) {
                                ((copied * 100L) / contentLen).toInt().coerceIn(1, 99)
                            } else 50
                            synchronized(lock) {
                                downloadedBytes = copied
                                pct = progressPct
                            }
                        }
                    }
                }

                // 简单校验：必须大于 300 KB 且是标准 APK/ZIP 文件头（PK\x03\x04）
                if (!tmpFile.exists() || tmpFile.length() < 300_000L) {
                    throw BookToolException("下载的安装包不完整（文件过小），请检查网络或加速代理后重试。")
                }
                val header = ByteArray(4)
                tmpFile.inputStream().use { it.read(header) }
                if (!(header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte())) {
                    throw BookToolException("下载到的内容不是有效的 APK 安装包（可能被代理页拦截），请清空加速前缀或更换代理重试。")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }

                synchronized(lock) {
                    downloadedFilePath = finalFile.absolutePath
                    downloadedBytes = finalFile.length()
                    totalBytes = finalFile.length()
                    pct = 100
                    status = "ready"
                    errorMsg = ""
                }
                onRequestInstallApk(finalFile)
            } catch (e: Exception) {
                tmpFile.delete()
                synchronized(lock) {
                    status = if (cancelFlag.get()) "available" else "error"
                    errorMsg = if (cancelFlag.get()) "" else (e.message ?: "下载安装包失败")
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    fun cancelDownload() {
        cancelFlag.set(true)
    }

    fun triggerInstallReadyApk() {
        val file = synchronized(lock) {
            if (downloadedFilePath.isBlank()) null else File(downloadedFilePath)
        }
        if (file == null || !file.exists() || file.length() < 300_000L) {
            throw BookToolException("尚未下载好更新安装包，请先点「下载并安装」。")
        }
        onRequestInstallApk(file)
    }

    fun shutdown() {
        cancelFlag.set(true)
        executor.shutdownNow()
    }
}
