package com.appblock.engine

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.MonthDay

/**
 * What a target does on a built-in holiday **instead of** its weekday/weekend rule. A target with no
 * holiday rule (null on the [Rule]) treats a holiday as an ordinary day.
 */
data class HolidayRule(
    /** The day's cap. Unused (0) for a schedule-only target. */
    val minutes: Int,
    /** Allowed windows on the holiday: null = any time, empty = closed all day. */
    val hours: List<TimeWindow>? = null,
)

/**
 * Which logical days are holidays (owner's list, 2026-12-24). The dates are **built into the app**, so
 * changing them takes the laptop — the phone cannot declare a holiday.
 *
 * Floating dates are computed, so there is no yearly rebuild. [personal] carries private dates (a
 * birthday) from the gitignored seed file ([SeedFile]): this repo is public.
 *
 * A holiday is a **logical** day ([DayBoundary]): it starts at 04:00 and ends at 04:00, for caps and
 * hours alike.
 */
data class HolidayCalendar(val personal: Set<MonthDay> = emptySet()) {

    fun isHoliday(day: LocalDate): Boolean {
        val date = MonthDay.from(day)
        return date in FIXED || date in personal || isFloating(day)
    }

    private fun isFloating(day: LocalDate): Boolean {
        val weekday = day.dayOfWeek
        val date = day.dayOfMonth
        return when (day.month) {
            // Memorial Day: the last Monday of May.
            Month.MAY -> weekday == DayOfWeek.MONDAY && date >= 25
            // Labor Day: the first Monday of September.
            Month.SEPTEMBER -> weekday == DayOfWeek.MONDAY && date <= 7
            // Thanksgiving (4th Thursday) and the Friday after it.
            Month.NOVEMBER ->
                (weekday == DayOfWeek.THURSDAY && date in 22..28) ||
                    (weekday == DayOfWeek.FRIDAY && date in 23..29)
            else -> false
        }
    }

    private companion object {
        val FIXED: Set<MonthDay> = setOf(
            MonthDay.of(Month.JANUARY, 1),
            MonthDay.of(Month.JULY, 4),
            MonthDay.of(Month.DECEMBER, 24),
            MonthDay.of(Month.DECEMBER, 25),
            MonthDay.of(Month.DECEMBER, 31),
        )
    }
}
