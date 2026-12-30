package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class SysfsChargingControllerTest {

    private class FakeShell : RootShell {
        val files = ConcurrentHashMap<String, String>()
        val writes = ArrayList<Pair<String, String>>()
        override fun exec(cmd: String): String? {
            val cat = Regex("""cat '([^']+)'""").find(cmd)
            if (cat != null) return files[cat.groupValues[1]]
            val echo = Regex("""echo '([^']*)' > '([^']+)'""").find(cmd)
            if (echo != null) {
                val value = echo.groupValues[1]
                val path = echo.groupValues[2]
                writes += path to value
                files[path] = value
                return ""
            }
            return null
        }
    }

    @Test fun probesFirstExistingCandidate() {
        val sh = FakeShell()
        sh.files["/sys/class/power_supply/battery/charging_enabled"] = "1"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/missing", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
            SysfsChargingController.Candidate("/sys/class/power_supply/battery/charging_enabled", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        val n = c.probe()
        assertNotNull(n)
        assertEquals("/sys/class/power_supply/battery/charging_enabled", n!!.path)
        assertEquals("1", n.original)
        assertEquals(SysfsPolarity("1", "0"), n.polarity)
    }

    @Test fun suspendAndAllowUsePolarity() {
        val sh = FakeShell()
        sh.files["/sys/class/power_supply/battery/input_suspend"] = "0"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/sys/class/power_supply/battery/input_suspend", SysfsPolarity("0", "1"), SysfsNode.Kind.SUSPEND),
        ))
        assertNotNull(c.probe())
        assertTrue(c.applySuspend())
        assertEquals("1", sh.files["/sys/class/power_supply/battery/input_suspend"])
        assertTrue(c.suspended)
        assertTrue(c.applyAllow())
        assertEquals("0", sh.files["/sys/class/power_supply/battery/input_suspend"])
        assertFalse(c.suspended)
    }

    @Test fun restoreOriginalAfterMutation() {
        val sh = FakeShell()
        sh.files["/node"] = "1"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/node", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        c.probe()
        c.applySuspend()
        assertEquals("0", sh.files["/node"])
        assertTrue(c.restoreOriginal())
        assertEquals("1", sh.files["/node"])
        assertFalse(c.suspended)
    }

    @Test fun oplusEnablePolarity() {
        val sh = FakeShell()
        sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"] = "1"
        val c = SysfsChargingController(sh)
        val n = c.probe()
        assertNotNull(n)
        assertTrue(n!!.path.contains("oplus") || n.path.contains("mmi_charging_enable"))
        c.applySuspend()
        assertEquals("0", sh.files[n.path])
    }

    @Test fun missingNodesYieldNull() {
        val sh = FakeShell()
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/nope", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        assertNull(c.probe())
        assertFalse(c.applySuspend())
    }

    @Test fun throttleNodeWritesLimit() {
        val sh = FakeShell()
        sh.files["/sys/class/power_supply/battery/charge_control_limit"] = "0"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/sys/class/power_supply/battery/charge_control_limit", SysfsPolarity("0", "1"), SysfsNode.Kind.THROTTLE),
        ))
        c.probe()
        c.applySuspend()
        assertEquals("1", sh.files["/sys/class/power_supply/battery/charge_control_limit"])
        c.applyAllow()
        assertEquals("0", sh.files["/sys/class/power_supply/battery/charge_control_limit"])
    }

    @Test fun ensureReappliesWhenDriverResetsNode() {
        val sh = FakeShell()
        sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"] = "1"
        val c = SysfsChargingController(sh)
        assertNotNull(c.probe())
        assertTrue(c.ensure(wantSuspended = true))
        assertEquals("0", sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"])
        assertTrue(c.matchesDesired(wantSuspended = true))
        // Charger driver rewrites the node behind our back (boot / PD renegotiation).
        sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"] = "1"
        assertFalse(c.matchesDesired(wantSuspended = true))
        val writesBefore = sh.writes.size
        assertTrue(c.ensure(wantSuspended = true))
        assertTrue(sh.writes.size > writesBefore)
        assertEquals("0", sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"])
    }

    @Test fun ensureIsNoopWhenAlreadyMatching() {
        val sh = FakeShell()
        sh.files["/node"] = "0"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/node", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        c.probe()
        c.applySuspend()
        val writesBefore = sh.writes.size
        assertTrue(c.ensure(wantSuspended = true))
        assertEquals(writesBefore, sh.writes.size)
    }

    @Test fun probeWhilePausedDoesNotRecordPauseAsOriginal() {
        val sh = FakeShell()
        // Boot script already wrote pause before the app started.
        sh.files["/sys/class/oplus_chg/battery/mmi_charging_enable"] = "0"
        val c = SysfsChargingController(sh)
        val n = c.probe()
        assertNotNull(n)
        assertEquals("1", n!!.original)
        c.applySuspend() // no-op write of 0
        assertTrue(c.restoreOriginal())
        assertEquals("1", sh.files[n.path])
    }

    @Test fun restoreNeverWritesPoisonedPauseOriginal() {
        val sh = FakeShell()
        sh.files["/node"] = "1"
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/node", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        c.probe()
        // Simulate a poisoned original (older bug / prefs).
        val poisoned = c.node!!.copy(original = "0")
        // Force via suspend capture path: re-read while already paused.
        sh.files["/node"] = "0"
        val c2 = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/node", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        c2.probe()
        assertEquals("1", c2.node!!.original)
        assertTrue(c2.restoreOriginal())
        assertEquals("1", sh.files["/node"])
        // sanitizeOriginal unit check
        assertEquals("1", SysfsChargingController.sanitizeOriginal("0", poisoned))
        assertEquals("1", SysfsChargingController.sanitizeOriginal(null, poisoned))
    }

    @Test fun applySuspendSanitizesPausedLiveValueAsOriginal() {
        val sh = FakeShell()
        sh.files["/node"] = "0" // already paused
        val c = SysfsChargingController(sh, listOf(
            SysfsChargingController.Candidate("/node", SysfsPolarity("1", "0"), SysfsNode.Kind.ENABLE),
        ))
        // Probe already sanitizes; also verify applySuspend path when mutated=false after manual node set.
        assertNotNull(c.probe())
        assertEquals("1", c.node!!.original)
        assertTrue(c.applySuspend())
        assertTrue(c.restoreOriginal())
        assertEquals("1", sh.files["/node"])
    }
}
