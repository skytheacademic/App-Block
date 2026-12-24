package com.appblock.desk

import com.appblock.engine.ChangeDirection
import com.appblock.engine.ConfigSnapshot
import com.appblock.engine.DefaultRules
import com.appblock.engine.DurableChangeGate
import com.appblock.engine.DurableSettings
import com.appblock.engine.SeedFile
import com.appblock.engine.Target
import com.appblock.engine.TargetSettings

/**
 * Desk-only: what installing the current source as a **release** build (package `com.appblock`) would
 * do to the rules a phone snapshot says are stored. Lives in test sources so none of it ships.
 *
 * It replays exactly what the app does on its first launch after the update
 * (`data/PrefsRuleStore.load`):
 *  - same stored version as the build → nothing changes;
 *  - different → [DurableSettings.migrate] (additive or a full re-seed);
 *  - stored blob unreadable → quarantined and replaced by the seed (reported as a full replacement);
 * then runs [DurableChangeGate.changes] over before → after and prints every change, with its direction.
 *
 * Not modelled, and said so in the report: seed-file (`seed.txt`) apps and sites. The app adds each one
 * once per install and never re-adds; the snapshot doesn't record which were already applied, so the
 * report lists those not present on the phone as "may be added" — tightenings either way.
 */
object InstallPrediction {

    /** What the release build seeds from — mirrors `ActiveRules.seed` for a non-FAST_CAPS build. */
    fun releaseSeed(): DurableSettings = DurableSettings.from(DefaultRules.rules, disabled = DefaultRules.seededOff)

    /**
     * [after] is what the phone should store once the updated app has loaded its rules; null if unknown.
     * [identical]: the stored rules were readable and every target row and the exception window come out
     * exactly as they went in (only the stored version number may change). [seedMayAdd]: seed.txt apps +
     * sites not on the phone, which a release install may add. The install hook treats an install as
     * "no change" only when identical is true AND seedMayAdd is 0 - a positive result, never inferred.
     */
    data class Result(
        val report: String,
        val changes: Int,
        val loosenings: Int,
        val verdict: String,
        val after: DurableSettings? = null,
        val identical: Boolean = false,
        val seedMayAdd: Int = 0,
    )

