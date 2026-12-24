package com.appblock.engine

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Holiday mode (RULES_VERSION 8, 2026-12-24): built-in dates, per-target holiday cap and hours. */
class HolidayModeTest {

    private val calendar = HolidayCalendar(setOf(MonthDay.of(3, 14))) // a stand-in private date
    private val seed = DurableSettings.from(DefaultRules.rules, disabled = DefaultRules.seededOff)

    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = LocalDateTime.of(y, m, d, h, min)

    private fun holidaysIn(year: Int): List<LocalDate> =
        generateSequence(LocalDate.of(year, 1, 1)) { it.plusDays(1) }
            .takeWhile { it.year == year }
            .filter { calendar.isHoliday(it) }
            .toList()

    // ---- dates ----

    @Test fun `2027 holidays are exactly the owner's list`() {
        fun d(m: Int, day: Int) = LocalDate.of(2027, m, day)
        assertEquals(
            listOf(
                d(1, 1), d(3, 14), d(5, 31), d(7, 4), d(9, 6),
                d(11, 25), d(11, 26), d(12, 24), d(12, 25), d(12, 31),
            ),
            holidaysIn(2027),
        )
    }

    @Test fun `floating dates stay correct across years`() {
        for (year in 2026..2040) {
            // Nine built-in dates plus the private one, every year.
            assertEquals("$year", 10, holidaysIn(year).size)
        }
        assertTrue(calendar.isHoliday(LocalDate.of(2026, 11, 26)))
        assertTrue(calendar.isHoliday(LocalDate.of(2026, 11, 27)))
        assertFalse(calendar.isHoliday(LocalDate.of(2026, 11, 20)))
    }

    @Test fun `no private date without a seed line`() {
        assertFalse(HolidayCalendar().isHoliday(LocalDate.of(2027, 3, 14)))
    }

    // ---- what a holiday changes ----

    private fun coordinator(clock: FakeClock, store: EngineStore = InMemoryEngineStore()) = BudgetCoordinator(
        clock, store, FakeIntegrity(), RuleSource { seed.toRules() }, calendar = calendar,
    )

    private fun status(now: LocalDateTime, target: Target) =
        coordinator(FakeClock(local = now)).snapshot().first { it.target == target }

    @Test fun `Instagram and Secure Folder are open all day on Christmas and closed the day after next`() {
        // Friday 25 Dec 2026, 10:00: a weekday morning that would normally be closed.
        assertFalse(status(at(2026, 12, 25, 10), Target.INSTAGRAM_APP).blockedBySchedule)
        assertFalse(status(at(2026, 12, 25, 10), Target.SECURE_FOLDER).blockedBySchedule)
        // Monday 28 Dec, same time.
        assertTrue(status(at(2026, 12, 28, 10), Target.INSTAGRAM_APP).blockedBySchedule)
        assertTrue(status(at(2026, 12, 28, 10), Target.SECURE_FOLDER).blockedBySchedule)
    }

    @Test fun `holiday caps replace the day's, and the ceiling does not clip them`() {
        val x = status(at(2026, 12, 25, 10), Target.X)
        assertEquals(60, x.normalCapMinutes)
        assertEquals(60, x.effectiveCapMinutes)
        assertEquals(60, x.exceptionMaxMinutes) // no headroom left for an exception
        assertEquals(30, status(at(2026, 12, 25, 10), Target.INSTAGRAM_REELS_EXPLORE).effectiveCapMinutes)

        val ordinary = status(at(2026, 12, 28, 10), Target.X)
        assertEquals(15, ordinary.effectiveCapMinutes)
        assertEquals(40, ordinary.exceptionMaxMinutes)
    }

    @Test fun `a holiday lasts from 4am to 4am`() {
        // 03:59 on the 24th still belongs to the 23rd.
        assertEquals(15, status(at(2026, 12, 24, 3, 59), Target.X).effectiveCapMinutes)
        assertEquals(60, status(at(2026, 12, 24, 4), Target.X).effectiveCapMinutes)
        // 03:59 on the 26th is still the 25th.
        assertEquals(60, status(at(2026, 12, 26, 3, 59), Target.X).effectiveCapMinutes)
        // 26 Dec 2026 is a Saturday: the weekend cap returns.
        assertEquals(20, status(at(2026, 12, 26, 4), Target.X).effectiveCapMinutes)
    }

