package com.traillog.steps.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseUpdateInfo(
    val tagName: String,
    val releaseName: String,
    val downloadUrl: String,
    val htmlUrl: String,
    val assetSizeBytes: Long,
    val sha256Hex: String,
    val updatedAt: String
)

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val versionLabel: String) : AppUpdateUiState
    data class Available(val info: ReleaseUpdateInfo) : AppUpdateUiState
    data class Downloading(val info: ReleaseUpdateInfo, val progressPct: Int) : AppUpdateUiState
    data class ReadyToInstall(val info: ReleaseUpdateInfo, val apkPath: String) : AppUpdateUiState
    data class Error(val message: String) : AppUpdateUiState
}

enum class InstallLaunchResult {
    LAUNCHED,
    NEEDS_UNKNOWN_SOURCES_PERMISSION,
    MISSING_FILE
}

class AppUpdateManager(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoUpdateEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_UPDATE_ENABLED, true)

    fun setAutoUpdateEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_UPDATE_ENABLED, enabled).apply()
    }

    fun getNotifiedUpdateKey(): String = prefs.getString(KEY_NOTIFIED_UPDATE_KEY, "").orEmpty()

    fun markUpdateNotifiedForKey(key: String) {
        prefs.edit().putString(KEY_NOTIFIED_UPDATE_KEY, key).apply()
    }

    fun shouldRunAutoCheck(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isAutoUpdateEnabled()) return false
        if (!hasInternetConnection()) return false
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        return nowMs - lastCheck >= AUTO_CHECK_INTERVAL_MS
    }

    private fun hasInternetConnection(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun currentInstalledVersionLabel(): String {
        val pkg = getPackageInfoCompat()
        val vName = pkg?.versionName?.takeIf { it.isNotBlank() } ?: "1.1.0"
        return if (vName.startsWith("v", ignoreCase = true)) vName else "v$vName"
    }

    fun cleanupStaleUpdatesIfInstalled() {
        val updateDir = updatesDir()
        val apkFile = File(updateDir, UPDATE_APK_FILENAME)
        if (!apkFile.exists()) return
        val localSha = getLocalApkSha256Hex()
        val cachedSha = computeFileSha256Hex(apkFile)
        if (cachedSha.isNotEmpty() && cachedSha == localSha) {
            runCatching { apkFile.delete() }
        }
    }

    fun getCachedReadyUpdate(): AppUpdateUiState.ReadyToInstall? {
        cleanupStaleUpdatesIfInstalled()
        val existingApk = File(updatesDir(), UPDATE_APK_FILENAME)
        if (!existingApk.exists() || existingApk.length() <= 100_000L) return null
        val cachedTag = prefs.getString(KEY_CACHED_UPDATE_TAG, "").orEmpty()
        val cachedName = prefs.getString(KEY_CACHED_UPDATE_NAME, "").orEmpty()
        val cachedSha = prefs.getString(KEY_CACHED_UPDATE_SHA, "").orEmpty()
        val expectedSha = cachedSha.ifBlank { computeFileSha256Hex(existingApk) }
        return AppUpdateUiState.ReadyToInstall(
            info = ReleaseUpdateInfo(
                tagName = cachedTag.ifBlank { currentInstalledVersionLabel() },
                releaseName = cachedName.ifBlank { "Latest Update" },
                downloadUrl = "",
                htmlUrl = "",
                assetSizeBytes = existingApk.length(),
                sha256Hex = expectedSha,
                updatedAt = ""
            ),
            apkPath = existingApk.absolutePath
        )
    }

    suspend fun checkForUpdate(): Result<AppUpdateUiState> = withContext(Dispatchers.IO) {
        runCatching {
            prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
            val release = fetchLatestRelease()
                ?: return@runCatching AppUpdateUiState.UpToDate(currentInstalledVersionLabel())

            val pkg = getPackageInfoCompat()
            val localVersion = pkg?.versionName ?: "1.1.0"
            val localLastUpdate = pkg?.lastUpdateTime ?: 0L
            val localSha = getLocalApkSha256Hex()
            val triggeredDigest = prefs.getString(KEY_TRIGGERED_DIGEST, "").orEmpty()
            val triggeredAtMs = prefs.getLong(KEY_TRIGGERED_AT_MS, 0L)

            val hasUpdate = evaluateUpdateAvailable(
                remoteTag = release.tagName,
                localVersion = localVersion,
                remoteSha256 = release.sha256Hex,
                localSha256 = localSha,
                lastTriggeredDigest = triggeredDigest,
                lastTriggeredAtMs = triggeredAtMs,
                packageLastUpdateMs = localLastUpdate
            )
            if (!hasUpdate) {
                cleanupStaleUpdatesIfInstalled()
                return@runCatching AppUpdateUiState.UpToDate(currentInstalledVersionLabel())
            }

            // If exact APK is already downloaded and SHA-256 (or asset size) verified, skip re-downloading
            val existingApk = File(updatesDir(), UPDATE_APK_FILENAME)
            if (existingApk.exists() && existingApk.length() > 100_000L) {
                val existingSha = computeFileSha256Hex(existingApk)
                val cachedShaMatches = release.sha256Hex.isNotEmpty() && existingSha == release.sha256Hex
                val sizeAndTagMatch = release.sha256Hex.isEmpty() &&
                    release.assetSizeBytes > 0L &&
                    existingApk.length() == release.assetSizeBytes &&
                    prefs.getString(KEY_CACHED_UPDATE_TAG, "") == release.tagName
                if (cachedShaMatches || sizeAndTagMatch) {
                    return@runCatching AppUpdateUiState.ReadyToInstall(release, existingApk.absolutePath)
                }
            }

            AppUpdateUiState.Available(release)
        }
    }

    suspend fun downloadUpdate(
        info: ReleaseUpdateInfo,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            runCatching {
                val dir = updatesDir()
                if (!dir.exists()) dir.mkdirs()
                val partFile = File(dir, "$UPDATE_APK_FILENAME.part")
                val finalFile = File(dir, UPDATE_APK_FILENAME)

                if (finalFile.exists() && info.sha256Hex.isNotEmpty()) {
                    val existingSha = computeFileSha256Hex(finalFile)
                    if (existingSha == info.sha256Hex) {
                        onProgress(100)
                        return@runCatching finalFile
                    }
                }

                val conn = (URL(info.downloadUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                var renamed = false
                try {
                    val code = conn.responseCode
                    check(code in 200..299) { "Download failed (HTTP $code)" }
                    val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: info.assetSizeBytes
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastReportedPct = -1

                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                downloaded += read
                                if (totalBytes > 0L) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }

                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (info.sha256Hex.isNotEmpty() && actualSha != info.sha256Hex) {
                        error("Downloaded APK verification failed. Please retry.")
                    }
                    if (info.sha256Hex.isEmpty() && info.assetSizeBytes > 0L && downloaded != info.assetSizeBytes) {
                        error("Incomplete APK download. Please retry.")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    check(partFile.renameTo(finalFile)) { "Could not prepare downloaded APK." }
                    renamed = true
                    prefs.edit()
                        .putString(KEY_CACHED_UPDATE_TAG, info.tagName)
                        .putString(KEY_CACHED_UPDATE_NAME, info.releaseName)
                        .putString(KEY_CACHED_UPDATE_SHA, info.sha256Hex.ifBlank { actualSha })
                        .apply()
                    onProgress(100)
                    finalFile
                } finally {
                    conn.disconnect()
                    if (!renamed) {
                        runCatching { partFile.delete() }
                    }
                }
            }
        }
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun launchApkInstaller(activityContext: Context, info: ReleaseUpdateInfo, apkPath: String): InstallLaunchResult {
        val file = File(apkPath)
        if (!file.exists()) return InstallLaunchResult.MISSING_FILE
        if (!canRequestPackageInstalls()) {
            return InstallLaunchResult.NEEDS_UNKNOWN_SOURCES_PERMISSION
        }

        prefs.edit()
            .putString(KEY_TRIGGERED_DIGEST, info.sha256Hex)
            .putLong(KEY_TRIGGERED_AT_MS, System.currentTimeMillis())
            .apply()

        val uri = FileProvider.getUriForFile(
            activityContext,
            "${activityContext.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activityContext.startActivity(intent)
        return InstallLaunchResult.LAUNCHED
    }

    fun openUnknownSourcesPermissionSettings(activityContext: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activityContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { activityContext.startActivity(intent) }
        }
    }

    private fun fetchLatestRelease(): ReleaseUpdateInfo? {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            val code = conn.responseCode
            check(code in 200..299) { "Update check failed (HTTP $code)" }
            val raw = conn.inputStream.bufferedReader().use { it.readText() }
            parseLatestReleaseJson(raw)
        } finally {
            conn.disconnect()
        }
    }

    private fun getPackageInfoCompat(): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    appContext.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            }
        }.getOrNull()
    }

    private fun getLocalApkSha256Hex(): String {
        val pkg = getPackageInfoCompat() ?: return ""
        val cachedTime = prefs.getLong(KEY_LOCAL_SHA_TIME_MS, -1L)
        val cachedSha = prefs.getString(KEY_LOCAL_SHA_HEX, "").orEmpty()
        if (cachedTime == pkg.lastUpdateTime && cachedSha.isNotEmpty()) {
            return cachedSha
        }
        val sourcePath = pkg.applicationInfo?.sourceDir ?: appContext.packageCodePath
        val sha = computeFileSha256Hex(File(sourcePath))
        if (sha.isNotEmpty()) {
            prefs.edit()
                .putLong(KEY_LOCAL_SHA_TIME_MS, pkg.lastUpdateTime)
                .putString(KEY_LOCAL_SHA_HEX, sha)
                .apply()
        }
        return sha
    }

    private fun updatesDir(): File = File(appContext.cacheDir, "updates")

    private fun computeFileSha256Hex(file: File): String {
        if (!file.exists() || !file.canRead()) return ""
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    companion object {
        private const val PREFS_NAME = "traillog_prefs"
        private const val KEY_AUTO_UPDATE_ENABLED = "auto_update_enabled"
        private const val KEY_LAST_CHECK_MS = "last_update_check_ms"
        private const val KEY_LOCAL_SHA_TIME_MS = "local_apk_sha_time_ms"
        private const val KEY_LOCAL_SHA_HEX = "local_apk_sha_hex"
        private const val KEY_TRIGGERED_DIGEST = "last_triggered_update_digest"
        private const val KEY_TRIGGERED_AT_MS = "last_triggered_update_at_ms"
        private const val KEY_NOTIFIED_UPDATE_KEY = "last_notified_update_key"
        private const val KEY_CACHED_UPDATE_TAG = "cached_update_tag"
        private const val KEY_CACHED_UPDATE_NAME = "cached_update_name"
        private const val KEY_CACHED_UPDATE_SHA = "cached_update_sha"
        private val downloadMutex = Mutex()
        const val EXTRA_INSTALL_READY_UPDATE = "apply_ready_update"
        private const val AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/himanshukesarwani-dev/walk-karo-doston/releases/latest"
        private const val USER_AGENT = "WalkKaroDoston-Android"
        private const val UPDATE_APK_FILENAME = "WalkKaroDoston-update.apk"

        internal fun parseLatestReleaseJson(rawJson: String): ReleaseUpdateInfo? {
            val obj = JSONObject(rawJson)
            if (obj.optBoolean("draft", false)) return null
            val assets = obj.optJSONArray("assets") ?: return null
            var chosen: JSONObject? = null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name", "")
                if (name.equals("WalkKaroDoston.apk", ignoreCase = true)) {
                    chosen = asset
                    break
                }
                if (chosen == null && name.endsWith(".apk", ignoreCase = true)) {
                    chosen = asset
                }
            }
            val apkAsset = chosen ?: return null
            val downloadUrl = apkAsset.optString("browser_download_url", "").trim()
            if (downloadUrl.isBlank()) return null

            return ReleaseUpdateInfo(
                tagName = obj.optString("tag_name", ""),
                releaseName = obj.optString("name", obj.optString("tag_name", "Latest Update")),
                downloadUrl = downloadUrl,
                htmlUrl = obj.optString("html_url", ""),
                assetSizeBytes = apkAsset.optLong("size", 0L),
                sha256Hex = normalizeSha256Digest(apkAsset.optString("digest", "")),
                updatedAt = apkAsset.optString("updated_at", "")
            )
        }

        internal fun normalizeSha256Digest(raw: String): String {
            return raw.trim()
                .removePrefix("sha256:")
                .removePrefix("SHA256:")
                .lowercase()
                .takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
                .orEmpty()
        }

        internal fun compareSemver(remoteTag: String, localVersion: String): Int {
            fun parseParts(v: String): List<Int> {
                return v.trim()
                    .removePrefix("v")
                    .removePrefix("V")
                    .substringBefore('-')
                    .substringBefore('+')
                    .split('.')
                    .map { it.toIntOrNull() ?: 0 }
            }
            val a = parseParts(remoteTag)
            val b = parseParts(localVersion)
            val len = maxOf(a.size, b.size)
            for (i in 0 until len) {
                val va = a.getOrElse(i) { 0 }
                val vb = b.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        internal fun evaluateUpdateAvailable(
            remoteTag: String,
            localVersion: String,
            remoteSha256: String,
            localSha256: String,
            lastTriggeredDigest: String = "",
            lastTriggeredAtMs: Long = 0L,
            packageLastUpdateMs: Long = 0L
        ): Boolean {
            val semverCmp = compareSemver(remoteTag, localVersion)
            if (semverCmp < 0) return false
            if (semverCmp > 0) return true

            if (remoteSha256.isNotEmpty() && localSha256.isNotEmpty()) {
                if (remoteSha256 == localSha256) return false
                if (
                    lastTriggeredDigest == remoteSha256 &&
                    lastTriggeredAtMs > 0L &&
                    packageLastUpdateMs > lastTriggeredAtMs
                ) {
                    return false
                }
                return true
            }
            return false
        }

        internal fun updateNotificationKey(info: ReleaseUpdateInfo): String {
            return info.sha256Hex.ifBlank { "${info.tagName}|${info.updatedAt}" }
        }

        internal fun shouldNotifyUpdateReady(
            hasPermission: Boolean,
            lastNotifiedKey: String,
            updateKey: String
        ): Boolean {
            return hasPermission && updateKey.isNotBlank() && lastNotifiedKey != updateKey
        }
    }
}
