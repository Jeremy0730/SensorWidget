package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargePolicyTest {

    private fun sense(
        plugged: Boolean = true,
        level: Int = 50,
        tempC: Float = 30f,
        flat: Boolean = false,
        still: Boolean = false,
        lux: Float = 100f,
        msToAlarm: Long? = null,
        pluggedUsb: Boolean = false,
        adbEnabled: Boolean = false,
    ) = ChargeSense(plugged, level, tempC, flat, still, lux, msToAlarm, pluggedUsb, adbEnabled)

    @Test fun disabledAlwaysAllows() {
        val p = ChargePolicy(ChargeConfig(enabled = false))
        val d = p.decide(sense(tempC = 45f, level = 90, flat = true, still = true, lux = 0f))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.NONE, d.reason)
    }

    @Test fun unplugClearsHysteresis() {
        val p = ChargePolicy(ChargeConfig(enabled = true))
        p.decide(sense(tempC = 40f))
        assertTrue(p.thermalHold)
        val d = p.decide(sense(plugged = false, tempC = 40f))
        assertEquals(ChargeReason.UNPLUGGED, d.reason)
        assertFalse(p.thermalHold)
        assertEquals(ChargeMode.ALLOW, d.mode)
    }

    @Test fun thermalHysteresisDoesNotOscillate() {
        val p = ChargePolicy(ChargeConfig(enabled = true, thermalLimitC = 38f, thermalHysteresisC = 3f))
        assertEquals(ChargeMode.SUSPEND, p.decide(sense(tempC = 38.5f)).mode)
        // Between resume and limit: still held.
        assertEquals(ChargeMode.SUSPEND, p.decide(sense(tempC = 36.5f)).mode)
        assertTrue(p.thermalHold)
        // Cool enough to resume.
        val cool = p.decide(sense(tempC = 34.5f))
        assertEquals(ChargeMode.ALLOW, cool.mode)
        assertFalse(p.thermalHold)
    }

    @Test fun lowBatteryFloorNeverSuspends() {
        val p = ChargePolicy(ChargeConfig(enabled = true, lowBatteryFloor = 20))
        p.decide(sense(tempC = 42f, level = 50)) // latch thermal
        val d = p.decide(sense(tempC = 42f, level = 18))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.LOW_BATTERY_FLOOR, d.reason)
        assertFalse(p.thermalHold)
    }

    @Test fun nightCapRequiresFlatStillDark() {
        val p = ChargePolicy(ChargeConfig(enabled = true, nightCapEnabled = true, nightCapPercent = 80, nightResumePercent = 75))
        // Missing dark → no night scene.
        assertEquals(ChargeMode.ALLOW, p.decide(sense(level = 85, flat = true, still = true, lux = 50f)).mode)
        // Night scene at 85% → suspend.
        val d = p.decide(sense(level = 85, flat = true, still = true, lux = 1f))
        assertEquals(ChargeMode.SUSPEND, d.mode)
        assertEquals(ChargeReason.NIGHT_CAP, d.reason)
        assertTrue(d.nightScene)
        // Hysteresis: still hold at 78%.
        assertEquals(ChargeMode.SUSPEND, p.decide(sense(level = 78, flat = true, still = true, lux = 1f)).mode)
        // Drop to resume %.
        assertEquals(ChargeMode.ALLOW, p.decide(sense(level = 74, flat = true, still = true, lux = 1f)).mode)
    }

    @Test fun pickupExitsNightCap() {
        val p = ChargePolicy(ChargeConfig(enabled = true))
        p.decide(sense(level = 90, flat = true, still = true, lux = 0f))
        assertTrue(p.nightHold)
        val wake = p.decide(sense(level = 90, flat = false, still = false, lux = 80f))
        assertEquals(ChargeMode.ALLOW, wake.mode)
        assertFalse(p.nightHold)
    }

    @Test fun preAlarmTopsUpOverNightCap() {
        val p = ChargePolicy(ChargeConfig(enabled = true, preAlarmMinutes = 30, nightCapPercent = 80))
        p.decide(sense(level = 90, flat = true, still = true, lux = 0f))
        assertTrue(p.nightHold)
        val d = p.decide(sense(level = 90, flat = true, still = true, lux = 0f, msToAlarm = 10 * 60_000L))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.PRE_ALARM, d.reason)
        assertTrue(d.preAlarm)
        assertFalse(p.nightHold)
    }

    @Test fun preAlarmOutsideWindowIgnored() {
        val p = ChargePolicy(ChargeConfig(enabled = true, preAlarmMinutes = 30))
        val d = p.decide(sense(level = 90, flat = true, still = true, lux = 0f, msToAlarm = 60 * 60_000L))
        assertEquals(ChargeReason.NIGHT_CAP, d.reason)
    }

    @Test fun thermalBeatsNight() {
        val p = ChargePolicy(ChargeConfig(enabled = true))
        val d = p.decide(sense(tempC = 40f, level = 90, flat = true, still = true, lux = 0f))
        assertEquals(ChargeReason.THERMAL, d.reason)
    }

    @Test fun resetClearsLatches() {
        val p = ChargePolicy(ChargeConfig(enabled = true))
        p.decide(sense(tempC = 40f, level = 90, flat = true, still = true, lux = 0f))
        p.reset()
        assertFalse(p.thermalHold)
        assertFalse(p.nightHold)
    }

    // ---------- USB debugging auto-bypass ----------

    @Test fun usbDebugBypassActiveOnUsbAndAdb() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true))
        val d = p.decide(sense(pluggedUsb = true, adbEnabled = true, level = 55, tempC = 30f))
        assertEquals(ChargeMode.SUSPEND, d.mode)
        assertEquals(ChargeReason.USB_DEBUG_BYPASS, d.reason)
    }

    @Test fun usbDebugBypassInactiveOnAc() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true))
        val d = p.decide(sense(pluggedUsb = false, adbEnabled = true, level = 55))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.NONE, d.reason)
    }

    @Test fun usbDebugBypassInactiveWhenAdbOff() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true))
        val d = p.decide(sense(pluggedUsb = true, adbEnabled = false, level = 55))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.NONE, d.reason)
    }

    @Test fun usbDebugBypassOverriddenByLowBatteryFloor() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true, lowBatteryFloor = 20))
        val d = p.decide(sense(pluggedUsb = true, adbEnabled = true, level = 18))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.LOW_BATTERY_FLOOR, d.reason)
    }

    @Test fun usbDebugBypassOverriddenByUnplugged() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true))
        val d = p.decide(sense(plugged = false, pluggedUsb = true, adbEnabled = true, level = 55))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.UNPLUGGED, d.reason)
    }

    @Test fun usbDebugBypassBeatsThermalAndNight() {
        val p = ChargePolicy(ChargeConfig(enabled = true, usbDebugBypassEnabled = true))
        val d = p.decide(
            sense(
                pluggedUsb = true,
                adbEnabled = true,
                tempC = 42f,
                level = 90,
                flat = true,
                still = true,
                lux = 0f,
            ),
        )
        assertEquals(ChargeReason.USB_DEBUG_BYPASS, d.reason)
        assertEquals(ChargeMode.SUSPEND, d.mode)
    }

    // ---------- Manual immediate bypass ----------

    @Test fun manualBypassActiveWhenPlugged() {
        val p = ChargePolicy(ChargeConfig(enabled = true, manualBypassEnabled = true))
        val d = p.decide(sense(level = 60, tempC = 30f))
        assertEquals(ChargeMode.SUSPEND, d.mode)
        assertEquals(ChargeReason.MANUAL_BYPASS, d.reason)
    }

    @Test fun manualBypassOverriddenByLowBatteryFloor() {
        val p = ChargePolicy(ChargeConfig(enabled = true, manualBypassEnabled = true, lowBatteryFloor = 20))
        val d = p.decide(sense(level = 15, tempC = 42f))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.LOW_BATTERY_FLOOR, d.reason)
    }

    @Test fun manualBypassOverriddenByUnplugged() {
        val p = ChargePolicy(ChargeConfig(enabled = true, manualBypassEnabled = true))
        val d = p.decide(sense(plugged = false, level = 60))
        assertEquals(ChargeMode.ALLOW, d.mode)
        assertEquals(ChargeReason.UNPLUGGED, d.reason)
    }

    @Test fun manualBypassPrecedenceOverThermalPreAlarmNightAndUsb() {
        val p = ChargePolicy(
            ChargeConfig(
                enabled = true,
                manualBypassEnabled = true,
                usbDebugBypassEnabled = true,
                nightCapEnabled = true,
            ),
        )
        val d = p.decide(
            sense(
                pluggedUsb = true,
                adbEnabled = true,
                tempC = 42f,
                level = 90,
                flat = true,
                still = true,
                lux = 0f,
                msToAlarm = 5 * 60_000L,
            ),
        )
        assertEquals(ChargeReason.MANUAL_BYPASS, d.reason)
        assertEquals(ChargeMode.SUSPEND, d.mode)
    }

    @Test fun manualBypassInactiveWhenToggleOff() {
        val p = ChargePolicy(ChargeConfig(enabled = true, manualBypassEnabled = false))
        val d = p.decide(sense(level = 60))
        assertEquals(ChargeReason.NONE, d.reason)
        assertEquals(ChargeMode.ALLOW, d.mode)
    }
}
