package org.jellyfin.mobile.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.mobile.utils.AndroidVersion
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Crow's Nest over-the-air updates.
 *
 * Checks the latest GitHub release of [BuildConfig.UPDATE_REPO]. If it is newer than the installed
 * version, it offers to download the release's APK and installs it through [PackageInstaller].
 * Android shows its own confirmation the first time; after the app has installed itself once,
 * later updates on Android 12+ go through without the extra system prompt.
 */
class AppUpdater(private val activity: FragmentActivity) {

    data class Release(val tag: String, val versionCode: Int, val notes: String, val apkUrl: String)

    fun checkInBackground() {
        if (checkedThisSession || BuildConfig.UPDATE_REPO.isBlank() || BuildConfig.DEBUG) return
        checkedThisSession = true

        activity.lifecycleScope.launch {
            val release = withContext(Dispatchers.IO) {
                runCatching { fetchLatestRelease() }
                    .onFailure { Log.w(TAG, "Update check failed", it) }
                    .getOrNull()
            }
            Log.i(TAG, "Installed ${BuildConfig.VERSION_CODE}, latest release: $release")
            if (release == null) return@launch

            if (release.versionCode > BuildConfig.VERSION_CODE) offerUpdate(release)
        }
    }

    private fun fetchLatestRelease(): Release? {
        // The timestamp skips GitHub's edge cache, which can serve the previous release for a minute or two
        val connection = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest?t=${System.currentTimeMillis()}")
            .openConnection() as HttpURLConnection
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("Cache-Control", "no-cache")
        connection.setRequestProperty("User-Agent", "CrowsNest-Updater")
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Release lookup returned HTTP ${connection.responseCode}")
                return null
            }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val tag = json.getString("tag_name")
            val assets = json.getJSONArray("assets")
            val apkUrl = (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?.getString("browser_download_url")
                ?: return null
            return Release(tag, versionCodeOf(tag.removePrefix("v")), json.optString("body"), apkUrl)
        } finally {
            connection.disconnect()
        }
    }

    private fun offerUpdate(release: Release) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle("Update available: ${release.tag}")
            .setMessage(
                buildString {
                    append("You have ${BuildConfig.VERSION_NAME}.")
                    if (release.notes.isNotBlank()) append("\n\n").append(release.notes.take(MAX_NOTES_LENGTH))
                },
            )
            .setPositiveButton("Update now") { _, _ -> startUpdate(release) }
            .setNegativeButton("Later", null)
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)
            ?.requestFocus()
    }

    private fun startUpdate(release: Release) {
        val packageManager = activity.packageManager
        if (AndroidVersion.isAtLeastO && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("Allow updates")
                .setMessage(
                    "To update itself, Crow’s Nest needs permission to install apps. " +
                        "Turn it on in the next screen, then press Back. The update will start again.",
                )
                .setPositiveButton("Open settings") { _, _ ->
                    checkedThisSession = false
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
                    )
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val progress = AlertDialog.Builder(activity)
            .setTitle("Updating to ${release.tag}")
            .setMessage("Downloading…")
            .setCancelable(false)
            .show()

        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val apk = download(release.apkUrl) { percent ->
                        activity.runOnUiThread { progress.setMessage("Downloading… $percent%") }
                    }
                    activity.runOnUiThread { progress.setMessage("Installing…") }
                    install(activity.applicationContext, apk)
                }
            }
            result.onFailure {
                Log.e(TAG, "Update failed", it)
                progress.dismiss()
                Toast.makeText(activity, "Update failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
            // On success Android replaces the app, which closes it; the dialog goes with it.
        }
    }

    private fun download(url: String, onProgress: (Int) -> Unit): File {
        val dir = File(activity.cacheDir, "updates").apply {
            deleteRecursively() // keep only the update being installed
            mkdirs()
        }
        val target = File(dir, "update.apk")
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "CrowsNest-Updater")
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${connection.responseCode}" }
            val total = connection.contentLengthLong
            var lastPercent = -1
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        return target
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (AndroidVersion.isAtLeastS) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val statusIntent = Intent(context, InstallStatusReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (AndroidVersion.isAtLeastS) PendingIntent.FLAG_MUTABLE else 0)
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, statusIntent, flags)
            session.commit(pendingIntent.intentSender)
        }
    }

    companion object {
        private const val TAG = "CrowsNestUpdater"
        private const val TIMEOUT_MS = 15_000
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_NOTES_LENGTH = 600

        /** Only check once per app launch. */
        @Volatile
        private var checkedThisSession = false

        /** Same scheme as buildSrc/VersionUtils.kt: MA.MI.PA[-x.N] -> MAMIPAPR (pre-release defaults to 99). */
        fun versionCodeOf(versionName: String): Int {
            val core = versionName.substringBefore('-')
            val pre = versionName.substringAfter('-', "").substringAfter('.').toIntOrNull()
            val parts = core.split('.').map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)
            @Suppress("MagicNumber")
            return parts[0] * 1_000_000 + parts[1] * 10_000 + parts[2] * 100 + (pre ?: 99)
        }
    }
}
