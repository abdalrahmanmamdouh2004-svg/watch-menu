package com.example

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class WatchMenuRelease(
    val tagName: String,
    val title: String,
    val versionName: String,
    val versionCode: Long,
    val notes: String,
    val releaseUrl: String,
    val apkFileName: String,
    val apkDownloadUrl: String,
    val sha256: String
)

internal data class WatchMenuUpdateState(
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val downloadProgress: Int = 0,
    val latestRelease: WatchMenuRelease? = null,
    val updateAvailable: Boolean = false,
    val canDownload: Boolean = false,
    val downloadedApk: File? = null,
    val message: String = "Updates are checked automatically.",
    val isError: Boolean = false
)

/** Public-release updater. It never needs a GitHub token or any account permission. */
internal object WatchMenuUpdater {
    private const val REPOSITORY = "abdalrahmanmamdouh2004-svg/watch-menu"
    private const val RELEASES_API = "https://api.github.com/repos/$REPOSITORY/releases?per_page=100"
    private const val MANIFEST_ASSET = "watch-menu-update.json"
    private const val CHECK_INTERVAL_MS = 15L * 60L * 1000L
    private const val MAX_APK_BYTES = 180L * 1024L * 1024L
    private const val PREFS = "watch_menu_updates"
    private const val LAST_CHECK = "last_check_ms"
    private const val LAST_ERROR = "last_error"
    private const val CACHED_RELEASE = "cached_release_json"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
    private val checkMutex = Mutex()
    private val downloadMutex = Mutex()
    private val mutableState = MutableStateFlow(WatchMenuUpdateState())
    val state: StateFlow<WatchMenuUpdateState> = mutableState.asStateFlow()

    suspend fun checkIfDue(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (mutableState.value.latestRelease == null) {
            runCatching { prefs.getString(CACHED_RELEASE, null)?.let(::decodeCachedRelease) }
                .getOrNull()
                ?.let { cached ->
                    val eligibility = evaluateWatchMenuUpdate(
                        latestVersionName = cached.versionName,
                        latestVersionCode = cached.versionCode,
                        installedVersionName = installedVersionName(app),
                        installedVersionCode = installedVersionCode(app)
                    )
                    mutableState.value = WatchMenuUpdateState(
                        latestRelease = cached,
                        updateAvailable = eligibility.updateAvailable,
                        canDownload = eligibility.canDownload,
                        message = watchMenuUpdateMessage(
                            cached.versionName, cached.versionCode,
                            installedVersionName(app), installedVersionCode(app), eligibility
                        ),
                        isError = eligibility.updateAvailable && !eligibility.canDownload
                    )
                }
        }
        val elapsed = now - prefs.getLong(LAST_CHECK, 0L)
        if (!force && elapsed in 0 until CHECK_INTERVAL_MS) {
            if (mutableState.value.latestRelease == null) {
                prefs.getString(LAST_ERROR, null)?.let { error ->
                    mutableState.update { it.copy(message = error, isError = true) }
                }
            }
            return
        }
        if (!checkMutex.tryLock()) return
        try {
            mutableState.update {
                it.copy(
                    checking = true,
                    downloading = false,
                    downloadedApk = null,
                    latestRelease = null,
                    updateAvailable = false,
                    canDownload = false,
                    isError = false,
                    message = "Checking GitHub for updates…"
                )
            }
            val result = withContext(Dispatchers.IO) { fetchLatestRelease(app) }
            val edit = prefs.edit().putLong(LAST_CHECK, now).remove(LAST_ERROR)
            result.latestRelease?.let { edit.putString(CACHED_RELEASE, encodeCachedRelease(it).toString()) }
            edit.apply()
            mutableState.value = result
        } catch (e: Exception) {
            val message = e.message ?: "Could not check GitHub for updates."
            prefs.edit().remove(LAST_CHECK).remove(CACHED_RELEASE).putString(LAST_ERROR, message).apply()
            // Never leave an old cached release card looking like the just-fetched latest release.
            mutableState.value = WatchMenuUpdateState(message = message, isError = true)
        } finally {
            checkMutex.unlock()
        }
    }

    private fun fetchLatestRelease(context: Context): WatchMenuUpdateState {
        val releases = org.json.JSONArray(getText(RELEASES_API))
        val installedName = installedVersionName(context)
        val installedCode = installedVersionCode(context)

        // The repository can contain releases for multiple app packages. Walk published releases
        // newest-first and select the first release whose update manifest names this applicationId.
        for (index in 0 until releases.length()) {
            val releaseJson = releases.optJSONObject(index) ?: continue
            if (releaseJson.optBoolean("draft", false) || releaseJson.optBoolean("prerelease", false)) continue

            val assets = releaseJson.optJSONArray("assets") ?: continue
            var manifestUrl: String? = null
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.optJSONObject(assetIndex) ?: continue
                if (asset.optString("name") == MANIFEST_ASSET) {
                    manifestUrl = asset.optString("browser_download_url")
                        .takeIf { it.startsWith("https://github.com/") }
                    break
                }
            }
            if (manifestUrl == null) continue

            // A release with an unreadable manifest cannot safely be treated as an older,
            // irrelevant release: doing so could silently fall back to a stale APK.
            val manifest = try {
                JSONObject(getText(manifestUrl))
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Could not read $MANIFEST_ASSET from release '${releaseJson.optString("tag_name")}'. ${e.message ?: ""}".trim(), e
                )
            }
            if (manifest.optString("applicationId") != context.packageName) continue

