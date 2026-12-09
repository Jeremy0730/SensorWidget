package com.lonny.sensorwidget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class AppRelease(val version: String, val notes: String, val url: String, val size: Long)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val progress: Float) : UpdateState
    /** Downloaded; waiting for the user to allow "install unknown apps" or confirm the system installer. */
    data class Ready(val release: AppRelease, val file: File) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Self-update from the public GitHub repo's releases. CI publishes every push to main as a release
 * tagged "v<versionName>" with the signed APK attached (see .github/workflows/android.yml); because it is
 * signed with the same key, installing it upgrades the app in place and keeps all data.
 */
object Updater {
    private const val API = "https://api.github.com/repos/Jeremy0730/SensorWidget/releases/latest"
    private const val AUTO_INTERVAL_MS = 6 * 3_600_000L

    val state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The "install unknown apps" screen was opened; install as soon as the user comes back with it allowed. */
    @Volatile var awaitingPermission = false; private set

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    @Suppress("DEPRECATION")
    fun currentCode(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
        if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
    }

    /** Numeric comparison of dotted versions: 3.1.10 > 3.1.9 > 3.1. */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").split('.').map { p -> p.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Silent check at launch, at most every 6 hours; only surfaces something if an update exists. */
    fun autoCheck(ctx: Context) {
        if (!UpdatePrefs.auto(ctx)) return
        val now = System.currentTimeMillis()
        if (now - UpdatePrefs.lastCheck(ctx) < AUTO_INTERVAL_MS) return
        if (state.value !is UpdateState.Idle) return
        UpdatePrefs.setLastCheck(ctx, now)
        check(ctx, silent = true)
    }

    fun check(ctx: Context, silent: Boolean = false) {
        val s = state.value
        if (s is UpdateState.Checking || s is UpdateState.Downloading) return
        val app = ctx.applicationContext
        state.value = UpdateState.Checking
        scope.launch {
            state.value = try {
                val rel = fetchLatest()
                when {
                    rel != null && isNewer(rel.version, currentVersion(app)) -> UpdateState.Available(rel)
                    silent -> UpdateState.Idle
                    else -> UpdateState.UpToDate
                }
            } catch (e: Exception) {
                if (silent) UpdateState.Idle else UpdateState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun fetchLatest(): AppRelease? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "SensorMonitor")
        c.connectTimeout = 15_000; c.readTimeout = 15_000
        try {
            if (c.responseCode == 404) return null // no releases yet
            if (c.responseCode != 200) throw IllegalStateException("GitHub HTTP ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val assets = o.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk", ignoreCase = true)) {
                    val version = o.optString("name").ifBlank { o.getString("tag_name").removePrefix("v") }
                    return AppRelease(version, o.optString("body"), a.getString("browser_download_url"), a.optLong("size"))
                }
            }
            return null
        } finally { c.disconnect() }
    }

    fun download(ctx: Context, rel: AppRelease) {
        if (state.value is UpdateState.Downloading) return
        val app = ctx.applicationContext
        state.value = UpdateState.Downloading(rel, 0f)
        scope.launch {
            try {
                val dir = File(app.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
                val file = File(dir, "update.apk")
                // The asset URL redirects (github.com -> objects.githubusercontent.com); both https, so it is followed.
                val c = URL(rel.url).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", "SensorMonitor")
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                try {
                    if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
                    val total = c.contentLengthLong.takeIf { it > 0 } ?: rel.size
                    c.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024); var read = 0L; var lastPct = -1
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); read += n
                                val pct = if (total > 0) (read * 100 / total).toInt() else 0
                                if (pct != lastPct) { lastPct = pct; state.value = UpdateState.Downloading(rel, pct / 100f) }
                            }
                        }
                    }
                } finally { c.disconnect() }
                state.value = UpdateState.Ready(rel, file)
                install(app)
            } catch (e: Exception) {
                state.value = UpdateState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * Opens the system installer for a downloaded update. Returns false if the user first has to allow
     * "install unknown apps" for this app (that settings screen is opened instead).
     */
    fun install(ctx: Context): Boolean {
        val r = state.value as? UpdateState.Ready ?: return false
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            awaitingPermission = true
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        awaitingPermission = false
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", r.file)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        return true
    }

    /** From Activity.onResume: finish an install that was waiting for the permission. */
    fun onResume(ctx: Context) {
        if (awaitingPermission && state.value is UpdateState.Ready && ctx.packageManager.canRequestPackageInstalls()) install(ctx)
    }

    /** Called when the user dismisses the prompt. */
    fun dismiss() {
        val s = state.value
        if (s is UpdateState.Available || s is UpdateState.UpToDate || s is UpdateState.Failed) state.value = UpdateState.Idle
    }
}
