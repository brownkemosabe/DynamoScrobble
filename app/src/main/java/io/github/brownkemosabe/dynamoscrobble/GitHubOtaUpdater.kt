package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class GitHubReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
)

/**
 * Self-contained GitHub Releases OTA updater (MicroG RE / Obtainium style).
 * Single source of truth: https://github.com/brownkemosabe/DynamoScrobble/releases
 */
object GitHubOtaUpdater {

    private const val REPO_LATEST_URL =
        "https://api.github.com/repos/brownkemosabe/DynamoScrobble/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    fun currentVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault(AppMeta.VERSION_NAME).ifBlank { AppMeta.VERSION_NAME }

    fun fetchLatestRelease(): Result<GitHubReleaseInfo> = runCatching {
        val req = Request.Builder()
            .url(REPO_LATEST_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("GitHub Releases returned HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val title = json.optString("name", tag).trim().ifBlank { tag }
            val notes = TextFix.clean(json.optString("body", "").trim())
            val htmlUrl = json.optString("html_url", "https://github.com/brownkemosabe/DynamoScrobble/releases").trim()

            var apkUrl = ""
            var apkSize = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "").trim()
                        apkSize = a.optLong("size", 0L)
                        break
                    }
                }
            }
            GitHubReleaseInfo(
                tagName = tag,
                title = title,
                notes = notes,
                htmlUrl = htmlUrl,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
            )
        }
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        fun parseParts(v: String): List<Int> =
            v.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-')
                .split('.')
                .mapNotNull { it.toIntOrNull() }

        val r = parseParts(remoteTag)
        val c = parseParts(currentVersion)
        if (r.isEmpty() || c.isEmpty()) return false
        val maxLen = maxOf(r.size, c.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit,
    ): Result<File> = runCatching {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.cacheDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        val parsed = downloadUrl.toHttpUrlOrNull()
        require(parsed != null && parsed.isHttps && isTrustedHost(parsed.host)) { "Update URL is not a trusted HTTPS GitHub address" }
        val outFile = File(dir, "DynamoScrobble-update.apk")
        val partFile = File(dir, "DynamoScrobble-update.apk.part")
        partFile.delete()
        val req = Request.Builder()
            .url(downloadUrl)
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        try {
        client.newCall(req).execute().use { resp ->
            require(resp.request.url.isHttps && isTrustedHost(resp.request.url.host)) { "Update redirected to an untrusted address" }
            if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
            val body = resp.body ?: error("Empty download body")
            val total = body.contentLength()
            body.byteStream().use { input ->
                partFile.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    var readTotal = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0L) {
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }
        }
        if (partFile.length() < 1_000_000L) error("Download looks incomplete")
        outFile.delete()
        if (!partFile.renameTo(outFile)) error("Could not finalise the download")
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
        outFile
    }

    private fun isTrustedHost(host: String): Boolean =
        host == "github.com" || host.endsWith(".github.com") || host.endsWith(".githubusercontent.com")

    fun canInstallPackages(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun openInstallUnknownAppsSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
