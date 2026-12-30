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
 * A probed charging-control node. [original] is the value read before the first mutation this session.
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
            node = SysfsNode(c.path, c.polarity, trimmed, c.kind)
            return node
        }
        node = null
        return null
    }

    /** Value that should be present on the node for [suspended] mode. */
    fun valueFor(suspended: Boolean): String? {
        val n = node ?: return null
        return if (n.kind == SysfsNode.Kind.THROTTLE) {
            if (suspended) "1" else "0"
        } else if (suspended) {
            n.polarity.pauseValue
        } else {
            n.polarity.chargeValue
        }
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
            // Re-read just before first write so crash recovery has the true original.
            val now = read(n.path)?.trim()
            node = n.copy(original = now ?: n.original)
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

    /** Write the original value back (or [chargeValue] if unknown). Clears mutation state. */
    fun restoreOriginal(): Boolean {
        val n = node ?: return true
        val value = n.original ?: n.polarity.chargeValue
        val ok = write(n.path, value)
        suspended = false
        mutated = false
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
        sp(ctx).edit()
            .putBoolean(KEY_ACTIVE, mutated || suspended)
            .putString(KEY_PATH, n.path)
            .putString(KEY_CHARGE, n.polarity.chargeValue)
            .putString(KEY_PAUSE, n.polarity.pauseValue)
            .putString(KEY_ORIG, n.original ?: "")
            .putString(KEY_KIND, n.kind.name)
            .putBoolean(KEY_SUSPENDED, suspended)
            .commit()
    }

    fun clearRecovery(ctx: Context) {
        sp(ctx).edit().clear().commit()
    }

    /**
     * If a previous process died while charging was suspended **and** smart charging is
     * no longer enabled, restore the original value so the phone is not left unable to charge.
     * When [ChargePrefs] is still enabled, do nothing — [ChargeService] owns the node.
     * Returns true when a restore was performed.
     */
    fun recoverIfNeeded(ctx: Context): Boolean {
        val p = sp(ctx)
        if (!p.getBoolean(KEY_ACTIVE, false)) return false
        // Feature still on: leave the node alone; ChargeService will probe + ensure().
        if (ChargePrefs.enabled(ctx)) {
            // Reload node metadata so a subsequent ensure() can run without re-probe races.
            val path = p.getString(KEY_PATH, null) ?: return false
            val charge = p.getString(KEY_CHARGE, "1") ?: "1"
            val pause = p.getString(KEY_PAUSE, "0") ?: "0"
            val orig = p.getString(KEY_ORIG, null)?.ifBlank { null }
            val kind = runCatching { SysfsNode.Kind.valueOf(p.getString(KEY_KIND, "ENABLE")!!) }.getOrDefault(SysfsNode.Kind.ENABLE)
            node = SysfsNode(path, SysfsPolarity(charge, pause), orig, kind)
            mutated = true
            suspended = p.getBoolean(KEY_SUSPENDED, false)
            return false
        }
        val path = p.getString(KEY_PATH, null) ?: return false
        val charge = p.getString(KEY_CHARGE, "1") ?: "1"
        val pause = p.getString(KEY_PAUSE, "0") ?: "0"
        val orig = p.getString(KEY_ORIG, null)?.ifBlank { null }
        val kind = runCatching { SysfsNode.Kind.valueOf(p.getString(KEY_KIND, "ENABLE")!!) }.getOrDefault(SysfsNode.Kind.ENABLE)
        node = SysfsNode(path, SysfsPolarity(charge, pause), orig, kind)
        mutated = true
        suspended = p.getBoolean(KEY_SUSPENDED, false)
        val ok = restoreOriginal()
        clearRecovery(ctx)
        return ok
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
