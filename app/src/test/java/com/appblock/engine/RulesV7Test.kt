package com.appblock.engine

import java.time.DayOfWeek
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RULES_VERSION 7 (2026-12-04, owner's call): swap Instagram whole-app weekday ↔ weekend closing
 * hours and drop the Survival Manual test row; every other stored row stays as the phone has it.
 */
class RulesV7Test {

    private fun opensAt(weekday: Int, weekend: Int) = Schedule(
        DayOfWeek.entries.associateWith { day ->
            val reopen = if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) weekend else weekday
            listOf(TimeWindow(0, 6 * 60), TimeWindow(reopen * 60, TimeWindow.DAY_MINUTES))
        },
    )

    private val reelsEvenings = Schedule(DayOfWeek.entries.associateWith { listOf(TimeWindow(18 * 60, 20 * 60)) })
    private val manual = DurableSettings.SURVIVAL_MANUAL
    private val other = Target.forPackage("com.example.other")

    /** Shaped like the phone read on 2026-12-04 (v6): IG closed 06–11 weekdays / 06–13 weekends. */
    private fun phoneV6(): DurableSettings {
        val base = DurableSettings.from(DefaultRules.rules, version = 6, disabled = setOf(Target.TIKTOK))
        val ig = base.targets.getValue(Target.INSTAGRAM_APP).copy(schedule = opensAt(11, 13))
        val reels = base.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).copy(schedule = reelsEvenings)
        return base.copy(
            targets = base.targets + (Target.INSTAGRAM_APP to ig) + (Target.INSTAGRAM_REELS_EXPLORE to reels) +
                (manual to TargetSettings(true, 0, 0, 0)) + (other to TargetSettings(true, 5, 5, 10)),
            exceptionWindowMinutes = 45,
        )
    }

    /** As a version-7 build saw it, so only v7's own step is replayed. */
    private val seed = DurableSettings.from(DefaultRules.rules, version = 7, disabled = setOf(Target.TIKTOK))
    private fun at(day: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, day, h, m) // 2026-12-07 = Monday

    @Test fun `6 to 7 is not a re-seed`() {
        assertEquals(7, DurableSettings.migrate(phoneV6(), seed).version)
    }

    @Test fun `Instagram hours are swapped`() {
        val s = DurableSettings.migrate(phoneV6(), seed).targets.getValue(Target.INSTAGRAM_APP).schedule!!
        assertEquals(opensAt(13, 11), s)
        // Monday: closed 06:00–13:00
        assertTrue(s.allows(at(7, 5, 59)))
        assertFalse(s.allows(at(7, 6)))
        assertFalse(s.allows(at(7, 12, 59)))
        assertTrue(s.allows(at(7, 13)))
        // Saturday: closed 06:00–11:00
        assertFalse(s.allows(at(5, 6)))
        assertFalse(s.allows(at(5, 10, 59)))
        assertTrue(s.allows(at(5, 11)))
    }

    @Test fun `Survival Manual is removed and nothing else moves`() {
        val stored = phoneV6()
        val out = DurableSettings.migrate(stored, seed)
        assertNull(out.targets[manual])
        for ((t, s) in stored.targets) {
            if (t == manual || t == Target.INSTAGRAM_APP) continue
            assertEquals("$t", s, out.targets[t])
        }
        assertEquals(stored.targets.keys - manual, out.targets.keys)
        assertEquals(reelsEvenings, out.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).schedule)
        assertEquals(45, out.exceptionWindowMinutes)
        assertEquals(stored.targets.keys.filter { it != manual }, out.targets.keys.toList())
    }

    @Test fun `the gate sees exactly the Instagram and Survival Manual changes`() {
        val stored = phoneV6()
        val changes = DurableChangeGate.changes(stored, DurableSettings.migrate(stored, seed))
        assertTrue(changes.isNotEmpty())
        assertTrue(changes.all { it.target == Target.INSTAGRAM_APP || it.target == manual })
        assertTrue(changes.any { it.target == manual })
        assertTrue(changes.any { it.target == Target.INSTAGRAM_APP })
    }

    @Test fun `a phone without the Survival Manual row migrates cleanly`() {
        val stored = phoneV6().let { it.copy(targets = it.targets - manual) }
        val out = DurableSettings.migrate(stored, seed)
        assertEquals(opensAt(13, 11), out.targets.getValue(Target.INSTAGRAM_APP).schedule)
        assertEquals(stored.targets.keys, out.targets.keys)
    }
}
