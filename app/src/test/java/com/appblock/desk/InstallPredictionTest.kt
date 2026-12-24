package com.appblock.desk

import com.appblock.engine.ConfigSnapshot
import com.appblock.engine.DurableSettings
import com.appblock.engine.Schedule
import com.appblock.engine.SeedFile
import com.appblock.engine.Target
import com.appblock.engine.TargetSettings
import com.appblock.engine.TimeWindow
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The install prediction, over made-up **phone-shaped** fixtures — configs that have drifted from the
 * source defaults the way an on-device edit does. None of these is a claim about what a phone holds.
 */
class InstallPredictionTest {

    private val seed = InstallPrediction.releaseSeed()
    /** As a version-7 build saw it, for the scenarios that predate holiday mode. */
    private val v7seed = seed.copy(version = 7)
    private val picked = Target.forPackage("com.example.picked")

    /** A v5-era config that drifted: an 18:00–20:00 Reels window, a picked app, a 45-minute exception window. */
    private fun driftedV5(version: Int = 5): DurableSettings {
        // No holiday rules: no stored config older than v8 has any.
        val v5 = seed.targets.filterKeys { it != Target.SECURE_FOLDER }.mapValues { it.value.copy(holiday = null) }
        val reels = v5.getValue(Target.INSTAGRAM_REELS_EXPLORE).copy(
            schedule = Schedule(DayOfWeek.entries.associateWith { listOf(TimeWindow(18 * 60, 20 * 60)) }),
        )
        val targets = LinkedHashMap(v5).apply {
            put(Target.INSTAGRAM_REELS_EXPLORE, reels)
            put(picked, TargetSettings(enabled = true, weekdayMinutes = 5, weekendMinutes = 5, exceptionMaxMinutes = 10))
        }
        return DurableSettings(version = version, targets = targets, exceptionWindowMinutes = 45)
    }

    private fun snapshot(s: DurableSettings?, domains: List<String> = emptyList()) =
        ConfigSnapshot.render(ConfigSnapshot.Build("0.14.0", 29L, 5), s, domains)

    @Test fun `phone-shaped v5 config through the 5 to 7 migration (additive v6, patch v7) - only the Secure Folder row is added`() {
        val r = InstallPrediction.predict(snapshot(driftedV5()), v7seed, "0.15.0", 30L)
        assertEquals(r.report, 1, r.changes)
        assertEquals(0, r.loosenings)
        assertTrue(r.report, "path: PATCH v5->v7" in r.report)
        assertTrue(r.report, "[TIGHTEN] Secure Folder (secure_folder): row added" in r.report)
        assertTrue(r.report, "+ allowed MON 00:00-06:00,16:00-24:00" in r.report)
        assertTrue(r.report.startsWith("source 0.15.0 (30)"))
        // The drifted rows are untouched, so nothing about them is reported.
        assertFalse(r.report, "ig_reels_explore" in r.report)
        assertFalse(r.report, "picked" in r.report)
        assertFalse(r.report, "exception window" in r.report)
        assertTrue(r.verdict.startsWith("TIGHTEN ONLY"))
    }

    @Test fun `same stored version as the build - no change`() {
        val r = InstallPrediction.predict(snapshot(driftedV5(version = DurableSettings.RULES_VERSION)), seed, "0.15.0", 30L)
        assertEquals(0, r.changes)
        assertEquals("NO CHANGE", r.verdict)
        assertTrue(r.identical)
        assertTrue(r.report, "rules.identical=yes" in r.report)
        assertTrue(r.report, "seed.mayAdd=0" in r.report)
    }

    @Test fun `an additive migration that adds a row is never identical`() {
        val r = InstallPrediction.predict(snapshot(driftedV5()), seed, "0.15.0", 30L)
        assertFalse(r.identical)
        assertTrue(r.report, "rules.identical=no" in r.report)
    }

    @Test fun `unreadable stored rules are never identical`() {
        val text = ConfigSnapshot.render(ConfigSnapshot.Build("0.14.0", 29L), null, emptyList(), rawUnreadable = true)
        val r = InstallPrediction.predict(text, seed)
        assertFalse(r.identical)
        assertTrue(r.report, "rules.identical=no" in r.report)
    }

    @Test fun `same version but seed file additions pending - not a no-change`() {
        val seedFile = SeedFile.parse("site new.example" + "\n")
        val r = InstallPrediction.predict(snapshot(driftedV5(version = DurableSettings.RULES_VERSION)), seed, "0.15.0", 30L, seedFile)
        assertTrue(r.identical)
        assertEquals(1, r.seedMayAdd)
        assertTrue(r.report, "seed.mayAdd=1" in r.report)
    }

