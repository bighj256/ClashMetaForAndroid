package com.github.kr328.clash.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.github.kr328.clash.design.model.AppUpdateInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val REPO_OWNER = "bighj256"
    private const val REPO_NAME = "ClashMetaForAndroid"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    private const val PREFS_NAME = "mymetaclash_updater"
    private const val KEY_LAST_CHECK_MS = "last_auto_check_ms"
    private const val KEY_SKIPPED_VERSION = "skipped_version"
    private const val AUTO_CHECK_COOLDOWN_MS = 10L * 60L * 1000L

    @Volatile
    private var checkedInCurrentProcess: Boolean = false

    private val DOWNLOAD_MIRROR_PREFIXES = listOf(
        "",
        "https://ghfast.top/",
        "https://gh-proxy.com/",
    )

    sealed class CheckResult {
        data class UpdateAvailable(val info: AppUpdateInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val noReleasePublished: Boolean = false) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    enum class InstallOutcome {
        Launched,
        NeedUnknownSourcesPermission,
        Failed,
    }

    fun shouldAutoCheck(context: Context): Boolean {
        if (checkedInCurrentProcess) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        return System.currentTimeMillis() - last >= AUTO_CHECK_COOLDOWN_MS
    }

    fun markAutoChecked(context: Context) {
        checkedInCurrentProcess = true
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
            .apply()
    }

    fun isVersionSkipped(context: Context, versionTag: String): Boolean {
        val skipped = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SKIPPED_VERSION, null)
        return skipped != null && normalizeVersion(skipped) == normalizeVersion(versionTag)
    }

    fun skipVersion(context: Context, versionTag: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SKIPPED_VERSION, versionTag)
            .apply()
    }

    suspend fun checkLatestRelease(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MyMetaClash-Android-Updater")
            }
            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withContext CheckResult.UpToDate(
                        currentVersion = normalizeVersion(currentVersion),
                        noReleasePublished = true,
                    )
                }
                if (code !in 200..299) {
                    return@withContext CheckResult.Error("HTTP $code")
                }

                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(body)
                val tagName = root.optString("tag_name").trim()
                if (tagName.isEmpty()) {
                    return@withContext CheckResult.UpToDate(normalizeVersion(currentVersion), noReleasePublished = true)
                }

                val latestNormalized = normalizeVersion(tagName)
                val currentNormalized = normalizeVersion(currentVersion)

                if (compareVersions(latestNormalized, currentNormalized) <= 0) {
                    return@withContext CheckResult.UpToDate(currentNormalized, noReleasePublished = false)
                }

                val title = root.optString("name").trim().ifEmpty { tagName }
                val notes = root.optString("body").trim()
                val htmlUrl = root.optString("html_url").trim().ifEmpty { RELEASES_PAGE_URL }
                val publishedAt = root.optString("published_at").trim().take(10)
                val assets = root.optJSONArray("assets") ?: JSONArray()
                val picked = pickBestApkAsset(assets)

                val info = AppUpdateInfo(
                    currentVersion = currentNormalized,
                    latestVersion = latestNormalized,
                    title = title,
                    releaseNotes = notes,
                    releasePageUrl = htmlUrl,
                    assetName = picked?.name.orEmpty(),
                    downloadUrl = picked?.downloadUrl.orEmpty(),
                    sizeBytes = picked?.sizeBytes ?: 0L,
                    matchedAbi = picked?.abiLabel.orEmpty(),
                    publishedAt = publishedAt,
                )
                CheckResult.UpdateAvailable(info)
            } finally {
                conn.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CheckResult.Error(e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    suspend fun downloadApk(
        context: Context,
        info: AppUpdateInfo,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (info.downloadUrl.isBlank()) {
            throw IOException("No APK asset URL in release")
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous cached APKs so cache never grows unbounded
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

        val safeName = info.assetName
            .ifBlank { "mymetaclash-${info.latestVersion}.apk" }
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val finalFile = File(updatesDir, safeName)
        val tmpFile = File(updatesDir, "$safeName.tmp")

        var lastError: Exception? = null
        val urls = DOWNLOAD_MIRROR_PREFIXES.map { prefix ->
            if (prefix.isEmpty()) info.downloadUrl else "$prefix${info.downloadUrl}"
        }

        for (candidateUrl in urls) {
            currentCoroutineContext().ensureActive()
            runCatching { tmpFile.delete() }
            try {
                downloadSingleUrl(
                    url = candidateUrl,
                    targetTmp = tmpFile,
                    fallbackExpectedSize = info.sizeBytes,
                    onProgress = onProgress,
                )
                if (!isValidApkZip(tmpFile)) {
                    throw IOException("Invalid APK file header")
                }
                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }
                return@withContext finalFile
            } catch (e: CancellationException) {
                runCatching { tmpFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                lastError = e
            }
        }

        throw lastError ?: IOException("Download failed")
    }

    private suspend fun downloadSingleUrl(
        url: String,
        targetTmp: File,
        fallbackExpectedSize: Long,
        onProgress: suspend (Long, Long) -> Unit,
    ) {
        var currentUrl = url
        var redirects = 0
        var conn: HttpURLConnection

        while (true) {
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "MyMetaClash-Android-Updater")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || redirects >= 6) {
                    throw IOException("Redirect failed (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            break
        }

        try {
            val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: fallbackExpectedSize
            var downloaded = 0L
            var lastEmitMs = 0L
            val buffer = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(targetTmp).use { output ->
                    onProgress(0L, contentLength)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 120L) {
                            lastEmitMs = now
                            onProgress(downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded <= 0L) {
                throw IOException("Empty download")
            }
            if (conn.contentLengthLong > 0L && downloaded < conn.contentLengthLong) {
                throw IOException("Incomplete download ($downloaded / ${conn.contentLengthLong})")
            }
            onProgress(downloaded, contentLength.coerceAtLeast(downloaded))
        } finally {
            conn.disconnect()
        }
    }

    private fun isValidApkZip(file: File): Boolean {
        if (!file.exists() || file.length() < 1024L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b0 = input.read()
                val b1 = input.read()
                b0 == 0x50 && b1 == 0x4B // "PK" ZIP magic header
            }
        }.getOrDefault(false)
    }

    fun installApk(context: Context, apkFile: File): InstallOutcome {
        if (!apkFile.exists()) return InstallOutcome.Failed

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return InstallOutcome.NeedUnknownSourcesPermission
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.update.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallOutcome.Launched
        }.getOrElse {
            InstallOutcome.Failed
        }
    }

    fun buildUnknownSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    private data class PickedAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val abiLabel: String,
    )

    private fun pickBestApkAsset(assets: JSONArray): PickedAsset? {
        val candidates = ArrayList<PickedAsset>()
        for (i in 0 until assets.length()) {
            val obj = assets.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            val url = obj.optString("browser_download_url").trim()
            if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) continue
            val size = obj.optLong("size", 0L)
            candidates.add(PickedAsset(name, url, size, ""))
        }
        if (candidates.isEmpty()) return null

        val preferredPool = candidates.filterNot { it.name.contains("debug", ignoreCase = true) }
            .ifEmpty { candidates }

        for (abi in Build.SUPPORTED_ABIS) {
            val match = preferredPool.firstOrNull { it.name.contains(abi, ignoreCase = true) }
            if (match != null) {
                return match.copy(abiLabel = abi)
            }
        }

        val universal = preferredPool.firstOrNull { it.name.contains("universal", ignoreCase = true) }
        if (universal != null) {
            return universal.copy(abiLabel = "universal")
        }

        return preferredPool.first().copy(abiLabel = "APK")
    }

    fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        val match = Regex("^(\\d+(?:\\.\\d+)*)").find(trimmed)
        return match?.groupValues?.getOrNull(1) ?: trimmed
    }

    fun compareVersions(remote: String, local: String): Int {
        val rParts = normalizeVersion(remote).split('.').map { it.toIntOrNull() ?: 0 }
        val lParts = normalizeVersion(local).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }
}
