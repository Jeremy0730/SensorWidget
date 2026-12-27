package com.lonny.sensorwidget

/**
 * Pure policy for thermal / night / bypass smart charging (unit-tested).
 *
 * Inputs come from [BatterySnap], IMU stillness/flatness, ambient light, ADB/USB state,
 * and [AlarmManager.nextAlarmClock]. Outputs are the desired charge mode and a
 * human-readable reason — the [SysfsChargingController] applies them.
 *
 * Precedence: UNPLUGGED → LOW_BATTERY_FLOOR → MANUAL_BYPASS → USB_DEBUG_BYPASS →
 * THERMAL → PRE_ALARM → NIGHT_CAP → ALLOW.
 */
enum class ChargeMode { ALLOW, SUSPEND, THROTTLE }

enum class ChargeReason {
    NONE,
    UNPLUGGED,
    LOW_BATTERY_FLOOR,
    MANUAL_BYPASS,
    USB_DEBUG_BYPASS,
    THERMAL,
    NIGHT_CAP,
    PRE_ALARM,
}

data class ChargeConfig(
    val enabled: Boolean = false,
    val thermalLimitC: Float = 38.0f,
    val thermalHysteresisC: Float = 3.0f,
    val nightCapEnabled: Boolean = true,
    val nightCapPercent: Int = 80,
    val nightResumePercent: Int = 75,
    val preAlarmMinutes: Int = 30,
    val lowBatteryFloor: Int = 20,
    val darkLuxMax: Float = 5f,
    val usbDebugBypassEnabled: Boolean = false,
    val manualBypassEnabled: Boolean = false,
)

data class ChargeSense(
    val plugged: Boolean,
    val level: Int,
    val tempC: Float,
    /** Phone lying flat (gravity ≈ |z|). */
    val flat: Boolean,
    /** IMU stillness for a sustained window. */
    val still: Boolean,
    /** Ambient lux; NaN if unknown. */
    val lux: Float,
    /** Milliseconds until the next alarm clock, or null if none. */
    val msToAlarm: Long?,
    /** True when [BatteryManager.EXTRA_PLUGGED] includes USB. */
    val pluggedUsb: Boolean = false,
    /** True when USB debugging (ADB) is enabled in system settings. */
    val adbEnabled: Boolean = false,
)

data class ChargeDecision(
    val mode: ChargeMode,
    val reason: ChargeReason,
    val nightScene: Boolean,
    val thermalHot: Boolean,
    val preAlarm: Boolean,
)

/**
 * Stateful hysteresis machine. Call [decide] on each sample; [reset] when the feature is turned off.
 */
class ChargePolicy(var config: ChargeConfig = ChargeConfig()) {
    /** Latched: charging was suspended for heat and has not yet cooled below limit − hysteresis. */
    var thermalHold = false; private set
    /** Latched: night 80% cap is holding until level falls to resume % or scene ends. */
    var nightHold = false; private set

    fun reset() {
        thermalHold = false
        nightHold = false
    }

    fun decide(s: ChargeSense): ChargeDecision {
        if (!config.enabled) return ChargeDecision(ChargeMode.ALLOW, ChargeReason.NONE, false, false, false)
        if (!s.plugged) {
            thermalHold = false; nightHold = false
            return ChargeDecision(ChargeMode.ALLOW, ChargeReason.UNPLUGGED, false, false, false)
        }
        // Hard safety: never hold charging suspended at/below the floor.
        if (s.level in 0..config.lowBatteryFloor) {
            thermalHold = false; nightHold = false
            return ChargeDecision(ChargeMode.ALLOW, ChargeReason.LOW_BATTERY_FLOOR, false, false, false)
        }

        val preAlarm = s.msToAlarm != null && s.msToAlarm in 0..(config.preAlarmMinutes * 60_000L)
        val dark = !s.lux.isNaN() && s.lux < config.darkLuxMax
        val nightScene = s.flat && s.still && dark

        // Manual immediate bypass: user asked to stay on bypass power whenever plugged.
        if (config.manualBypassEnabled) {
            return ChargeDecision(ChargeMode.SUSPEND, ChargeReason.MANUAL_BYPASS, nightScene, false, preAlarm)
        }

        // USB debugging auto-bypass: USB cable + ADB on → suspend charging (bypass supply).
        if (config.usbDebugBypassEnabled && s.pluggedUsb && s.adbEnabled) {
            return ChargeDecision(ChargeMode.SUSPEND, ChargeReason.USB_DEBUG_BYPASS, nightScene, false, preAlarm)
        }

        // Thermal hysteresis.
        if (s.tempC >= config.thermalLimitC) thermalHold = true
        else if (s.tempC <= config.thermalLimitC - config.thermalHysteresisC) thermalHold = false

        if (thermalHold) {
            return ChargeDecision(ChargeMode.SUSPEND, ChargeReason.THERMAL, nightScene, true, preAlarm)
        }

        // Pre-alarm window wins over the night cap so the phone can top up to 100%.
        if (preAlarm) {
            nightHold = false
            return ChargeDecision(ChargeMode.ALLOW, ChargeReason.PRE_ALARM, nightScene, false, true)
        }

        if (config.nightCapEnabled && nightScene) {
            if (s.level >= config.nightCapPercent) nightHold = true
            else if (s.level <= config.nightResumePercent) nightHold = false
            if (nightHold) {
                return ChargeDecision(ChargeMode.SUSPEND, ChargeReason.NIGHT_CAP, true, false, false)
            }
        } else {
            nightHold = false
        }

        return ChargeDecision(ChargeMode.ALLOW, ChargeReason.NONE, nightScene, false, false)
    }
}