    fun predict(
        snapshotText: String,
        seed: DurableSettings = releaseSeed(),
        sourceVersionName: String = "?",
        sourceVersionCode: Long? = null,
        seedFile: SeedFile.Seed = SeedFile.Seed.EMPTY,
    ): Result {
        val snap = ConfigSnapshot.parse(snapshotText)
            ?: return Result("not a phone config snapshot (marker missing)\nverdict=NOT CHECKED", 0, 0, "NOT CHECKED")
        val out = StringBuilder()
        out.appendLine(
            "source ${sourceVersionName} (${sourceVersionCode ?: "?"}), RULES_VERSION ${seed.version}  vs  " +
                "phone ${snap.versionName ?: "?"} (${snap.versionCode ?: "?"})",
        )
        if (sourceVersionCode != null && snap.versionCode != null && sourceVersionCode < snap.versionCode) {
            out.appendLine("NOTE: versionCode ${sourceVersionCode} < phone's ${snap.versionCode}: a release install is a downgrade and adb will refuse it")
        }

        val before = snap.settings
        val after: DurableSettings
        if (before == null) {
            out.appendLine("phone: stored rules unreadable or absent → the app enforces the build seed on next launch")
            after = seed
        } else if (before.version == seed.version) {
            out.appendLine("path: none (stored v${before.version} = build v${seed.version}; stored rows kept as they are)")
            after = before
        } else {
            val steps = (before.version + 1)..seed.version
            val additive = before.version < seed.version &&
                steps.all { it in DurableSettings.ADDITIVE_VERSIONS || it in DurableSettings.PATCHES }
            val patches = steps.filter { it in DurableSettings.PATCHES }
            out.appendLine(
                "path: " + if (additive && patches.isEmpty()) {
                    "ADDITIVE v${before.version}→v${seed.version} (stored rows kept, missing built-ins appended)"
                } else if (additive) {
                    "PATCH v${before.version}→v${seed.version} (stored rows kept except those patched by " +
                        patches.joinToString(",") { "v$it" } + "; missing built-ins appended)"
                } else {
                    "FULL RE-SEED v${before.version}→v${seed.version} (built-ins replaced by source defaults)"
                },
            )
            after = DurableSettings.migrate(before, seed)
        }

        val changes = if (before == null) emptyList() else DurableChangeGate.changes(before, after)
        val loosen = changes.count { it.direction == ChangeDirection.LOOSEN }
        val tighten = changes.count { it.direction == ChangeDirection.TIGHTEN }
        out.appendLine("changes: ${changes.size} (loosen $loosen, tighten $tighten)")
        for (target in changes.mapNotNull { it.target }.distinct().sortedBy { it.key }) {
            changes.filter { it.target == target }.forEach { c ->
                val what = if (c.detail == "added to the blocked list") "row added (${c.detail})" else c.detail
                out.appendLine("  [${c.direction}] ${label(target)}: $what")
            }
            appendBeforeAfter(out, before?.targets?.get(target), after.targets[target])
        }
        changes.filter { it.target == null }.forEach { out.appendLine("  [${it.direction}] ${it.detail}") }

        // Neutral-only differences the gate does not list (e.g. a disabled row added/removed).
        if (before != null) {
            val silent = (before.targets.keys + after.targets.keys)
                .filter { t -> before.targets[t] != after.targets[t] && changes.none { it.target == t } }
            silent.sortedBy { it.key }.forEach { t ->
                out.appendLine("  [NEUTRAL] ${label(t)}: row ${if (t in after.targets) "added (off)" else "removed (was off)"}")
            }
        }

        val maybeApps = seedFile.apps.keys.filter { it !in after.targets }
        val maybeSites = seedFile.sites.filter { it !in snap.domains }
        if (maybeApps.isNotEmpty() || maybeSites.isNotEmpty()) {
            out.appendLine("seed.txt (release builds only; added once per install, never re-added): may add ${maybeApps.size} app(s), ${maybeSites.size} site(s) — tightenings")
        }

        val identical = before != null && before.targets == after.targets &&
            before.exceptionWindowMinutes == after.exceptionWindowMinutes
        val seedMayAdd = maybeApps.size + maybeSites.size
        val verdict = when {
            before == null -> "REPLACED BY SEED — owner's yes required"
            loosen > 0 -> "LOOSENS — owner's yes required"
            tighten > 0 -> "TIGHTEN ONLY — still say what changes and wait for the owner's yes"
            !identical -> "NEUTRAL ONLY — rows change without tightening or loosening; still say what and wait for the owner's yes"
            else -> "NO CHANGE"
        }
        out.appendLine("rules.identical=${if (identical) "yes" else "no"}")
        out.appendLine("seed.mayAdd=$seedMayAdd")
        out.appendLine("verdict=$verdict")
        return Result(ascii(out.toString()), changes.size, loosen, ascii(verdict), after, identical, seedMayAdd)
    }

    /** Plain ASCII: the report is printed through Gradle and a Windows console, which mangle → and —. */
    private fun ascii(s: String): String = s.replace("→", "->").replace("—", "-")

    private fun label(t: Target): String = when (t) {
        Target.SECURE_FOLDER -> "Secure Folder (secure_folder)"
        Target.INSTAGRAM_APP -> "Instagram app (ig_app)"
        Target.INSTAGRAM_REELS_EXPLORE -> "Reels + Explore (ig_reels_explore)"
        Target.TIKTOK -> "TikTok (tiktok)"
        Target.X -> "X (x)"
        else -> t.key
    }

    /** The target's lines before → after, only those that differ. */
    private fun appendBeforeAfter(out: StringBuilder, o: TargetSettings?, n: TargetSettings?) {
        val a = lines(o)
        val b = lines(n)
        a.filter { it !in b }.forEach { out.appendLine("      - $it") }
        b.filter { it !in a }.forEach { out.appendLine("      + $it") }
    }

    private fun lines(s: TargetSettings?): List<String> {
        if (s == null) return emptyList()
        val head = "enabled=${if (s.enabled) 1 else 0} mode=${if (s.scheduleOnly) "schedule-only" else "daily-budget"}"
        val caps = if (s.scheduleOnly) emptyList() else listOf("caps weekday=${s.weekdayMinutes} weekend=${s.weekendMinutes} exceptionMax=${s.exceptionMaxMinutes}")
        return listOf(head) + caps + ConfigSnapshot.scheduleLines(s.schedule) + ConfigSnapshot.holidayLine(s)
    }
}
