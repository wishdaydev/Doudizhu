package com.doudizhu.game.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import com.doudizhu.game.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/** 更新检测/下载源：原始 GitHub 与 gh-proxy 两路并发，最先返回的合法有效结果胜出 */
enum class UpdateSource(val label: String, val prefix: String?) {
    DIRECT("GitHub", null),
    GH_PROXY("gh-proxy.com", "https://gh-proxy.com/");

    fun resolve(url: String): String = if (prefix == null) url else prefix + url
}

/** 通过校验后的最新正式版本信息 */
data class UpdateRelease(
    val versionName: String,
    val downloadUrl: String,
    val source: UpdateSource,
    val displayNotes: String,
    val sizeBytes: Long,
    val sha256: String?,
    val assetName: String
)

sealed class UpdateCheckResult {
    data class Available(val release: UpdateRelease) : UpdateCheckResult()
    object UpToDate : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
    object Cancelled : UpdateCheckResult()
}

sealed class UpdateDownloadResult {
    data class Success(val apkFile: File) : UpdateDownloadResult()
    object Cancelled : UpdateDownloadResult()
    data class Failed(val message: String) : UpdateDownloadResult()
}

enum class UpdatePhase {
    CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, VERIFYING, NEED_PERMISSION, READY, ERROR
}

data class UpdateUiState(
    val phase: UpdatePhase,
    val currentVersion: String,
    val release: UpdateRelease? = null,
    val progress: Float = -1f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val message: String = "",
    val canRetry: Boolean = false
)

object AppVersion {
    private val SEMVER = Regex("""^(\d+)\.(\d+)\.(\d+)$""")

    fun parse(name: String): Triple<Int, Int, Int>? {
        val m = SEMVER.matchEntire(name.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        val patch = m.groupValues[3].toIntOrNull() ?: return null
        return Triple(major, minor, patch)
    }

    fun isValid(name: String): Boolean = parse(name) != null

    fun isNewer(remote: String, current: String): Boolean {
        val r = parse(remote) ?: return false
        val c = parse(current) ?: return false
        return compare(r, c) > 0
    }

    private fun compare(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        if (a.second != b.second) return a.second.compareTo(b.second)
        return a.third.compareTo(b.third)
    }
}

class UpdateManager(context: Context) {

