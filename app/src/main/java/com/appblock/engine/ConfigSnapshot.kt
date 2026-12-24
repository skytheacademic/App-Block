package com.appblock.engine

import java.time.DayOfWeek

/**
 * A read-only, stable text rendering of the durable config, for the desk tooling that reads the
 * phone's rules over adb (`tools/phone-config/snapshot.sh`) instead of assuming them from source.
 *
 * **Why it exists.** The rules on the phone are edited on-device and drift from [DefaultRules]; an
 * agent once quoted the phone's hours from source and was wrong. The owner's rule (2026-12-01) is that
 * the phone's settings are never assumed — they are read. This is what gets read.
 *
 * **What is in it:** the build's versionName / versionCode and [DurableSettings.RULES_VERSION], the
 * stored settings' own version, every target (switch, mode, caps, each day's allowed windows), the
 * exception window, the website blocklist (sorted), and a last line carrying
 * [EngineCodec.encodeDurable] so the desk can decode exactly what is stored.
 *
 * **What is not, on purpose:** usage counters and history, exception state, the key hash / passphrase,
 * unlock-window and cooldown state, and anything else that is live or a secret. A snapshot is a
 * statement of the rules, not of the day.
 *
 * **Output stays off GitHub.** It carries the private blocklist (CONSTRAINTS §2) and the owner's real
 * hours, and this repo is public. Its first line is the marker the leak guards scan for
 * (`.githooks/`, CI, the Claude hook). The marker is assembled from parts here so the full literal
 * never appears in source — otherwise every guard would trip on this file.
 *
 * Deterministic: targets sorted by key, days Monday → Sunday, windows by start, domains sorted. Two
 * snapshots of the same config are byte-identical, so a plain `diff` of two readings is the drift.
 */
object ConfigSnapshot {

    /** The first line of every snapshot. Built from parts so this file never contains it whole. */
    val MARKER: String = "APPBLOCK-PHONE-" + "CONFIG-SNAPSHOT" + " v1"

    /** Prefix of the final line; everything after it is the [EngineCodec.encodeDurable] blob. */
    const val BLOB_PREFIX: String = "blob="

    /** Build facts the engine can't read for itself (they live in BuildConfig). */
    data class Build(val versionName: String, val versionCode: Long, val rulesVersion: Int = DurableSettings.RULES_VERSION)

    /**
     * Render [settings] — the **stored** config, exactly as decoded, not migrated — plus [domains].
     *
     * [settings] null means nothing decodable is stored: [rawUnreadable] says whether a blob exists
     * that would not decode (then the next launch quarantines it and enforces the seed) or none was
     * ever written (first launch not yet run).
     */
    fun render(
        build: Build,
        settings: DurableSettings?,
        domains: Collection<String>,
        rawUnreadable: Boolean = false,
    ): String = buildString {
        appendLine(MARKER)
        appendLine("app.versionName=${build.versionName}")
        appendLine("app.versionCode=${build.versionCode}")
        appendLine("build.rulesVersion=${build.rulesVersion}")
        if (settings == null) {
            appendLine("stored.version=" + if (rawUnreadable) "UNREADABLE" else "NONE")
        } else {
            appendLine("stored.version=${settings.version}")
            appendLine("exceptionWindowMinutes=${settings.exceptionWindowMinutes}")
            val targets = settings.targets.entries.sortedBy { it.key.key }
            appendLine("targets=${targets.size}")
            for ((target, s) in targets) appendTarget(target, s)
        }
        val sorted = domains.toSortedSet().toList()
        appendLine("domains=${sorted.size}")
        sorted.forEach { appendLine("domain $it") }
        append(BLOB_PREFIX)
        appendLine(settings?.let { EngineCodec.encodeDurable(it) } ?: "")
    }

    private fun StringBuilder.appendTarget(target: Target, s: TargetSettings) {
        val k = target.key
        appendLine("target $k enabled=${if (s.enabled) 1 else 0} mode=${mode(s)}")
        if (!s.scheduleOnly) {
            appendLine("target $k caps weekday=${s.weekdayMinutes} weekend=${s.weekendMinutes} exceptionMax=${s.exceptionMaxMinutes}")
        }
        scheduleLines(s.schedule).forEach { appendLine("target $k $it") }
        s.holiday?.let { appendLine("target $k ${holidayLine(s)}") }
    }

    /** `holiday minutes=60 hours=any-time` (no minutes for schedule-only), or `holiday none`. */
    fun holidayLine(s: TargetSettings): String {
        val rule = s.holiday ?: return "holiday none"
        val minutes = if (s.scheduleOnly) "" else "minutes=${rule.minutes} "
        val hours = rule.hours?.let { windows ->
            if (windows.isEmpty()) {
                "closed"
            } else {
                windows.sortedBy { it.startMinuteOfDay }
                    .joinToString(",") { "${clock(it.startMinuteOfDay)}-${clock(it.endMinuteOfDay)}" }
            }
        } ?: "any-time"
        return "holiday ${minutes}hours=$hours"
    }

    private fun mode(s: TargetSettings): String = if (s.scheduleOnly) "schedule-only" else "daily-budget"

    /**
     * One line per day (`allowed MON 00:00-06:00,11:00-24:00`), or a single `allowed any-time` for no
     * schedule. A day with no windows prints `closed` — blocked all day, which is how [Schedule]
     * reads a missing or empty day.
     */
    fun scheduleLines(schedule: Schedule?): List<String> {
        if (schedule == null) return listOf("allowed any-time")
        return DayOfWeek.entries.map { day ->
            val windows = schedule.allowedByDay[day].orEmpty().sortedBy { it.startMinuteOfDay }
            "allowed ${day.name.take(3)} " +
                if (windows.isEmpty()) "closed" else windows.joinToString(",") { "${clock(it.startMinuteOfDay)}-${clock(it.endMinuteOfDay)}" }
        }
    }

    /** `HH:MM`, with 1440 printed as 24:00 (the end of a window running to midnight). */
    fun clock(minuteOfDay: Int): String =
        String.format(java.util.Locale.ROOT, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)

    // ---- reading one back (desk side) ----

    /** The parts of a snapshot the desk needs to predict an install. */
    data class Parsed(
        val versionName: String?,
        val versionCode: Long?,
        val settings: DurableSettings?,
        val domains: List<String>,
    )

    /**
     * Parse a snapshot's text. Null if it does not start with [MARKER] — not a snapshot. [Parsed.settings]
     * is null when the blob line is empty or will not decode.
     */
    fun parse(text: String): Parsed? {
        val lines = text.replace("\r", "").lines()
        if (lines.firstOrNull() != MARKER) return null
        fun value(key: String) = lines.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
        return Parsed(
            versionName = value("app.versionName"),
            versionCode = value("app.versionCode")?.toLongOrNull(),
            settings = lines.lastOrNull { it.startsWith(BLOB_PREFIX) }?.removePrefix(BLOB_PREFIX)
                ?.let { EngineCodec.decodeDurable(it) },
            domains = lines.filter { it.startsWith("domain ") }.map { it.removePrefix("domain ") },
        )
    }
}
