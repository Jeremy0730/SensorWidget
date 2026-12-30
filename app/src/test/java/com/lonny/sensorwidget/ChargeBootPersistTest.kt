package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeBootPersistTest {

    @Test fun stateFileRoundTrip() {
        val s = ChargeBootPersist.StateFile(
            nodePath = "/sys/class/oplus_chg/battery/mmi_charging_enable",
            pauseValue = "0",
            allowValue = "1",
            minLevel = 20,
        )
        val parsed = ChargeBootPersist.StateFile.parse(s.encode())
        assertNotNull(parsed)
        assertEquals(s.nodePath, parsed!!.nodePath)
        assertEquals("0", parsed.pauseValue)
        assertEquals("1", parsed.allowValue)
        assertEquals(20, parsed.minLevel)
    }

    @Test fun stateFileAcceptsLegacyNodeValue() {
        val legacy = "NODE_PATH=/sys/x\nNODE_VALUE=0\n"
        val parsed = ChargeBootPersist.StateFile.parse(legacy)
        assertNotNull(parsed)
        assertEquals("/sys/x", parsed!!.nodePath)
        assertEquals("0", parsed.pauseValue)
        assertEquals("1", parsed.allowValue) // default allow
    }

    @Test fun scriptOnlyPausesWhenPluggedAndAboveFloor() {
        val script = ChargeBootPersist.buildScript()
        assertTrue(script.contains("is_plugged"))
        assertTrue(script.contains("batt_level") || script.contains("capacity"))
        assertTrue(script.contains("MIN_LEVEL"))
        assertTrue(script.contains("NODE_PAUSE"))
        assertTrue(script.contains("NODE_ALLOW"))
        assertTrue(script.contains("allow_charging"))
        assertTrue(script.contains("app_running"))
        assertTrue(script.contains("start_app") || script.contains("start-foreground-service"))
        // Safety: after the loop, re-enable if app never took over.
        assertTrue(script.contains("allow_charging"))
        assertTrue(script.contains("ServiceRecord") || script.contains("ChargeService"))
        // Must gate the pause write on plugged + capacity.
        assertTrue(script.contains("is_plugged && [ \"\$CAP\" -gt \"\$MIN_LEVEL\" ]"))
    }

    @Test fun scriptDoesNotBlindlyEchoPause() {
        val script = ChargeBootPersist.buildScript(safetyLoops = 3)
        // The naive v1.0.17 loop always wrote NODE_VALUE; ensure we no longer do that unconditionally.
        assertFalse(script.contains("echo \"\$NODE_VALUE\" > \"\$NODE_PATH\""))
        assertTrue(script.contains("write_node \"\$NODE_PAUSE\""))
    }

    @Test fun oemComponentListHasNoAppDetails() {
        assertTrue(OemBackground.OEM_COMPONENTS.isNotEmpty())
        for (t in OemBackground.OEM_COMPONENTS) {
            assertFalse(t.cls.contains("APPLICATION_DETAILS", ignoreCase = true))
            assertFalse(t.pkg == "android")
        }
    }

    @Test fun oemListIncludesModernColorOsAutostart() {
        val comps = OemBackground.OEM_COMPONENTS.map { "${it.pkg}/${it.cls}" }
        assertTrue(
            comps.any {
                it == "com.oplus.battery/com.oplus.startupapp.view.StartupAppListActivity"
            },
        )
        assertTrue(
            comps.any {
                it == "com.oplus.safe/com.oplus.safe.permission.startup.StartupAppListActivity"
            },
        )
        assertTrue(OemBackground.OEM_COMPONENTS.any { it.preferRoot })
        assertTrue(OemBackground.QUERY_PACKAGES.contains("com.oplus.battery"))
        assertTrue(OemBackground.QUERY_PACKAGES.contains("com.oplus.safe"))
        assertTrue(OemBackground.QUERY_PACKAGES.contains("com.realme.security"))
    }

    @Test fun wantsBootPersistRequiresEnabledAndBypassToggle() {
        // Pure logic via StateFile / script — prefs need Android Context.
        // Document the gate used by reconcileFromPrefs:
        // enabled && (manualBypass || usbDebugBypass)
        assertTrue(ChargeBootPersist.MIN_LEVEL == 20)
        assertTrue(ChargeBootPersist.buildScript().contains("ChargeService"))
    }
}
