package com.lonny.sensorwidget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens OEM “auto-start / associated start / battery unrestricted” screens when possible.
 * ColorOS (OPPO / OnePlus / realme) aggressively blocks BOOT_COMPLETED and kills FGS
 * unless the user allows 自启动 + 关联启动 + 耗电不限制.
 *
 * Package visibility: ColorOS packages must be listed in the manifest `<queries>` block
 * or [PackageManager.resolveActivity] returns null on Android 11+.
 *
 * Newer ColorOS protects `com.oplus.battery/...StartupAppListActivity` with
 * `oplus.permission.OPLUS_COMPONENT_SAFE`; third-party apps cannot start it without Root.
 */
object OemBackground {
    enum class Kind { AUTOSTART, BATTERY }

    data class Target(
        val titleRes: Int,
        val pkg: String,
        val cls: String,
        val kind: Kind,
        /** True when ColorOS typically requires a privileged / root start. */
        val preferRoot: Boolean = false,
    ) {
        fun intent(): Intent =
            Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun component(): ComponentName = ComponentName(pkg, cls)
    }

    data class OpenResult(
        val ok: Boolean,
        /** True when we had to use `su am start` because the activity is protected. */
        val usedRoot: Boolean = false,
        /** Show [manualAutostartPath] when false. */
        val showManualHint: Boolean = false,
    )

    /**
     * Known ColorOS / OxygenOS / realme auto-start and battery screens.
     * Autostart entries are tried before battery power-usage pages.
     */
    val OEM_COMPONENTS: List<Target> = listOf(
        // Modern ColorOS (often needs root / OPLUS_COMPONENT_SAFE)
        Target(
            R.string.bg_open_autostart,
            "com.oplus.battery",
            "com.oplus.startupapp.view.StartupAppListActivity",
            Kind.AUTOSTART,
            preferRoot = true,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.oplus.safe",
            "com.oplus.safe.permission.startup.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.oplus.safecenter",
            "com.oplus.safecenter.startupapp.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.coloros.safecenter",
            "com.coloros.safecenter.startupapp.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.coloros.safecenter",
            "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.oppo.safe",
            "com.oppo.safe.permission.startup.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.realme.security",
            "com.realme.security.permission.startup.StartupAppListActivity",
            Kind.AUTOSTART,
        ),
        // Battery / unrestricted (secondary)
        Target(
            R.string.bg_open_autostart,
            "com.oplus.battery",
            "com.oplus.powermanager.fuelgauger.PowerUsageModelActivity",
            Kind.BATTERY,
        ),
        Target(
            R.string.bg_open_autostart,
            "com.coloros.oppoguardelf",
            "com.coloros.powermanager.fuelgauger.PowerUsageModelActivity",
            Kind.BATTERY,
        ),
    )

    /** Packages that must appear in the manifest `<queries>` block. */
    val QUERY_PACKAGES: List<String> = OEM_COMPONENTS.map { it.pkg }.distinct()

    fun isColorOsFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        val d = Build.DISPLAY.lowercase()
        return m in listOf("oppo", "oneplus", "realme") ||
            b in listOf("oppo", "oneplus", "realme") ||
            m.contains("oplus") || b.contains("oplus") ||
            d.contains("coloros") || d.contains("oxygenos")
    }

    fun appDetailsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    fun isAppDetailsTarget(target: Target): Boolean = false // OEM list never includes app-details

    /** Manual path shown when no activity can be started (localized via strings). */
    fun manualAutostartPathRes(): Int = R.string.bg_coloros_manual_path

    /**
     * Targets that [PackageManager] can see, preferring autostart over battery pages.
     * Protected activities may be missing here — [openAutostart] still tries them via root.
     */
    fun autostartTargets(ctx: Context): List<Target> {
        val visible = OEM_COMPONENTS.filter { canHandle(ctx, it.intent()) }
        val auto = visible.filter { it.kind == Kind.AUTOSTART }
        val batt = visible.filter { it.kind == Kind.BATTERY }
        return (auto + batt).distinctBy { "${it.pkg}/${it.cls}" }
    }

    /**
     * Best-effort open of the ColorOS auto-start screen.
     * Order: visible normal activities → root `am start` for known protected ones → fail with hint.
     */
    suspend fun openAutostart(ctx: Context): OpenResult = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        // 1) Normal exported activities first (no root prompt).
        for (t in autostartTargets(app).filter { !it.preferRoot }) {
            if (tryStartNormal(app, t)) {
                return@withContext OpenResult(ok = true)
            }
        }
        // 2) Root for protected / unresolved autostart activities.
        val rooted = RootHelper.probe()
        if (rooted) {
            val rootCandidates = OEM_COMPONENTS.filter { it.kind == Kind.AUTOSTART }
                .ifEmpty { OEM_COMPONENTS }
            for (t in rootCandidates) {
                if (tryStartRoot(t)) {
                    return@withContext OpenResult(ok = true, usedRoot = true)
                }
            }
        }
        // 3) Last normal attempt: battery pages (still better than nothing).
        for (t in autostartTargets(app).filter { it.kind == Kind.BATTERY }) {
            if (tryStartNormal(app, t)) {
                return@withContext OpenResult(ok = true, showManualHint = true)
            }
        }
        OpenResult(ok = false, showManualHint = true)
    }

    /** @deprecated Prefer [openAutostart]; kept for simple one-shot buttons. */
    fun open(ctx: Context, target: Target): Boolean = try {
        ctx.startActivity(target.intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        try {
            ctx.startActivity(appDetailsIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun tryStartNormal(ctx: Context, target: Target): Boolean = try {
        ctx.startActivity(target.intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    private fun tryStartRoot(target: Target): Boolean {
        val cmp = "${target.pkg}/${target.cls}"
        // Root bypasses OPLUS_COMPONENT_SAFE for the system activity.
        val out = RootHelper.shell.exec(
            "am start --user 0 -n '$cmp' >/dev/null 2>&1; echo \$?",
        )?.trim()
        return out == "0"
    }

    private fun canHandle(ctx: Context, intent: Intent): Boolean {
        val pm = ctx.packageManager
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0)) != null
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, 0) != null
        }
    }
}
