package com.appblock.engine

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The allow/block decision for the target on screen. Pure function of the rule, today's usage, and any
 * active exception — no Android, no side effects → fully unit-testable (Phase 2a).
 */
object PolicyEngine {

    /** The holiday rule in force on [logicalDay], or null when this is an ordinary day for the target. */
    fun holidayOn(holiday: HolidayRule?, logicalDay: LocalDate, calendar: HolidayCalendar): HolidayRule? =
        holiday?.takeIf { calendar.isHoliday(logicalDay) }

    /**
     * Whether the target's weekly schedule permits access at [now] (true if it has none). The
     * time-of-day gate that composes with the budget: a target is open only if this is true *and* it's
     * under its cap. Kept separate so the coordinator can apply it for both the live decision and the
     * UI snapshot without duplicating the window math.
     */
    fun scheduleAllows(schedule: Schedule?, now: LocalDateTime): Boolean =
        schedule == null || schedule.allows(now)

    /**
     * The same, holidays included: on one, the holiday hours replace the weekly schedule.
     * [logicalDay] is what decides that — the coordinator passes its corroborated day, the same one
     * the caps use.
     */
    fun scheduleAllows(
        schedule: Schedule?,
        holiday: HolidayRule?,
        now: LocalDateTime,
        calendar: HolidayCalendar,
        logicalDay: LocalDate = DayBoundary.logicalDay(now),
    ): Boolean {
        val onHoliday = holidayOn(holiday, logicalDay, calendar) ?: return scheduleAllows(schedule, now)
        val minuteOfDay = now.hour * 60 + now.minute
        return onHoliday.hours?.any { it.contains(minuteOfDay) } ?: true
    }

    /**
     * The first moment after [now] at which the hours open, or null if none within a week — only
     * meaningful while they are shut (see [Schedule.nextOpening]).
     */
    fun nextOpening(
        schedule: Schedule?,
        holiday: HolidayRule?,
        now: LocalDateTime,
        calendar: HolidayCalendar,
    ): LocalDateTime? {
        if (holiday == null) return schedule?.nextOpening(now)
        // Access can only turn on at a window start, at midnight, or at the 4am roll where the
        // holiday rule takes over or hands back.
        val starts = buildSet {
            add(0)
            add(DayBoundary.DEFAULT_RESET_HOUR * 60)
            holiday.hours?.forEach { add(it.startMinuteOfDay) }
            schedule?.allowedByDay?.values?.forEach { day -> day.forEach { add(it.startMinuteOfDay) } }
        }.sorted()
        val midnight = now.toLocalDate().atStartOfDay()
        return (0L..8L).asSequence()
            .flatMap { d -> starts.asSequence().map { midnight.plusDays(d).plusMinutes(it.toLong()) } }
            .firstOrNull { it > now && scheduleAllows(schedule, holiday, it, calendar) }
    }

    /** Today's cap before any exception: the holiday's on a holiday, else weekday/weekend. */
    fun normalCapMinutes(
        mode: RuleMode.DailyBudget,
        holiday: HolidayRule?,
        logicalDay: LocalDate,
        calendar: HolidayCalendar,
    ): Int = holidayOn(holiday, logicalDay, calendar)?.minutes
        ?: mode.normalMinutes(DayBoundary.dayType(logicalDay))

    /**
     * The per-app ceiling for today. A holiday cap set above the exception ceiling is the ceiling for
     * that day — otherwise the ceiling would silently clip the holiday allowance.
     */
    fun ceilingMinutes(
        mode: RuleMode.DailyBudget,
        holiday: HolidayRule?,
        logicalDay: LocalDate,
        calendar: HolidayCalendar,
    ): Int = maxOf(mode.exceptionMaxMinutes, holidayOn(holiday, logicalDay, calendar)?.minutes ?: 0)

    /** Normal cap + exception extra, never above the per-app ceiling. */
    fun effectiveCapMinutes(mode: RuleMode.DailyBudget, dayType: DayType, activeExtraMinutes: Int): Int {
        val normal = mode.normalMinutes(dayType)
        return (normal + activeExtraMinutes.coerceAtLeast(0)).coerceAtMost(mode.exceptionMaxMinutes)
    }

    /** The same, holidays included. */
    fun effectiveCapMinutes(
        mode: RuleMode.DailyBudget,
        holiday: HolidayRule?,
        logicalDay: LocalDate,
        calendar: HolidayCalendar,
        activeExtraMinutes: Int,
    ): Int {
        val onHoliday = holidayOn(holiday, logicalDay, calendar)
            ?: return effectiveCapMinutes(mode, DayBoundary.dayType(logicalDay), activeExtraMinutes)
        return (onHoliday.minutes + activeExtraMinutes.coerceAtLeast(0))
            .coerceAtMost(ceilingMinutes(mode, holiday, logicalDay, calendar))
    }

    fun decide(
        rule: Rule,
        usage: BudgetUsage?,
        exception: ExceptionState,
        logicalDay: LocalDate,
        calendar: HolidayCalendar = HolidayCalendar(),
    ): Access =
        when (val mode = rule.mode) {
            is RuleMode.HardBlock -> Access.BLOCK
            // Its only gate is the schedule, which every caller applies before reaching here
            // (see BudgetCoordinator.decideCurrent / snapshot). Inside the allowed hours it is
            // unrestricted, so there is nothing left for this function to decide.
            is RuleMode.ScheduleOnly -> Access.ALLOW
            is RuleMode.DailyBudget -> {
                val extra = ExceptionManager.activeExtraMinutes(exception, rule.target)
                val capSeconds = effectiveCapMinutes(mode, rule.holiday, logicalDay, calendar, extra) * 60L
                val used = UsageTracker.secondsUsedOn(usage, logicalDay)
                if (used >= capSeconds) Access.BLOCK else Access.ALLOW
            }
        }
}