    @Test fun `X keeps running past the old ceiling and blocks at 60 minutes`() {
        val clock = FakeClock(local = at(2026, 12, 25, 10))
        val c = coordinator(clock)
        c.onForeground("com.twitter.android")
        clock.advance(59 * 60_000L)
        assertEquals(Access.ALLOW, c.tick().access)
        clock.advance(2 * 60_000L)
        assertEquals(BlockReason.BUDGET, c.tick().reason)
    }

    // ---- hours ----

    private val evenings = Schedule(java.time.DayOfWeek.entries.associateWith { listOf(TimeWindow(18 * 60, 20 * 60)) })
    private val holidayNoon = HolidayRule(30, listOf(TimeWindow(12 * 60, 14 * 60)))

    private fun next(schedule: Schedule?, holiday: HolidayRule, now: LocalDateTime) =
        PolicyEngine.nextOpening(schedule, holiday, now, calendar)

    @Test fun `holiday hours replace the weekly schedule`() {
        assertTrue(PolicyEngine.scheduleAllows(evenings, holidayNoon, at(2026, 12, 25, 12), calendar))
        assertFalse(PolicyEngine.scheduleAllows(evenings, holidayNoon, at(2026, 12, 25, 19), calendar))
        assertTrue(PolicyEngine.scheduleAllows(evenings, holidayNoon, at(2026, 12, 28, 19), calendar))
    }

    @Test fun `next opening looks into and out of a holiday`() {
        // The day before: tonight's ordinary window.
        assertEquals(at(2026, 12, 23, 18), next(evenings, holidayNoon, at(2026, 12, 23, 10)))
        // After the ordinary window on the 23rd: the holiday's noon window, not 18:00.
        assertEquals(at(2026, 12, 24, 12), next(evenings, holidayNoon, at(2026, 12, 23, 21)))
        // After the last holiday window on the 25th: the ordinary evening of the 26th.
        assertEquals(at(2026, 12, 26, 18), next(evenings, holidayNoon, at(2026, 12, 25, 15)))
    }

    @Test fun `an unrestricted target with shut holiday hours reopens at the 4am roll`() {
        assertEquals(
            at(2026, 12, 26, 4),
            next(null, HolidayRule(0, emptyList()), at(2026, 12, 25, 10)),
        )
    }

    @Test fun `the block screen quotes the holiday opening`() {
        val facts = BlockFacts.forTarget(
            BlockReason.SCHEDULE, evenings, false, at(2026, 12, 25, 10), 0L, holidayNoon, calendar,
        )
        assertEquals(12 * 60, (facts.returns as BlockFacts.Returns.AtWindow).minuteOfDay)
    }

    // ---- storage + migration ----

