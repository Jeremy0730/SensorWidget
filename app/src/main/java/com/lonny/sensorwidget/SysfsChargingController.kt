package com.lonny.sensorwidget

import android.content.Context

/** Runs a shell command (normally via `su -c`). Injectable for unit tests. */
fun interface RootShell {
    fun exec(cmd: String): String?
}

/** Default shell: `su -c …`. */
object SuShell : RootShell {
    override fun exec(cmd: String): String? = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0 && out.isBlank()) null else out.ifBlank { err }
    }.getOrNull()
}

/**
 * How a sysfs node encodes "charging allowed" vs "paused / suspended".
 * [chargeValue] is written to allow charging; [pauseValue] suspends it.
 */
data class SysfsPolarity(val chargeValue: String, val pauseValue: String)

/**
 * A probed charging-control node. [original] is a known charging-enabled value
 * (never a pause / bypass value), used when disabling the feature.
 */
data class SysfsNode(
    val path: String,
    val polarity: SysfsPolarity,
    val original: String?,
    val kind: Kind,
) {
    enum class Kind { ENABLE, SUSPEND, SLATE, THROTTLE }
}

/**
 * Auto-probes OEM / generic charging sysfs nodes, mutates them only after saving originals, and always
 * restores on stop / crash recovery. Pure logic + [RootShell]; Android prefs hold crash-recovery state.
 */
