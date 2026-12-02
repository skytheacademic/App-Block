package com.appblock.engine

import java.io.File
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The read-only config dump. Every config in here is a made-up fixture, not a statement of what any
 * phone holds — the point of the snapshot is that the phone's rules are read, never assumed.
 */
class ConfigSnapshotTest {

    private val build = ConfigSnapshot.Build(versionName = "9.9.9", versionCode = 999L, rulesVersion = 6)

    /** A drifted fixture: a hand-added evening window on Reels, a picked app, a non-default exception window. */
    private fun fixture(order: List<Target>? = null): DurableSettings {
        val base = DurableSettings.from(DefaultRules.rules, disabled = DefaultRules.seededOff)
        val reels = base.targets.getValue(Target.INSTAGRAM_REELS_EXPLORE).copy(
            schedule = Schedule(DayOfWeek.entries.associateWith { listOf(TimeWindow(18 * 60, 20 * 60)) }),
        )
        val picked = Target.forPackage("com.example.picked")
        val all = base.targets + (Target.INSTAGRAM_REELS_EXPLORE to reels) +
            (picked to TargetSettings(enabled = true, weekdayMinutes = 5, weekendMinutes = 7, exceptionMaxMinutes = 9))
        val keys = order ?: all.keys.toList()
        val targets = LinkedHashMap<Target, TargetSettings>().apply { keys.forEach { put(it, all.getValue(it)) } }
        return DurableSettings(version = 5, targets = targets, exceptionWindowMinutes = 45)
    }

    private fun render(s: DurableSettings?, domains: List<String> = listOf("zeta.example", "alpha.example")) =
        ConfigSnapshot.render(build, s, domains)

    @Test fun `first line is the marker and the last line is the blob`() {
        val lines = render(fixture()).trimEnd().lines()
        assertEquals(ConfigSnapshot.MARKER, lines.first())
        assertTrue(lines.last().startsWith(ConfigSnapshot.BLOB_PREFIX))
    }

    @Test fun `output does not depend on map order or domain order`() {
        val a = fixture()
        val b = fixture(order = a.targets.keys.reversed())
        assertEquals(
            render(a, listOf("zeta.example", "alpha.example")).substringBefore(ConfigSnapshot.BLOB_PREFIX),
            render(b, listOf("alpha.example", "zeta.example")).substringBefore(ConfigSnapshot.BLOB_PREFIX),
        )
        // Same object twice: byte-identical, blob included.
        assertEquals(render(a), render(a))
    }

    @Test fun `targets are sorted by key, days run Monday to Sunday, domains sorted`() {
        val text = render(fixture())
        val keys = text.lines().filter { it.startsWith("target ") && " enabled=" in it }.map { it.split(' ')[1] }
        assertEquals(keys.sorted(), keys)
        val days = text.lines().filter { it.startsWith("target ig_app allowed ") }.map { it.split(' ')[3] }
        assertEquals(listOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"), days)
        val domains = text.lines().filter { it.startsWith("domain ") }
        assertEquals(listOf("domain alpha.example", "domain zeta.example"), domains)
    }

    @Test fun `renders hours, caps, mode and the exception window`() {
        val text = render(fixture())
        assertTrue("target ig_reels_explore allowed MON 18:00-20:00" in text)
        assertTrue("target ig_app allowed MON 00:00-06:00,11:00-24:00" in text)
        assertTrue("target ig_app enabled=1 mode=schedule-only" in text)
        assertTrue("target pkg:com.example.picked caps weekday=5 weekend=7 exceptionMax=9" in text)
        assertTrue("target tiktok enabled=0 mode=daily-budget" in text)
        assertTrue("target x allowed any-time" in text)
        assertTrue("exceptionWindowMinutes=45" in text)
        assertTrue("stored.version=5" in text)
        assertTrue("build.rulesVersion=6" in text)
        // Schedule-only rows carry no cap line: their zeros are unread, printing them would mislead.
        assertFalse("target ig_app caps" in text)
    }

    @Test fun `only whitelisted lines - no usage, exception, key or unlock state`() {
        val allowed = listOf(
            "app.versionName=", "app.versionCode=", "build.rulesVersion=", "stored.version=",
            "exceptionWindowMinutes=", "targets=", "target ", "domains=", "domain ", ConfigSnapshot.BLOB_PREFIX,
        )
        val body = render(fixture()).trimEnd().lines().drop(1)
        body.forEach { line -> assertTrue("unexpected line: $line", allowed.any { line.startsWith(it) }) }
        val lower = render(fixture()).lowercase()
        listOf("usage", "seconds", "salt", "hash", "passphrase", "unlock", "cooldown", "pending", "active|")
            .forEach { assertFalse("snapshot mentions $it", it in lower) }
    }

    @Test fun `blob round-trips through decodeDurable`() {
        val s = fixture()
        val blob = render(s).trimEnd().lines().last().removePrefix(ConfigSnapshot.BLOB_PREFIX)
        assertEquals(s, EngineCodec.decodeDurable(blob))
        val parsed = ConfigSnapshot.parse(render(s))
        assertNotNull(parsed)
        assertEquals(s, parsed!!.settings)
        assertEquals(999L, parsed.versionCode)
        assertEquals(listOf("alpha.example", "zeta.example"), parsed.domains)
    }

    @Test fun `nothing stored and unreadable are told apart`() {
        assertTrue("stored.version=NONE" in ConfigSnapshot.render(build, null, emptyList()))
        assertTrue("stored.version=UNREADABLE" in ConfigSnapshot.render(build, null, emptyList(), rawUnreadable = true))
        assertNull(ConfigSnapshot.parse(ConfigSnapshot.render(build, null, emptyList()))!!.settings)
    }

    @Test fun `parse refuses text without the marker`() {
        assertNull(ConfigSnapshot.parse("hello\nblob=durable1|6|60"))
    }

    /** The leak guards key on the whole marker; if a source file held it, every guard would trip on the repo. */
    @Test fun `the full marker literal never appears in source`() {
        val src = File("src/main/java/com/appblock/engine/ConfigSnapshot.kt")
        if (!src.exists()) return // run from another working directory; the CI scan covers it anyway
        assertFalse(ConfigSnapshot.MARKER.substringBefore(" v1") in src.readText())
    }
}