    @Test fun `a full re-seed is reported with every loosening, before and after`() {
        // v3 → v7 crosses non-additive versions: the built-ins come back as source defaults.
        val r = InstallPrediction.predict(snapshot(driftedV5(version = 3)), v7seed, "0.15.0", 30L)
        assertTrue(r.report, "FULL RE-SEED v3->v7" in r.report)
        assertTrue(r.report, "[LOOSEN] Reels + Explore (ig_reels_explore): allowed hours widened" in r.report)
        assertTrue(r.report, "- allowed MON 18:00-20:00" in r.report)
        assertTrue(r.report, "+ allowed any-time" in r.report)
        assertTrue(r.report, "[LOOSEN] exception window 45 -> 60 min" in r.report)
        assertFalse("picked apps carry across a re-seed", "picked" in r.report)
        assertTrue(r.verdict.startsWith("LOOSENS"))
    }

    @Test fun `unreadable stored rules are reported as replaced by the seed`() {
        val text = ConfigSnapshot.render(ConfigSnapshot.Build("0.14.0", 29L), null, emptyList(), rawUnreadable = true)
        assertTrue(InstallPrediction.predict(text, seed).verdict.startsWith("REPLACED BY SEED"))
    }

    @Test fun `a downgrade is called out`() {
        val r = InstallPrediction.predict(snapshot(driftedV5()), seed, "0.1.0", 2L)
        assertTrue(r.report, "downgrade" in r.report)
    }

    @Test fun `seed file entries not on the phone are listed as possible additions`() {
        val seedFile = SeedFile.parse("site new.example\nsite old.example\n")
        val r = InstallPrediction.predict(snapshot(driftedV5(), listOf("old.example")), seed, "0.15.0", 30L, seedFile)
        assertTrue(r.report, "may add 0 app(s), 1 site(s)" in r.report)
    }

    @Test fun `7 to 8 reports holiday changes only, as loosenings`() {
        // A picked app with a short window, so "any time on holidays" shows as a change.
        val evenings = Schedule(DayOfWeek.entries.associateWith { listOf(TimeWindow(19 * 60, 21 * 60)) })
        val phone = driftedV5(version = 7).let { d ->
            d.copy(targets = d.targets + (picked to d.targets.getValue(picked).copy(schedule = evenings)))
        }
        val r = InstallPrediction.predict(snapshot(phone), seed, "0.16.0", 32L)
        assertTrue(r.report, "path: PATCH v7->v8" in r.report)
        assertTrue(r.report, "[LOOSEN] X (x): holiday cap a normal day -> 60 min" in r.report)
        assertTrue(r.report, "- holiday none" in r.report)
        assertTrue(r.report, "+ holiday minutes=60 hours=any-time" in r.report)
        // The picked app gains "any time, its own 5-minute cap"; its normal-day rules don't move.
        assertTrue(r.report, "+ holiday minutes=5 hours=any-time" in r.report)
        assertFalse(r.report, "caps weekday" in r.report)
        assertFalse(r.report, "exception window" in r.report)
        assertTrue(r.verdict.startsWith("LOOSENS"))
    }

    @Test fun `text without the marker is not checked`() {
        assertEquals("NOT CHECKED", InstallPrediction.predict("garbage", seed).verdict)
    }

    @Test fun `phone as read 2026-12-04 - v7 swaps Instagram hours and drops Survival Manual, nothing else`() {
        val v6 = driftedV5(version = 6).let { d ->
            val ig = d.targets.getValue(Target.INSTAGRAM_APP).copy(
                schedule = Schedule(DayOfWeek.entries.associateWith { day ->
                    val reopen = if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) 13 else 11
                    listOf(TimeWindow(0, 6 * 60), TimeWindow(reopen * 60, TimeWindow.DAY_MINUTES))
                }),
            )
            d.copy(
                targets = LinkedHashMap(d.targets).apply {
                    put(Target.INSTAGRAM_APP, ig)
                    put(Target.SECURE_FOLDER, seed.targets.getValue(Target.SECURE_FOLDER).copy(holiday = null))
                    put(DurableSettings.SURVIVAL_MANUAL, TargetSettings(true, 0, 0, 0))
                },
            )
        }
        val r = InstallPrediction.predict(snapshot(v6), v7seed, "0.15.1", 31L)
        assertTrue(r.report, "path: PATCH v6->v7" in r.report)
        assertTrue(r.report, "ig_app" in r.report)
        assertTrue(r.report, "survivalmanual" in r.report)
        assertFalse(r.report, "ig_reels_explore" in r.report)
        assertFalse(r.report, "secure_folder" in r.report)
        assertFalse(r.report, "exception window" in r.report)
        assertTrue(r.loosenings >= 1)
        assertTrue(r.verdict.startsWith("LOOSENS"))
    }
}