            val versionCode = manifest.optLong("versionCode", 0L)
            val versionName = manifest.optString("versionName", "").trim()
            val apkFileName = manifest.optString("apkFileName", "").trim()
            val sha256 = manifest.optString("sha256", "").lowercase()
            require(versionCode > 0L && versionName.isNotBlank()) {
                "The latest Watch Menu release has an invalid version in $MANIFEST_ASSET."
            }
            require(apkFileName.matches(Regex("^[A-Za-z0-9._-]+\\.apk$", RegexOption.IGNORE_CASE))) {
                "The update manifest contains an invalid APK filename."
            }
            require(sha256.matches(Regex("^[0-9a-f]{64}$"))) {
                "The update manifest contains an invalid SHA-256 checksum."
            }

            var apkUrl: String? = null
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.optJSONObject(assetIndex) ?: continue
                if (asset.optString("name") == apkFileName) {
                    apkUrl = asset.optString("browser_download_url")
                        .takeIf { it.startsWith("https://github.com/") }
                    break
                }
            }
            val downloadUrl = apkUrl
                ?: throw IllegalStateException("Release '${releaseJson.optString("tag_name")}' is missing its APK asset '$apkFileName'.")

            val title = releaseJson.optString("name").takeIf { it.isNotBlank() }
                ?: releaseJson.optString("tag_name", "Watch Menu update")
            val tag = releaseJson.optString("tag_name", "")
            val body = releaseJson.optString("body", "").trim()
            val htmlUrl = releaseJson.optString("html_url", "https://github.com/$REPOSITORY/releases")
            val release = WatchMenuRelease(
                tagName = tag,
                title = title,
                versionName = versionName,
                versionCode = versionCode,
                notes = body,
                releaseUrl = htmlUrl,
                apkFileName = apkFileName,
                apkDownloadUrl = downloadUrl,
                sha256 = sha256
            )
            val eligibility = evaluateWatchMenuUpdate(versionName, versionCode, installedName, installedCode)
            return WatchMenuUpdateState(
                latestRelease = release,
                updateAvailable = eligibility.updateAvailable,
                canDownload = eligibility.canDownload,
                message = watchMenuUpdateMessage(versionName, versionCode, installedName, installedCode, eligibility),
                isError = eligibility.updateAvailable && !eligibility.canDownload
            )
        }

        throw IllegalStateException(
            "No published release for ${context.packageName} was found with both $MANIFEST_ASSET and its APK asset."
        )
    }

    suspend fun downloadUpdate(context: Context) {
        val release = mutableState.value.latestRelease
            ?: throw IllegalStateException("Check for updates first.")
        if (!mutableState.value.updateAvailable) throw IllegalStateException("There is no newer version to install.")
        if (!mutableState.value.canDownload) throw IllegalStateException(mutableState.value.message)
        if (!downloadMutex.tryLock()) return
        try {
            mutableState.update { it.copy(downloading = true, downloadProgress = 0, downloadedApk = null, message = "Downloading ${release.versionName}…", isError = false) }
            val apk = withContext(Dispatchers.IO) {
                downloadAndVerify(context.applicationContext, release) { percent ->
                    mutableState.update { it.copy(downloadProgress = percent) }
                }
            }
            mutableState.update {
                it.copy(
                    downloading = false,
                    downloadProgress = 100,
                    downloadedApk = apk,
                    message = "Download verified. Android can install ${release.versionName} now.",
                    isError = false
                )
            }
        } catch (e: Exception) {
            mutableState.update {
                it.copy(
                    downloading = false,
                    downloadedApk = null,
                    message = e.message ?: "Could not download the update.",
                    isError = true
                )
            }
        } finally {
            downloadMutex.unlock()
        }
    }

    private fun downloadAndVerify(context: Context, release: WatchMenuRelease, onProgress: (Int) -> Unit): File {
        val request = Request.Builder()
            .url(release.apkDownloadUrl)
            .header("User-Agent", "WatchMenu-Android-Updater")
            .header("Cache-Control", "no-cache")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("GitHub APK download failed (HTTP ${response.code}).")
            val body = response.body ?: throw IllegalStateException("GitHub returned an empty APK download.")
            val length = body.contentLength()
            if (length > MAX_APK_BYTES) throw IllegalStateException("The APK is larger than the 180 MB safety limit.")
            val folder = File(context.cacheDir, "updates").apply { mkdirs() }
            val temporary = File(folder, "${release.apkFileName}.download")
            val destination = File(folder, release.apkFileName)
            temporary.delete()
            body.byteStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var copied = 0L
                    var lastPercent = -1
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_APK_BYTES) throw IllegalStateException("The APK is larger than the 180 MB safety limit.")
                        output.write(buffer, 0, count)
                        if (length > 0) {
                            val percent = ((copied * 100L) / length).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) { lastPercent = percent; onProgress(percent) }
                        }
                    }
                    output.fd.sync()
                }
            }
            if (temporary.length() == 0L) throw IllegalStateException("The downloaded APK is empty.")
            val actualHash = sha256(temporary)
            if (!actualHash.equals(release.sha256, ignoreCase = true)) {
                throw IllegalStateException("The APK checksum does not match the GitHub release manifest. The file was not opened.")
            }
            validateApk(context, temporary, release)
            if (destination.exists() && !destination.delete()) throw IllegalStateException("Could not replace the previous update file.")
            if (!temporary.renameTo(destination)) throw IllegalStateException("Could not save the verified APK.")
            onProgress(100)
            return destination
        }
    }

    @Suppress("DEPRECATION")
    private fun validateApk(context: Context, apk: File, release: WatchMenuRelease) {
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw IllegalStateException("The downloaded file is not a readable Android APK.")
        require(archive.packageName == context.packageName) { "This APK is for '${archive.packageName}', not '${context.packageName}'." }
        val archiveCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        require(archiveCode == release.versionCode) { "The APK version does not match the GitHub release manifest." }
        require(archive.versionName == release.versionName) { "The APK version name does not match the GitHub release manifest." }

        @Suppress("DEPRECATION")
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        val installedSigners = signerSet(installed)
        val downloadedSigners = signerSet(archive)
        require(installedSigners.isNotEmpty() && installedSigners == downloadedSigners) {
            "The APK is signed with a different certificate. Android cannot update this installation with it."
        }
        val installedCode = installedVersionCode(context)
        val installedName = installedVersionName(context)
        val equalCodeHasNewerName = archiveCode == installedCode &&
            compareWatchMenuVersionNames(archive.versionName.orEmpty(), installedName)?.let { it > 0 } == true
        require(archiveCode > installedCode || equalCodeHasNewerName) {
            "This APK cannot update the installed app: its Android versionCode must be higher, or equal only when its versionName is newer."
        }
    }

    @Suppress("DEPRECATION")
    private fun signerSet(info: PackageInfo): Set<String> {
        return if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
        } else {
            info.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
        }
    }

    fun openInstaller(context: Context, apk: File): String {
        require(apk.isFile && apk.length() > 0L) { "The verified update APK is missing. Download it again." }
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permissionIntent)
            return "Allow installs from Watch Menu in Android settings, then return and tap Install update again."
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val installIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(installIntent)
        return "Android's installer opened. Approve the update there."
    }


    private fun encodeCachedRelease(release: WatchMenuRelease): JSONObject = JSONObject()
        .put("tagName", release.tagName)
        .put("title", release.title)
        .put("versionName", release.versionName)
        .put("versionCode", release.versionCode)
        .put("notes", release.notes)
        .put("releaseUrl", release.releaseUrl)
        .put("apkFileName", release.apkFileName)
        .put("apkDownloadUrl", release.apkDownloadUrl)
        .put("sha256", release.sha256)

    private fun decodeCachedRelease(json: String): WatchMenuRelease {
        val cached = JSONObject(json)
        return WatchMenuRelease(
            tagName = cached.getString("tagName"),
            title = cached.getString("title"),
            versionName = cached.getString("versionName"),
            versionCode = cached.getLong("versionCode"),
            notes = cached.optString("notes", ""),
            releaseUrl = cached.getString("releaseUrl"),
            apkFileName = cached.getString("apkFileName"),
            apkDownloadUrl = cached.getString("apkDownloadUrl"),
            sha256 = cached.getString("sha256")
        )
    }

    private fun getText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "WatchMenu-Android-Updater")
            .header("Cache-Control", "no-cache")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 404) throw IllegalStateException("No published GitHub release was found.")
                if (response.code == 403) throw IllegalStateException("GitHub temporarily refused the update check. Try again later.")
                throw IllegalStateException("GitHub request failed (HTTP ${response.code}).")
            }
            return response.body?.string() ?: throw IllegalStateException("GitHub returned an empty response.")
        }
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    @Suppress("DEPRECATION")
    private fun installedVersionName(context: Context): String {
        return context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