    /** The four built-ins as a v7 phone holds them: no holiday rules, plus a hand-made evening window. */
    private fun phoneV7(): DurableSettings {
        val app = Target.forPackage("com.example.picked")
        val targets = seed.targets.mapValues { it.value.copy(holiday = null) } +
            (Target.INSTAGRAM_REELS_EXPLORE to
                seed.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).copy(holiday = null, schedule = evenings)) +
            (app to TargetSettings(true, 5, 5, 10))
        return DurableSettings(7, targets, 45)
    }

    @Test fun `7 to 8 adds the holiday rules and moves nothing else`() {
        val before = phoneV7()
        val after = DurableSettings.migrate(before, seed)
        assertEquals(8, after.version)
        assertEquals(before.targets.keys.toList(), after.targets.keys.toList())
        assertEquals(before.exceptionWindowMinutes, after.exceptionWindowMinutes)
        for ((target, row) in before.targets) {
            assertEquals("$target", row, after.targets.getValue(target).copy(holiday = null))
            if (target.userPackage == null) {
                assertEquals("$target", seed.targets[target]?.holiday, after.targets.getValue(target).holiday)
            }
        }
        assertNull(after.targets.getValue(Target.TIKTOK).holiday)
    }

    @Test fun `7 to 8 opens a picked app at any time on holidays under its normal cap`() {
        val picked = Target.forPackage("com.example.other")
        val evenings = Schedule(DayOfWeek.entries.associateWith { listOf(TimeWindow(19 * 60, 21 * 60)) })
        val before = phoneV7().let {
            it.copy(targets = it.targets + (picked to TargetSettings(true, 25, 25, 25, schedule = evenings)))
        }
        val after = DurableSettings.migrate(before, seed)
        assertEquals(HolidayRule(minutes = 25, hours = null), after.targets.getValue(picked).holiday)
        assertEquals(evenings, after.targets.getValue(picked).schedule)
    }

    @Test fun `holiday rules survive the codec`() {
        val settings = phoneV7().let {
            it.copy(targets = it.targets + (Target.X to it.targets.getValue(Target.X).copy(holiday = holidayNoon)) +
                (Target.SECURE_FOLDER to it.targets.getValue(Target.SECURE_FOLDER).copy(holiday = HolidayRule(0, emptyList()))) +
                (Target.INSTAGRAM_APP to it.targets.getValue(Target.INSTAGRAM_APP).copy(holiday = HolidayRule(0))))
        }
        assertEquals(settings, EngineCodec.decodeDurable(EngineCodec.encodeDurable(settings)))
    }

    @Test fun `a damaged holiday field fails the whole decode`() {
        // Built with the encoder, then damaged: no hand-written config string in a public repo.
        val x = seed.targets.getValue(Target.X).copy(holiday = HolidayRule(60))
        val good = EngineCodec.encodeDurable(seed.copy(targets = mapOf(Target.X to x)))
        assertNotNull(EngineCodec.decodeDurable(good))
        assertTrue(good, good.endsWith("60;*"))
        assertNull(EngineCodec.decodeDurable(good.removeSuffix("60;*") + "sixty"))
        assertNull(EngineCodec.decodeDurable(good.removeSuffix("*") + "12"))
    }

    // ---- the gate ----

    private fun settingsWithX(row: TargetSettings) = DurableSettings(8, mapOf(Target.X to row), 60)
    private val plainX = TargetSettings(true, 15, 20, 40)

    private fun changes(a: TargetSettings, b: TargetSettings) =
        DurableChangeGate.changes(settingsWithX(a), settingsWithX(b))

    @Test fun `adding or raising a holiday cap is one loosening`() {
        val added = changes(plainX, plainX.copy(holiday = HolidayRule(60)))
        assertEquals(listOf(ChangeDirection.LOOSEN), added.map { it.direction })
        val raised = changes(plainX.copy(holiday = HolidayRule(60)), plainX.copy(holiday = HolidayRule(90)))
        assertEquals(listOf(ChangeDirection.LOOSEN), raised.map { it.direction })
    }

    @Test fun `lowering or tightening a holiday rule is free`() {
        val lowered = changes(plainX.copy(holiday = HolidayRule(60)), plainX.copy(holiday = HolidayRule(30)))
        assertEquals(listOf(ChangeDirection.TIGHTEN), lowered.map { it.direction })
        val stricter = changes(plainX, plainX.copy(holiday = HolidayRule(10)))
        assertEquals(listOf(ChangeDirection.TIGHTEN), stricter.map { it.direction })
    }

    @Test fun `a holiday cap above the weekday cap but below the weekend's still loosens`() {
        val d = changes(plainX, plainX.copy(holiday = HolidayRule(18)))
        assertEquals(ChangeDirection.LOOSEN, d.single().direction)
    }

    @Test fun `removing a generous holiday rule is free, removing a strict one loosens`() {
        assertEquals(
            ChangeDirection.TIGHTEN,
            changes(plainX.copy(holiday = HolidayRule(60)), plainX).single().direction,
        )
        assertEquals(
            ChangeDirection.LOOSEN,
            changes(plainX.copy(holiday = HolidayRule(5)), plainX).single().direction,
        )
    }

    @Test fun `a weekday edit is not reported a second time as a holiday change`() {
        val d = changes(plainX, plainX.copy(weekdayMinutes = 25))
        assertEquals(1, d.size)
    }

    // ---- seed file ----

    @Test fun `seed file holiday lines parse`() {
        val s = SeedFile.parse("holiday 03-14   # pi\nholiday 3-14\nholiday 02-30\nholiday\n")
        assertEquals(setOf(MonthDay.of(3, 14)), s.holidays)
        assertEquals(3, s.errors.size)
    }
}
