package com.intec.immichfire.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.intec.immichfire.BuildConfig
import com.intec.immichfire.core.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Checks GitHub for a newer signed APK release, downloads it on demand, and hands it to the
 * system installer. Lives outside the normal Retrofit stack because it talks to GitHub, not
 * Immich — same OkHttp instance, different base URL.
 */
class Updater(
    private val okHttp: OkHttpClient,
    private val json: Json = DefaultJson,
) {
    /** What the latest-release check returned; consumed by the UI prompt. */
    sealed interface CheckResult {
        /** An update newer than [BuildConfig.VERSION_NAME] is available. */
        data class Available(
            val version: String,
            val notes: String,
            val apkUrl: String,
            val apkSizeBytes: Long,
        ) : CheckResult
        /** Current build is at or above the latest tag. */
        data object UpToDate : CheckResult
        /** Could not reach GitHub, response was malformed, or no .apk asset was attached. */
        data class Failed(val reason: String) : CheckResult
    }

    /**
     * Fetch the latest release and compare against this build's version.
     * Suspending; safe to call from the UI thread (switches to IO internally).
     */
    suspend fun check(): CheckResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(Constants.Update.LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ImmichFire-Updater")
            .build()

        val body = runCatching {
            okHttp.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull()
            ?: return@withContext CheckResult.Failed("Could not reach GitHub")

        val release = runCatching { json.decodeFromString<GitHubRelease>(body) }.getOrNull()
            ?: return@withContext CheckResult.Failed("Unexpected response from GitHub")

        val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
            ?: return@withContext CheckResult.Failed("Latest release has no APK asset")

        val latest = release.tagName.trim().removePrefix("v")
        val current = BuildConfig.VERSION_NAME

        if (isNewerThanCurrent(latest, current)) {
            CheckResult.Available(
                version = latest,
                notes = release.body.orEmpty(),
                apkUrl = apkAsset.browserDownloadUrl,
                apkSizeBytes = apkAsset.size,
            )
        } else {
            CheckResult.UpToDate
        }
    }

    /**
     * Stream the APK to [destination] with [onProgress] called as bytes land. Returns true on
     * a complete successful download; the caller is responsible for showing errors.
     */
    suspend fun download(
        url: String,
        destination: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ImmichFire-Updater")
            .build()
        runCatching {
            okHttp.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body ?: return@use false
                val total = body.contentLength()
                body.byteStream().use { input ->
                    destination.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, total)
                        }
                    }
                }
                true
            }
        }.getOrDefault(false)
    }

    companion object {
        private val DefaultJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * True when [latest] represents a strictly newer version than [current]. Both strings
         * are parsed as dotted integers with any `-suffix` ignored; comparison is left-to-right,
         * longer version wins on ties (so 1.0.0 beats 1.0). Any parse failure falls back to a
         * case-insensitive equality test, which keeps dev builds (e.g. `0.1.0-dev`) from
         * pestering the user on every launch.
         */
        fun isNewerThanCurrent(latest: String, current: String): Boolean {
            if (latest.isBlank()) return false
            val a = latest.substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
            val b = current.substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
            if (a.isEmpty() || b.isEmpty()) {
                return !latest.equals(current, ignoreCase = true)
            }
            val size = maxOf(a.size, b.size)
            for (i in 0 until size) {
                val ai = a.getOrElse(i) { 0 }
                val bi = b.getOrElse(i) { 0 }
                if (ai != bi) return ai > bi
            }
            return false
        }
    }
}

/**
 * Hands an already-downloaded APK to the system installer. Pops Android's usual install UI,
 * so the user explicitly taps Install — matches the "safer, more typical" flow the user picked.
 */
object UpdateInstaller {
    /** True on Android O+ when the user has NOT granted "Install unknown apps" to this app. */
    fun requiresUnknownSourcesConsent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return !context.packageManager.canRequestPackageInstalls()
    }

    /** Opens the per-app "Install unknown apps" settings screen for this package. */
    fun openUnknownSourcesSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Launches the system APK installer against [apk], which must live under the FileProvider path. */
    fun install(context: Context, apk: File) {
        val authority = context.packageName + ".updateprovider"
        val uri = FileProvider.getUriForFile(context, authority, apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Where the updater stages a downloaded APK. One file lives here at a time; the cache dir
     *  is cleared automatically when the app is uninstalled or the OS reclaims space. */
    fun stagingFile(context: Context, version: String): File {
        val safe = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(File(context.cacheDir, "updates"), "immichfire-$safe.apk")
    }
}

// --- GitHub API DTOs ----------------------------------------------------------------------

@Serializable
private data class GitHubRelease(
    @kotlinx.serialization.SerialName("tag_name") val tagName: String,
    val name: String? = null,
    val body: String? = null,
    @kotlinx.serialization.SerialName("prerelease") val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
private data class GitHubAsset(
    val name: String,
    val size: Long = 0,
    @kotlinx.serialization.SerialName("browser_download_url") val browserDownloadUrl: String,
)
