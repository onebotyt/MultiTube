package com.antigravity.multitube

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String
)

/**
 * Lightweight in-app updater backed by GitHub Releases.
 * Reads releases/latest/download/version.json (no API token or rate limit needed),
 * downloads the APK with live progress, and triggers Android's in-place update installer
 * so all existing instances, profiles, and settings are preserved.
 */
object AppUpdater {

    const val VERSION_JSON_URL =
        "https://github.com/onebotyt/MultiTube/releases/latest/download/version.json"

    private val mainHandler = Handler(Looper.getMainLooper())

    fun currentVersionCode(activity: Activity): Long {
        val info = getPackageInfoCompat(activity)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    fun currentVersionName(activity: Activity): String {
        return getPackageInfoCompat(activity).versionName ?: "1.0.0"
    }

    private fun getPackageInfoCompat(activity: Activity) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.packageManager.getPackageInfo(
                activity.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        }

    fun checkForUpdate(
        activity: Activity,
        silent: Boolean,
        onUpdateAvailable: ((UpdateInfo) -> Unit)? = null
    ) {
        thread(name = "MultiTube-UpdateCheck") {
            try {
                val conn = openConnectionFollowingRedirects(VERSION_JSON_URL)
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        if (!silent) {
                            mainHandler.post {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    Toast.makeText(
                                        activity,
                                        "No update feed found yet (HTTP ${conn.responseCode}).",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                        return@thread
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val remote = UpdateInfo(
                        versionCode = json.getLong("versionCode"),
                        versionName = json.optString("versionName", "new"),
                        apkUrl = json.getString("apkUrl"),
                        notes = json.optString("notes", "Bug fixes and improvements.")
                    )
                    val installedCode = currentVersionCode(activity)
                    val installedName = currentVersionName(activity)

                    mainHandler.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        if (remote.versionCode > installedCode) {
                            onUpdateAvailable?.invoke(remote)
                            showUpdateDialog(activity, remote, installedName)
                        } else if (!silent) {
                            Toast.makeText(
                                activity,
                                "You are on the latest version (v$installedName)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                if (!silent) {
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                "Update check failed: ${e.message ?: "Network error"}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }

    fun showUpdateDialog(
        activity: Activity,
        update: UpdateInfo,
        installedName: String = currentVersionName(activity)
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val message = buildString {
            append("Current: v").append(installedName).append("\n")
            append("Latest:  v").append(update.versionName).append("\n\n")
            append("What's new:\n").append(update.notes.trim().ifEmpty { "Improvements and fixes." })
            append("\n\nUpdates in place without losing your saved instances or profiles.")
        }
        AlertDialog.Builder(activity)
            .setTitle("Update Available (v${update.versionName})")
            .setMessage(message)
            .setPositiveButton("Update Now") { _, _ ->
                startDownloadAndInstall(activity, update)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startDownloadAndInstall(activity: Activity, update: UpdateInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            AlertDialog.Builder(activity)
                .setTitle("Allow App Updates")
                .setMessage(
                    "Android needs permission for MultiTube to install its own updates. " +
                        "Tap Open Settings, enable \"Allow from this source\", then tap Update again."
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(intent)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val statusText = TextView(activity).apply {
            text = "Connecting..."
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            textSize = 13f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(statusText)
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad / 2 }
            )
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Downloading v${update.versionName}")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        thread(name = "MultiTube-UpdateDownload") {
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                // Clean old cached APKs
                updatesDir.listFiles()?.forEach { it.delete() }
                val apkFile = File(updatesDir, "MultiTube-update.apk")

                val conn = openConnectionFollowingRedirects(update.apkUrl)
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("Download failed (HTTP ${conn.responseCode})")
                    }
                    val totalBytes = conn.contentLengthLong
                    var downloaded = 0L
                    var lastPercent = -1

                    conn.inputStream.use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (totalBytes > 0) {
                                    val percent = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        val mbDone = downloaded / (1024.0 * 1024.0)
                                        val mbTotal = totalBytes / (1024.0 * 1024.0)
                                        mainHandler.post {
                                            progressBar.isIndeterminate = false
                                            progressBar.progress = percent
                                            statusText.text = String.format(
                                                Locale.US,
                                                "%d%%  (%.1f / %.1f MB)",
                                                percent,
                                                mbDone,
                                                mbTotal
                                            )
                                        }
                                    }
                                } else {
                                    val mbDone = downloaded / (1024.0 * 1024.0)
                                    mainHandler.post {
                                        statusText.text = String.format(
                                            Locale.US,
                                            "Downloaded %.1f MB...",
                                            mbDone
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Basic sanity check: valid APK begins with ZIP magic bytes ('P', 'K')
                    val magic = apkFile.inputStream().use { ins ->
                        val b = ByteArray(2)
                        if (ins.read(b) == 2) b else null
                    }
                    if (apkFile.length() < 100_000L || magic == null ||
                        magic[0] != 0x50.toByte() || magic[1] != 0x4B.toByte()
                    ) {
                        apkFile.delete()
                        throw IllegalStateException("Downloaded file is not a valid APK.")
                    }

                    mainHandler.post {
                        if (dialog.isShowing) dialog.dismiss()
                        launchInstaller(activity, apkFile)
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (dialog.isShowing) dialog.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle("Update Failed")
                            .setMessage(e.message ?: "Could not download the update.")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun launchInstaller(activity: Activity, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    private fun openConnectionFollowingRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        repeat(6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "MultiTube-Android-Updater")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect missing Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects while checking for update")
    }
}