    companion object {
        private const val GITHUB_OWNER = "wishday"
        private const val GITHUB_REPO = "Doudizhu"
        private const val API_URL =
            "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
        private const val USER_AGENT = "DouDiZhu-Android/${BuildConfig.VERSION_NAME}"
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val MAX_ATTEMPTS_PER_SOURCE = 3
        private const val CHECK_TIMEOUT_MS = 45_000L
        private const val MAX_JSON_BYTES = 1_000_000
        private const val PREF_READY_RELEASE = "ready_release_json"

        private val NOTES_VERSION_RE =
            Regex("""(?im)^\s*versionName\s*:\s*v?([0-9]+\.[0-9]+\.[0-9]+)\s*$""")
        private val NOTES_SHA_LINE_RE = Regex("""(?im)^\s*sha256\s*:\s*(.*?)\s*$""")
        private val NOTES_CHANNEL_RE = Regex("""(?im)^\s*channel\s*:\s*([A-Za-z0-9_-]+)\s*$""")
        private val TAG_VERSION_RE = Regex("""^v?([0-9]+\.[0-9]+\.[0-9]+)$""")
        private val TITLE_VERSION_RE =
            Regex("""(?i)DouDiZhu\s+v?([0-9]+\.[0-9]+\.[0-9]+)(?![0-9A-Za-z._-])""")
        private val APK_NAME_RE = Regex("""^DouDiZhu-.*\.apk$""", RegexOption.IGNORE_CASE)
        private val SHA256_RE = Regex("""^[0-9a-fA-F]{64}$""")
        private val META_LINE_RE =
            Regex("""(?i)^\s*(versionName|versionCode|channel|commit|sha256)\s*:""")
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var closed = false

    @Volatile
    private var activeCheckCancelled: AtomicBoolean? = null

    @Volatile
    private var activeCheckThread: Thread? = null

    @Volatile
    private var activeDownloadCancelled: AtomicBoolean? = null

    @Volatile
    private var activeDownloadConnection: HttpURLConnection? = null

    /** 串行化下载 token 与连接句柄的切换，避免取消后立即重试时旧线程覆盖/清空新连接的引用 */
    private val downloadLock = Any()

    init {
        // 清理上次进程异常退出遗留的临时下载文件
        try {
            File(appContext.filesDir, "updates")
                .listFiles()
                ?.filter { it.name.endsWith(".apk.part") }
                ?.forEach { it.delete() }
        } catch (_: Throwable) {}
    }

    fun isVersionSkipped(versionName: String): Boolean =
        prefs.getString("skipped_version", "") == versionName

    fun skipVersion(versionName: String) {
        prefs.edit().putString("skipped_version", versionName).apply()
    }

    /** 已校验更新包固定保存位置（后台下载完成后持久化，重启应用仍可提示安装） */
    fun readyApkFile(): File = File(File(appContext.filesDir, "updates"), "update.apk")

    private fun serializeRelease(release: UpdateRelease): String {
        val obj = JSONObject()
        obj.put("versionName", release.versionName)
        obj.put("downloadUrl", release.downloadUrl)
        obj.put("source", release.source.name)
        obj.put("displayNotes", release.displayNotes)
        obj.put("sizeBytes", release.sizeBytes)
        obj.put("sha256", release.sha256 ?: JSONObject.NULL)
        obj.put("assetName", release.assetName)
        return obj.toString()
    }

    private fun deserializeRelease(raw: String): UpdateRelease? {
        return try {
            val obj = JSONObject(raw)
            val versionName = obj.optString("versionName", "").trim()
            if (!AppVersion.isValid(versionName)) return null
            val source = UpdateSource.values().firstOrNull { it.name == obj.optString("source") } ?: return null
            val downloadUrl = obj.optString("downloadUrl", "")
            val uri = Uri.parse(downloadUrl)
            if (uri.scheme != "https" || uri.host != "github.com" ||
                !uri.path.orEmpty().startsWith("/$GITHUB_OWNER/$GITHUB_REPO/releases/download/")
            ) return null
            val sha256 = if (obj.isNull("sha256")) null else {
                obj.optString("sha256", "").takeIf { SHA256_RE.matches(it) }
                    ?: return null
            }
            UpdateRelease(
                versionName = versionName,
                downloadUrl = downloadUrl,
                source = source,
                displayNotes = obj.optString("displayNotes", ""),
                sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                sha256 = sha256,
                assetName = obj.optString("assetName", "")
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveReadyUpdate(release: UpdateRelease) {
        try {
            prefs.edit().putString(PREF_READY_RELEASE, serializeRelease(release)).commit()
        } catch (_: Throwable) {}
    }

    /** 清除已下载更新包及其持久化信息（安装包失效/当前版本已不低于该版本时调用） */
    fun clearReadyUpdate() {
        try {
            prefs.edit().remove(PREF_READY_RELEASE).apply()
        } catch (_: Throwable) {}
        try {
            readyApkFile().delete()
        } catch (_: Throwable) {}
    }

    /**
     * 启动时恢复上次已校验通过的更新包：
     * 校验版本仍高于当前应用、文件存在、大小/SHA-256/APK 信息与签名一致后回调 release，
     * 否则清理失效缓存并回调 null。回调切回主线程。
     */
    fun restoreReadyUpdate(callback: (UpdateRelease?) -> Unit) {
        val thread = Thread {
            val release = try {
                loadReadyRelease()
            } catch (_: Throwable) {
                clearReadyUpdate()
                null
            }
            if (!closed) {
                mainHandler.post { if (!closed) callback(release) }
            }
        }
        thread.name = "update-restore"
        thread.isDaemon = true
        thread.start()
    }

    private fun loadReadyRelease(): UpdateRelease? {
        val raw = prefs.getString(PREF_READY_RELEASE, null)
        if (raw.isNullOrBlank()) {
            // 没有元数据的残留 update.apk 无法确认来源，直接清理
            try {
                readyApkFile().takeIf { it.exists() }?.delete()
            } catch (_: Throwable) {}
            return null
        }
        val release = deserializeRelease(raw)
        if (release == null || !AppVersion.isNewer(release.versionName, BuildConfig.VERSION_NAME)) {
            clearReadyUpdate()
            return null
        }
        val file = readyApkFile()
        try {
            if (!file.exists() || file.length() <= 0L) throw IOException("安装包不存在")
            if (release.sizeBytes > 0L && file.length() != release.sizeBytes) {
                throw IOException("安装包大小校验失败")
            }
            release.sha256?.let { expected ->
                val actual = sha256File(file)
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw IOException("安装包校验失败（SHA-256 不匹配）")
                }
            }
            verifyApk(file, release)
            return release
        } catch (_: Throwable) {
            clearReadyUpdate()
            return null
        }
    }

    /**
     * 原始 GitHub 与 gh-proxy 两路并发请求最新正式 Release：
     * 每个源最多尝试 3 次，非法/错误响应一律忽略并重试；取最先返回的合法有效值。
     */
    fun checkForUpdate(callback: (UpdateCheckResult) -> Unit) {
        val cancelled = AtomicBoolean(false)
        val thread = Thread {
            val result = try {
                val release = fetchLatestRelease(cancelled)
                if (cancelled.get()) {
                    UpdateCheckResult.Cancelled
                } else if (AppVersion.isNewer(release.versionName, BuildConfig.VERSION_NAME)) {
                    UpdateCheckResult.Available(release)
                } else {
                    UpdateCheckResult.UpToDate
                }
            } catch (_: CancellationException) {
                UpdateCheckResult.Cancelled
            } catch (t: Throwable) {
                if (cancelled.get()) UpdateCheckResult.Cancelled
                else UpdateCheckResult.Failed(friendlyErrorMessage(t))
            }
            if (!closed) {
                mainHandler.post { if (!closed) callback(result) }
            }
        }
        activeCheckCancelled = cancelled
        activeCheckThread = thread
        thread.name = "update-check"
        thread.isDaemon = true
        thread.start()
    }

    /** 取消正在进行的更新检测（含挂起的多源请求）；已取消的检测不会再触发 UI 流程 */
    fun cancelCheck() {
        activeCheckCancelled?.set(true)
        activeCheckThread?.interrupt()
    }

    private fun fetchLatestRelease(cancelled: AtomicBoolean): UpdateRelease {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
        val sources = UpdateSource.values().toList()
        val pool = Executors.newFixedThreadPool(sources.size) { r ->
            Thread(r, "update-source").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<UpdateRelease>(pool)
        val futures = ArrayList<java.util.concurrent.Future<UpdateRelease>>(sources.size)
        for (source in sources) {
            futures += completion.submit(Callable {
                var lastError: Throwable? = null
                for (attempt in 1..MAX_ATTEMPTS_PER_SOURCE) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted) {
                        throw CancellationException()
                    }
                    var conn: HttpURLConnection? = null
                    try {
                        conn = openApiConnection(source.resolve(API_URL))
                        val body = readLimitedText(conn, MAX_JSON_BYTES)
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw CancellationException()
                        }
                        // 校验与版本号解析都在任务内完成；非法/错误结果抛出异常并进入下一次重试
                        return@Callable parseLatestRelease(body, source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw CancellationException()
                        }
                        lastError = t
                        if (attempt < MAX_ATTEMPTS_PER_SOURCE) {
                            try {
                                Thread.sleep(200L)
                            } catch (_: InterruptedException) {
                                throw CancellationException()
                            }
                        }
                    } finally {
                        try { conn?.disconnect() } catch (_: Throwable) {}
                    }
                }
                throw lastError ?: IOException("更新检测失败")
            })
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CHECK_TIMEOUT_MS)
            var lastError: Throwable? = null
            for (i in sources.indices) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    throw CancellationException()
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    throw CancellationException()
                }
                try {
                    // parseLatestRelease 已在任务内完成全部合法性与版本号校验
                    return future.get()
                } catch (e: ExecutionException) {
                    lastError = e.cause ?: e
                } catch (_: CancellationException) {
                    // 本任务被取消，继续等待其它源
                }
            }
            throw lastError ?: IOException("更新检测超时，请稍后重试")
        } catch (e: InterruptedException) {
            throw CancellationException()
        } finally {
            futures.forEach { it.cancel(true) }
            pool.shutdownNow()
        }
    }

    private fun openApiConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    private fun openDownloadConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept", "application/octet-stream")
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    private fun readLimitedText(conn: HttpURLConnection, maxBytes: Int): String {
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            throw IOException("HTTP $code")
        }
        val out = ByteArrayOutputStream()
        conn.inputStream.use { input ->
            val buf = ByteArray(8 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > maxBytes) throw IOException("响应数据过大")
                out.write(buf, 0, n)
            }
        }
        return out.toString("UTF-8")
    }

    /** 解析并严格校验最新 Release；校准后的 source 决定后续下载使用的代理前缀 */
    private fun parseLatestRelease(body: String, source: UpdateSource): UpdateRelease {
        val obj = try {
            JSONObject(body)
        } catch (_: Throwable) {
            throw IOException("响应不是合法 JSON")
        }
        if (obj.optBoolean("draft", false)) throw IOException("草稿版本不参与更新")
        if (obj.optBoolean("prerelease", false)) throw IOException("beta 版本不参与更新")

        val notes = obj.optString("body", "")
        val channel = NOTES_CHANNEL_RE.find(notes)?.groupValues?.get(1)?.lowercase()
        if (channel != null && channel != "stable") {
            throw IOException("beta 版本不参与更新")
        }

        val tag = obj.optString("tag_name", "")
        val title = obj.optString("name", "")
        val versionName = extractVersionName(notes, tag, title)
            ?: throw IOException("未找到有效的正式版本版本号")
        if (!AppVersion.isValid(versionName)) {
            throw IOException("版本号格式不合法")
        }

        val shaLine = NOTES_SHA_LINE_RE.find(notes)
        val sha256 = if (shaLine != null) {
            val raw = shaLine.groupValues[1].trim()
            if (!SHA256_RE.matches(raw)) throw IOException("sha256 校验值格式不合法")
            raw.lowercase()
        } else null

        val assets = obj.optJSONArray("assets") ?: throw IOException("响应缺少安装包信息")
        var chosen: JSONObject? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            if (APK_NAME_RE.matches(name)) {
                chosen = asset
                break
            }
        }
        val asset = chosen ?: throw IOException("未找到有效的 APK 安装包")
        val assetName = asset.optString("name", "")
        val downloadUrl = asset.optString("browser_download_url", "")
        val uri = Uri.parse(downloadUrl)
        if (uri.scheme != "https" ||
            uri.host != "github.com" ||
            !uri.path.orEmpty().startsWith("/$GITHUB_OWNER/$GITHUB_REPO/releases/download/")
        ) {
            throw IOException("安装包下载地址不合法")
        }
        val size = asset.optLong("size", 0L)
        if (size < 0L) throw IOException("安装包大小不合法")

        val displayNotes = notes.lineSequence()
            .filterNot { META_LINE_RE.containsMatchIn(it) }
            .joinToString("\n")
            .trim()

        return UpdateRelease(
            versionName = versionName,
            downloadUrl = downloadUrl,
            source = source,
            displayNotes = displayNotes,
            sizeBytes = size,
            sha256 = sha256,
            assetName = assetName
        )
    }

    private fun extractVersionName(notes: String, tag: String, title: String): String? {
        NOTES_VERSION_RE.find(notes)?.groupValues?.get(1)?.let { return it }
        TAG_VERSION_RE.matchEntire(tag.trim())?.groupValues?.get(1)?.let { return it }
        TITLE_VERSION_RE.find(title)?.groupValues?.get(1)?.let { return it }
        return null
    }

    /**
     * 下载并校验更新包。下载地址基于检测阶段胜出的那个源构造（代理源会加对应前缀）。
     * 回调均切回主线程；取消/关闭后不会再投递结果。
     */
    fun downloadAndVerify(
        release: UpdateRelease,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        onVerifying: () -> Unit,
        onResult: (UpdateDownloadResult) -> Unit
    ) {
        cancelDownload()
        val cancelled = AtomicBoolean(false)
        synchronized(downloadLock) {
            activeDownloadCancelled = cancelled
        }

        val thread = Thread {
            var conn: HttpURLConnection? = null
            // 每次下载使用独立临时文件，避免取消后立即重试时新旧线程互相删除/覆盖 part 文件
            val part = File(File(appContext.filesDir, "updates"), "update-${System.nanoTime()}.apk.part")
            val finalFile = File(File(appContext.filesDir, "updates"), "update.apk")
            fun isActive(): Boolean = !closed && activeDownloadCancelled === cancelled && !cancelled.get()

            try {
                if (!isActive()) throw CancellationException()
                val url = release.source.resolve(release.downloadUrl)
                if (Uri.parse(url).scheme != "https") throw IOException("下载地址不合法")
                conn = openDownloadConnection(url)
                synchronized(downloadLock) {
                    // 打开连接期间可能已被取消或已被新的下载取代，此时丢弃旧连接
                    if (!isActive()) throw CancellationException()
                    activeDownloadConnection = conn
                }
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) throw IOException("下载失败（HTTP $code）")
                val contentLength = conn.contentLengthLong
                val total = if (contentLength > 0) contentLength else release.sizeBytes

                part.parentFile?.mkdirs()
                if (part.exists()) part.delete()

                var downloaded = 0L
                var lastReportTime = 0L
                var lastReportBytes = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            if (!isActive()) throw CancellationException()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (release.sizeBytes > 0L && downloaded + n > release.sizeBytes) {
                                throw IOException("安装包大小超出预期")
                            }
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportTime >= 120L || downloaded - lastReportBytes >= 256 * 1024) {
                                lastReportTime = now
                                lastReportBytes = downloaded
                                val d = downloaded
                                if (isActive()) {
                                    mainHandler.post {
                                        if (isActive()) onProgress(d, total)
                                    }
                                }
                            }
                        }
                        out.flush()
                    }
                }
                if (!isActive()) throw CancellationException()

                if (isActive()) {
                    mainHandler.post { if (isActive()) onVerifying() }
                }

                if (release.sizeBytes > 0L && part.length() != release.sizeBytes) {
                    throw IOException("安装包大小校验失败")
                }
                if (part.length() <= 0L) throw IOException("下载文件为空")
                release.sha256?.let { expected ->
                    val actual = sha256File(part)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        throw IOException("安装包校验失败（SHA-256 不匹配）")
                    }
                }
                verifyApk(part, release)

                // 与 cancelDownload 共用锁：避免取消恰好发生在校验完成与落盘之间，
                // 导致用户已取消却仍替换旧安装包/持久化新版本信息
                synchronized(downloadLock) {
                    if (!isActive()) throw CancellationException()
                    finalFile.parentFile?.mkdirs()
                    if (finalFile.exists()) finalFile.delete()
                    if (!part.renameTo(finalFile)) {
                        part.copyTo(finalFile, overwrite = true)
                        part.delete()
                    }
                    // 先持久化已校验安装包信息，保证后台下载完成后即使进程重启也能提示安装
                    saveReadyUpdate(release)
                }
                mainHandler.post {
                    if (isActive()) onResult(UpdateDownloadResult.Success(finalFile))
                }
            } catch (_: CancellationException) {
                part.delete()
                if (!closed && activeDownloadCancelled === cancelled && cancelled.get()) {
                    mainHandler.post {
                        if (!closed && activeDownloadCancelled === cancelled) {
                            onResult(UpdateDownloadResult.Cancelled)
                        }
                    }
                }
            } catch (t: Throwable) {
                part.delete()
                if (!closed && activeDownloadCancelled === cancelled) {
                    if (cancelled.get()) {
                        // 取消时 disconnect 可能抛出 SocketException 等异常，同样需要回到取消态
                        mainHandler.post {
                            if (!closed && activeDownloadCancelled === cancelled) {
                                onResult(UpdateDownloadResult.Cancelled)
                            }
                        }
                    } else {
                        val message = friendlyErrorMessage(t)
                        mainHandler.post {
                            if (isActive()) onResult(UpdateDownloadResult.Failed(message))
                        }
                    }
                }
            } finally {
                synchronized(downloadLock) {
                    if (activeDownloadConnection === conn) activeDownloadConnection = null
                }
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
        thread.name = "update-download"
        thread.isDaemon = true
        thread.start()
    }

    fun cancelDownload() {
        val conn: HttpURLConnection?
        synchronized(downloadLock) {
            activeDownloadCancelled?.set(true)
            conn = activeDownloadConnection
            activeDownloadConnection = null
        }
        try { conn?.disconnect() } catch (_: Throwable) {}
    }

    private fun verifyApk(apkFile: File, release: UpdateRelease) {
        val pm = appContext.packageManager
        val archiveInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Throwable) {
            null
        } ?: throw IOException("安装包解析失败")
        if (archiveInfo.packageName != appContext.packageName) {
            throw IOException("安装包包名不匹配")
        }
        if (archiveInfo.versionName != release.versionName) {
            throw IOException("安装包版本号不匹配")
        }

        val archiveSigs = signatureDigests(archiveInfo)
        val installedInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Throwable) {
            throw IOException("读取当前应用签名失败")
        }
        val installedSigs = signatureDigests(installedInfo)
        if (archiveSigs.isEmpty() || installedSigs.isEmpty() || archiveSigs != installedSigs) {
            throw IOException("安装包签名校验失败")
        }
    }

    private fun signatureDigests(info: PackageInfo): Set<String> {
        var sigs: Array<Signature>? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            if (signingInfo != null) {
                val current = signingInfo.apkContentsSigners
                sigs = if (current != null && current.isNotEmpty()) {
                    current
                } else {
                    signingInfo.signingCertificateHistory
                }
            }
        }
        if (sigs == null || sigs.isEmpty()) {
            @Suppress("DEPRECATION")
            sigs = info.signatures
        }
        if (sigs == null) return emptySet()
        return sigs.map { sha256Bytes(it.toByteArray()) }.toSet()
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Android 8+ 需要「允许安装未知应用」授权；Android 7.x 直接由系统安装器处理 */
    fun needsInstallPermission(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        } catch (_: Throwable) {
            try {
                val fallback = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(fallback)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun installApk(apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        return try {
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("apk", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun shutdown() {
        closed = true
        cancelCheck()
        cancelDownload()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun friendlyErrorMessage(t: Throwable): String {
        return when (t) {
            is UnknownHostException -> "网络不可用，请检查网络连接"
            is SocketTimeoutException -> "连接超时，请稍后重试"
            is ConnectException -> "无法连接更新服务器"
            is SSLException -> "安全连接失败"
            is IOException -> t.message?.takeIf { it.isNotBlank() } ?: "网络请求失败"
            else -> "网络请求失败"
        }
    }
}