class SysfsChargingController(
    private val shell: RootShell = SuShell,
    private val candidates: List<Candidate> = DEFAULT_CANDIDATES,
) {
    data class Candidate(val path: String, val polarity: SysfsPolarity, val kind: SysfsNode.Kind)

    var node: SysfsNode? = null; private set
    var suspended: Boolean = false; private set
    private var mutated = false

    fun probe(): SysfsNode? {
        for (c in candidates) {
            val raw = read(c.path) ?: continue
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals("null", true)) continue
            // Must look like a numeric / short control value we can write back.
            if (trimmed.length > 8) continue
            val allow = allowValue(c.kind, c.polarity)
            val pause = pauseValue(c.kind, c.polarity)
            // Boot script may have left the node paused — never record that as "original".
            val orig = if (trimmed == pause) allow else trimmed
            node = SysfsNode(c.path, c.polarity, orig, c.kind)
            return node
        }
        node = null
        return null
    }

    /** Value that should be present on the node for [suspended] mode. */
    fun valueFor(suspended: Boolean): String? {
        val n = node ?: return null
        return if (suspended) pauseValue(n.kind, n.polarity) else allowValue(n.kind, n.polarity)
    }

    /** Known charging-enabled value for the current node (never a pause / bypass encoding). */
    fun allowChargingValue(): String? {
        val n = node ?: return null
        return allowValue(n.kind, n.polarity)
    }

    /** True when the live sysfs value already matches the desired mode. */
    fun matchesDesired(wantSuspended: Boolean): Boolean {
        val n = node ?: return false
        val expected = valueFor(wantSuspended) ?: return false
        val now = read(n.path)?.trim() ?: return false
        return now == expected
    }

    /**
     * Write suspend/allow only when the node does not already match.
     * Returns true when the node ends in the desired state (already matched or write ok).
     */
    fun ensure(wantSuspended: Boolean): Boolean {
        if (node == null && probe() == null) return false
        if (matchesDesired(wantSuspended)) {
            suspended = wantSuspended
            return true
        }
        return if (wantSuspended) applySuspend() else applyAllow()
    }

    /** Suspend charging (or throttle if only a limit node was found). */
    fun applySuspend(): Boolean {
        val n = node ?: probe() ?: return false
        if (!mutated) {
            // Re-read just before first write so crash recovery has a true charging-enabled original.
            val now = read(n.path)?.trim()
            node = n.copy(original = sanitizeOriginal(now, n))
            mutated = true
        }
        val value = valueFor(true) ?: return false
        val ok = write(n.path, value)
        if (ok) suspended = true
        return ok
    }

    /** Resume normal charging. */
    fun applyAllow(): Boolean {
        val n = node ?: return false
        val value = valueFor(false) ?: return false
        val ok = write(n.path, value)
        if (ok) suspended = false
        return ok
    }

    /**
     * Restore charging-enabled state. Never writes a pause / bypass value, even if a previous
     * session wrongly persisted one as [SysfsNode.original] (e.g. after a boot-script pause).
     */
    fun restoreOriginal(): Boolean {
        val n = node ?: return true
        val value = sanitizeOriginal(n.original, n)
        val ok = write(n.path, value)
        suspended = false
        mutated = false
        // Keep original sanitized so subsequent saveRecovery cannot re-poison prefs.
        node = n.copy(original = value)
        return ok
    }

    fun read(path: String): String? = shell.exec("cat '$path' 2>/dev/null")
    fun write(path: String, value: String): Boolean {
        val out = shell.exec("echo '$value' > '$path'")
        // Verify when possible.
        val now = read(path)?.trim()
        return now == null || now == value || out != null
    }

    /** Persist enough state for crash recovery. */
    fun saveRecovery(ctx: Context) {
        val n = node ?: run {
            sp(ctx).edit().clear().commit(); return
        }
        val orig = sanitizeOriginal(n.original, n)
        if (orig != n.original) node = n.copy(original = orig)
        sp(ctx).edit()
            .putBoolean(KEY_ACTIVE, mutated || suspended)
            .putString(KEY_PATH, n.path)
            .putString(KEY_CHARGE, n.polarity.chargeValue)
            .putString(KEY_PAUSE, n.polarity.pauseValue)
            .putString(KEY_ORIG, orig)
            .putString(KEY_KIND, n.kind.name)
            .putBoolean(KEY_SUSPENDED, suspended)
            .commit()
    }

    fun clearRecovery(ctx: Context) {
        sp(ctx).edit().clear().commit()
    }

    /**
     * If a previous process died while charging was suspended **and** smart charging is
     * no longer enabled, restore a known charging-enabled value so the phone can charge.
     * When [ChargePrefs] is still enabled, do nothing — [ChargeService] owns the node.
     * Returns true when a restore was performed.
     */
    fun recoverIfNeeded(ctx: Context): Boolean {
        val p = sp(ctx)
        if (!p.getBoolean(KEY_ACTIVE, false)) return false
        // Feature still on: leave the node alone; ChargeService will probe + ensure().
        if (ChargePrefs.enabled(ctx)) {
            // Reload node metadata so a subsequent ensure() can run without re-probe races.
            loadFromPrefs(p)
            return false
        }
        loadFromPrefs(p)
        val ok = restoreOriginal()
        clearRecovery(ctx)
        return ok
    }

    private fun loadFromPrefs(p: android.content.SharedPreferences) {
        val path = p.getString(KEY_PATH, null) ?: return
        val charge = p.getString(KEY_CHARGE, "1") ?: "1"
        val pause = p.getString(KEY_PAUSE, "0") ?: "0"
        val kind = runCatching { SysfsNode.Kind.valueOf(p.getString(KEY_KIND, "ENABLE")!!) }.getOrDefault(SysfsNode.Kind.ENABLE)
        val polarity = SysfsPolarity(charge, pause)
        val rawOrig = p.getString(KEY_ORIG, null)?.ifBlank { null }
        val tmp = SysfsNode(path, polarity, rawOrig, kind)
        node = tmp.copy(original = sanitizeOriginal(rawOrig, tmp))
        mutated = true
        suspended = p.getBoolean(KEY_SUSPENDED, false)
    }

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS = "sysfs_charge"
        private const val KEY_ACTIVE = "active"
        private const val KEY_PATH = "path"
        private const val KEY_CHARGE = "charge"
        private const val KEY_PAUSE = "pause"
        private const val KEY_ORIG = "orig"
        private const val KEY_KIND = "kind"
        private const val KEY_SUSPENDED = "suspended"

        private val ENABLE = SysfsPolarity("1", "0")
        private val SUSPEND = SysfsPolarity("0", "1") // 1 = suspended / slate on

        fun allowValue(kind: SysfsNode.Kind, polarity: SysfsPolarity): String =
            if (kind == SysfsNode.Kind.THROTTLE) "0" else polarity.chargeValue

        fun pauseValue(kind: SysfsNode.Kind, polarity: SysfsPolarity): String =
            if (kind == SysfsNode.Kind.THROTTLE) "1" else polarity.pauseValue

        /**
         * Drop pause / bypass encodings so restore / prefs never leave the phone unable to charge.
         */
        fun sanitizeOriginal(raw: String?, node: SysfsNode): String {
            val allow = allowValue(node.kind, node.polarity)
            val pause = pauseValue(node.kind, node.polarity)
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return allow
            return if (trimmed == pause) allow else trimmed
        }

        val DEFAULT_CANDIDATES = listOf(
            // Oplus / OPPO / OnePlus / ColorOS
            Candidate("/sys/class/oplus_chg/battery/mmi_charging_enable", ENABLE, SysfsNode.Kind.ENABLE),
            Candidate("/sys/class/oplus_chg/battery/chg_enable", ENABLE, SysfsNode.Kind.ENABLE),
            Candidate("/sys/class/oplus_chg/common/chg_enable", ENABLE, SysfsNode.Kind.ENABLE),
            Candidate("/sys/class/oplus_chg/common/cool_down", SUSPEND, SysfsNode.Kind.THROTTLE),
            Candidate("/sys/class/power_supply/battery/mmi_charging_enable", ENABLE, SysfsNode.Kind.ENABLE),
            // Generic / Qualcomm / Samsung
            Candidate("/sys/class/power_supply/battery/charging_enabled", ENABLE, SysfsNode.Kind.ENABLE),
            Candidate("/sys/class/power_supply/battery/battery_charging_enabled", ENABLE, SysfsNode.Kind.ENABLE),
            Candidate("/sys/class/power_supply/battery/input_suspend", SUSPEND, SysfsNode.Kind.SUSPEND),
            Candidate("/sys/class/power_supply/battery/batt_slate_mode", SUSPEND, SysfsNode.Kind.SLATE),
            Candidate("/sys/class/power_supply/battery/charge_control_limit", SUSPEND, SysfsNode.Kind.THROTTLE),
            Candidate("/sys/class/power_supply/usb/input_suspend", SUSPEND, SysfsNode.Kind.SUSPEND),
        )
    }
}
