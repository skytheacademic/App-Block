package com.appblock.engine

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureFolderTest {

    private val settings = SecureFolderGate.SETTINGS_PACKAGE
    private val prompt = SecureFolderGate.PROMPT_PACKAGE
    private val gate = SecureFolderGate.GATE_CLASS

    // ---- the gate latch: the event sequence measured on the S25 FE, 2026-12-01 ----

    @Test fun `the measured unlock sequence arms the door for both windows`() {
        val g = SecureFolderGate()
        g.onWindowState("com.sec.android.app.launcher", "com.sec.android.app.launcher.Launcher", 0)
        g.onWindowState(settings, gate, 100)
        g.onWindowState(prompt, "android.widget.FrameLayout", 300)
        assertTrue(g.isDoor(settings, 400))
        assertTrue(g.isDoor(prompt, 400))
    }

    @Test fun `ordinary Settings is never the door`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, "com.android.settings.Settings", 0)
        assertFalse(g.isDoor(settings, 10))
    }

    @Test fun `a fingerprint prompt for any other app is never the door`() {
        val g = SecureFolderGate()
        g.onWindowState("com.example.bank", "com.example.bank.Login", 0)
        g.onWindowState(prompt, "android.widget.FrameLayout", 10)
        assertFalse(g.isDoor(prompt, 20))
    }

    @Test fun `the password fallback stays the door`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        g.onWindowState(settings, "com.android.settings.password.ConfirmLockPassword\$InternalActivity", 50)
        assertTrue(g.isDoor(settings, 60))
    }

    @Test fun `going Home disarms it`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        g.onWindowState("com.sec.android.app.launcher", "com.sec.android.app.launcher.Launcher", 50)
        assertFalse(g.isDoor(settings, 60))
    }

    @Test fun `moving to another Settings page disarms it`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        g.onWindowState(settings, "com.android.settings.SubSettings", 50)
        assertFalse(g.isDoor(settings, 60))
    }

    @Test fun `system chrome over the door does not disarm it`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        g.onWindowState("com.android.systemui", null, 50)
        assertTrue(g.isDoor(prompt, 60))
    }

    @Test fun `a missed disarm expires after the TTL`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        assertTrue(g.isDoor(settings, SecureFolderGate.TTL_MS))
        assertFalse(g.isDoor(settings, SecureFolderGate.TTL_MS + 1))
        // and stays expired
        assertFalse(g.isDoor(settings, SecureFolderGate.TTL_MS + 2))
    }

    @Test fun `only the gate packages can be the door`() {
        val g = SecureFolderGate()
        g.onWindowState(settings, gate, 0)
        assertFalse(g.isDoor("com.sec.android.app.launcher", 10))
    }

    // ---- container-only browsers ----

    @Test fun `a browser missing from user 0 is a container browser`() {
        assertTrue(SecureFolderGate.isContainerBrowser("com.brave.browser", user0Browsers = setOf("com.android.chrome")))
        assertTrue(SecureFolderGate.isContainerBrowser("com.sec.android.app.sbrowser", user0Browsers = emptySet()))
    }

    @Test fun `a browser installed in user 0 is not`() {
        assertFalse(SecureFolderGate.isContainerBrowser("com.android.chrome", user0Browsers = setOf("com.android.chrome")))
    }

    @Test fun `a non-browser missing from user 0 is not - no guessing about system dialogs`() {
        assertFalse(SecureFolderGate.isContainerBrowser("com.google.android.permissioncontroller", emptySet()))
    }

    // ---- target wiring ----

    @Test fun `the folder's own package maps to the target and is unofferable`() {
        assertEquals(Target.SECURE_FOLDER, AppTargets.targetFor("com.samsung.knox.securefolder"))
        assertTrue("com.samsung.knox.securefolder" in AppTargets.unofferablePackages)
        assertTrue(AppTargets.isEnforced(Target.SECURE_FOLDER))
        assertTrue(Target.SECURE_FOLDER in Target.BUILT_INS)
    }

    // ---- the schedule: closed 06:00-16:00 Mon-Fri (user's call 2026-12-01) ----

    private val rule = DefaultRules.ruleFor(Target.SECURE_FOLDER)!!
    private val schedule = rule.schedule!!

    // 2026-11-30 is a Monday.
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        LocalDateTime.of(2026, 11, 30, hour, minute).plusDays(day.toLong())

    @Test fun `it is schedule-only`() {
        assertEquals(RuleMode.ScheduleOnly, rule.mode)
    }

    @Test fun `weekday daytime is closed, edges exact`() {
        for (d in 0..4) {
            assertTrue(schedule.allows(at(d, 5, 59)))
            assertFalse(schedule.allows(at(d, 6, 0)))
            assertFalse(schedule.allows(at(d, 12, 0)))
            assertFalse(schedule.allows(at(d, 15, 59)))
            assertTrue(schedule.allows(at(d, 16, 0)))
            assertTrue(schedule.allows(at(d, 23, 59)))
        }
    }

    @Test fun `weekends are open all day`() {
        for (d in 5..6) for (h in 0..23) assertTrue(schedule.allows(at(d, h)))
    }

    @Test fun `a block reopens at 16 00 the same day`() {
        assertEquals(at(2, 16), schedule.nextOpening(at(2, 9, 30)))
    }

    @Test fun `the engine blocks the target inside the window and allows it outside`() {
        assertFalse(PolicyEngine.scheduleAllows(schedule, at(0, 10)))
        assertTrue(PolicyEngine.scheduleAllows(schedule, at(5, 10)))
    }

    // ---- RULES_VERSION 6 is additive ----

    private val reelsEvenings = Schedule(java.time.DayOfWeek.entries.associateWith { listOf(TimeWindow(18 * 60, 20 * 60)) })

    /** Shaped like the phone on 2026-12-01: off the v5 defaults, plus a picker-added app. */
    private fun phoneV5(): DurableSettings {
        val v5 = DurableSettings.from(DefaultRules.rules.filterNot { it.target == Target.SECURE_FOLDER }, version = 5, disabled = setOf(Target.TIKTOK))
        val reels = v5.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).copy(schedule = reelsEvenings)
        val manual = Target.forPackage("com.example.survival")
        return v5.copy(
            targets = v5.targets + (Target.INSTAGRAM_REELS_EXPLORE to reels) +
                (manual to TargetSettings(true, 0, 0, 0)),
            exceptionWindowMinutes = 45,
        )
    }

    private val seed = DurableSettings.from(DefaultRules.rules, disabled = setOf(Target.TIKTOK))

    @Test fun `5 to 6 keeps every stored row and adds Secure Folder`() {
        val stored = phoneV5()
        val out = DurableSettings.migrate(stored, seed)
        assertEquals(DurableSettings.RULES_VERSION, out.version)
        // The later v8 patch adds holiday rules; everything else is as stored.
        for ((t, s) in stored.targets) assertEquals(s.copy(holiday = null), out.targets.getValue(t).copy(holiday = null))
        assertEquals(seed.targets.getValue(Target.SECURE_FOLDER), out.targets[Target.SECURE_FOLDER])
        assertEquals(reelsEvenings, out.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).schedule)
        assertEquals(45, out.exceptionWindowMinutes)
    }

    @Test fun `the new built-in lands after the built-ins and before picked apps`() {
        val keys = DurableSettings.migrate(phoneV5(), seed).targets.keys.toList()
        assertEquals(Target.SECURE_FOLDER, keys[keys.indexOf(Target.X) + 1])
        assertTrue(keys.last().userPackage != null)
    }

    @Test fun `the additive path is a tightening under the change gate`() {
        val stored = phoneV5()
        val out = DurableSettings.migrate(stored, seed)
        assertTrue(DurableChangeGate.changes(stored, out).none { it.direction == ChangeDirection.LOOSEN })
    }

    @Test fun `a non-additive gap still re-seeds built-ins and keeps picked apps`() {
        val stored = phoneV5().copy(version = 4)
        val out = DurableSettings.migrate(stored, seed)
        assertNull(out.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).schedule)
        assertTrue(out.targets.keys.any { it.userPackage == "com.example.survival" })
    }

    @Test fun `a downgrade re-seeds`() {
        val stored = phoneV5().copy(version = DurableSettings.RULES_VERSION + 1)
        val out = DurableSettings.migrate(stored, seed)
        assertEquals(seed.version, out.version)
        assertNull(out.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).schedule)
    }
}
