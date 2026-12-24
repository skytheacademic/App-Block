import java.io.FileInputStream
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing: keystore + credentials live OUTSIDE git (*.jks and keystore.properties are
// gitignored). There is deliberately **no second copy** — a synced backup was the finding that
// closed A-1, because the same signature installs as an *update* and inherits the accessibility
// grant, which makes the key a bypass tool rather than just a build input.
// On a machine without the file — fresh clone — release still builds, just unsigned, so nothing
// else breaks. It simply can't update an installed App-Block in place.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}

// The private seed (engine/SeedFile.kt): blocked sites + extra apps a fresh install comes up with.
// Gitignored like the keystore — CONSTRAINTS §2 keeps the blocklist out of this public repo — and
// absent on CI and every fresh clone, where it reads as empty and the build is exactly as before.
// Compiled into the APK and never read on the phone from anywhere writable: that is the line between
// this and the runtime import ConfigExport refuses. Release builds only (see `release` below).
val seedText: String = rootProject.file("seed.txt").let { if (it.exists()) it.readText() else "" }

/** [s] as a Java string literal, for buildConfigField. */
fun javaString(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n") + "\""

android {
    namespace = "com.appblock"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.appblock"
        minSdk = 26
        // Bumped to 36 ahead of One UI 9 / Android 17 reaching the S25 FE (stable 2026-07-22, this
        // phone in beta). The point isn't compatibility — targetSdk 35 runs fine on a newer OS — it's
        // having a freshly verified build in hand *before* the update lands, rather than debugging a
        // toolchain on a phone whose blocker has already stopped working.
        //
        // Every expensive Android 16 migration item was checked and none applies: edge-to-edge is
        // already handled (safeDrawingPadding), there are no onBackPressed overrides so the
        // predictive-back default costs nothing, no foreground services, and no runtime
        // registerReceiver calls.
        targetSdk = 36
        // 30 / 0.15.0: the read-only config dump (engine/ConfigSnapshot.kt). `adb shell dumpsys activity
        // service com.appblock/.service.AppBlockerAccessibilityService config` prints the stored rules so
        // the desk reads the phone instead of assuming it (owner's rule 2026-12-01). Changes no rule.
        //
        // 29 / 0.14.0: Secure Folder closing hours, additive RULES_VERSION 6.
        //
        // 28 / 0.13.0: the Reels tab is covered while the Reels + Explore pool is closed
        // (engine/ReelsTabCover.kt): a tile over the tab, taps stop there, the other tabs untouched.
        // Owner asked 2026-11-13. Not a block; the full Reels block stays behind it.
        //
        // 25 / 0.12.2: the wall goes up at once. On 0.12.1 the grid sat uncovered for seconds on arrival:
        // the content throttle dropped the event of the page settling, leaving only the 5 s tick. The
        // last event of a burst is now kept, and a page still loading is looked at every 100 ms.
        //
        // 24 / 0.12.1: the Explore wall without its countdown. The grid is covered from the first frame
        // and the search bar never is. Owner's call 2026-10-31, after seeing 0.12.0 on the phone.
        //
        // 23 / 0.12.0: the Explore wall (engine/ExploreWall.kt). With the Reels + Explore pool spent, a
        // panel covers the Explore grid and the search bar for 5 s, then only the grid until search is
        // tapped. The bottom tabs stay usable. A tightening of CONSTRAINTS §1, owner's call 2026-10-31.
        //
        // 22 / 0.11.0: a block bounces to the home screen and then shows why. The block screen still
        // covers the instant a blocked thing appears, then sends Home at once with itself still up (the
        // same as pressing Home on it, so the app never shows), and the reason and the two fact rows are
        // left on the home screen as a small card for 4 s or until tapped (engine/AutoExit.kt,
        // overlay_reason_card.xml). A blocked site is steered to the blank page first, then Home. On a
        // DeX monitor without input focus the Home is aimed at that display. Also fixes Close on a
        // blocked site, which had been going Home instead of steering the tab since 0.7.0 (the steer was
        // read after the overlay record was dropped). No phone check yet.
        //
        // 21 / 0.10.5: the wireless-debugging screen is no longer bounced (owner decision, 2026-10-30),
        // so adb can pair over Wi-Fi with no cable. Shizuku stays always-blocked.
        //
        // 20 / 0.10.4: 0.10.3 + the over-block it exposed. Instagram parks the reel player off-screen
        // (isVisibleToUser=false, bounds at x=1080) after you leave Reels; counted, it blocked the home
        // feed, and 0.10.3's hold kept that block up until Home. The pager now counts only when visible
        // (`InstagramSurface.counts`). 0.10.3 was installed on the phone, hence the bump.
        //
        // 19 / 0.10.3: the Reels block stops blinking. Measured 2026-10-11 on a diagnostic build: the
        // overlay went up and came down ~50 ms later, 18 times in 7 s, because the pruned Instagram read
        // behind it still carried `ig_app` (whole-app hours) and so re-armed the occlusion hold without
        // `ig_reels_explore`. A covered read may now add causes to the hold but never remove them
        // (`DisplayHolds.effective`'s `subsumes`); Home still releases.
        //
        // 18 / 0.10.2: desk polish, no phone check yet. The volume-panel memo (WindowKindMemo) is saved
        // and restored, so a volume press over a block right after a reboot or update no longer drops
        // the overlay (3/16 presses cold on 0.10.1). The Lock tab says when the key was made, and the
        // watchdog and change-window notifications open on Lock. The display census marks a just-plugged
        // display `settling=` and a just-unplugged one `gone=` instead of reading as a failure.
        //
        // 17 / 0.10.1: the block lands faster. Owner, 2026-10-01: a blocked app is visible before the
        // block screen. Measured with 10 adb launches of a blocked app per build: the overlay's first
        // frame at ~210 ms after launch, the app's own at ~60. Two causes, two fixes:
        // `notificationTimeout` 100 -> 0 (the framework was holding every event 100 ms), and one pass
        // per burst of window events instead of one per event (`requestPump` — ~10 inline scans per
        // launch kept the main thread too busy to draw the overlay they had just added). Result: first
        // frame 162 ms. 13-16 were experiment builds installed on the phone that afternoon (one per
        // step, plus a leading-edge throttle that measured slower and was dropped); none was released.
        //
        // 12 / 0.10.0: the seed file (`engine/SeedFile.kt`). A gitignored `seed.txt` at the repo root
        // — blocked sites and picker-style apps — compiled into release builds only, so a reinstall
        // comes up with them instead of a config rebuilt from screenshots (the 2026-08-04 request).
        // Each line applies once per install: added if absent, never re-added after a gated removal,
        // never overwriting, never removing — so installing a build that carries it only tightens.
        //
        // 11 / 0.9.1: the gesture's twin of the button list. The 0.9.0 phone session (2026-09-10)
        // verified the button guard across two restarts — no tab after either, and the button key's
        // last write after boot is ours — and the same restarts showed `accessibility_gesture_targets`
        // rewritten by the system at boot, ours again after the second. It draws nothing while the
        // button is the floating menu, but it is one Settings change from live and its Edit list is
        // the same picker, so `ShortcutTargetGuard` now sweeps it too, with its own budget. Bumped
        // because 0.9.0 was installed on the phone: two builds never answer to one versionCode.
        //
        // 10 / 0.9.0: the accessibility button that came back after a restart. 0.5.0 shut the picker
        // (the four-tap off switch behind the floating pill) and the Lock tab named the claim, with
        // one adb command to clear it. From the phone, 2026-09-08: the command works and a REBOOT
        // undoes it, the button returning as a tab on the screen edge. `accessibility_button_targets`
        // is derived, not stored-once - an enabled service that requests the accessibility button is
        // re-added every time the framework reads its accessibility config, and boot is one of those
        // reads - so no one-shot write can hold. `service/ShortcutTargetGuard` removes the entry on
        // every service connect, on every change to the setting, and on the watchdog's 15-minute pass,
        // which needs `WRITE_SECURE_SETTINGS` (adb, once). Without that grant the build behaves exactly
        // like 0.8.1 and the Lock row carries the command, so this version is worth installing either
        // way: the shortcut read it also fixes was blind to the short flattening Samsung sometimes
        // writes (`pkg/.service.Foo`), i.e. the row could have said "no shortcut" with the button on
        // screen. Written as 9 / 0.9.0 off a `main` without 0.8.1, which also claimed 9; renumbered
        // to 10 when it was rebased onto 0.8.1, so no two binaries answer to one versionCode.
        //
        // 9 / 0.8.1: the three audit findings that had been carried as "reported, not verified" since
        // 2026-08-21, taken to a verdict each. Only one was real. `DisplayOverlays.covered()` — the set
        // that `DisplayCoverage.satisfied` and the kick-to-home fallback both answer from — was a
        // *memory* of adds that had once returned true, never re-read, so a window taken down underneath
        // us (a revoked "Appear on top", a teardown we did not see) left the engine certain it was
        // blocking while the reel played. Corrected by `noteDetached`, fed by an
        // `OnAttachStateChangeListener` the service registers at inflate. Deliberately an EVENT and not
        // a re-validating check: `addView` does not attach synchronously, so `isAttachedToWindow` reads
        // false for a view added the same tick and re-validation would detach-and-re-add every pass —
        // the ~120 ms flicker of 2026-08-30, rebuilt on purpose. The other two findings are closed as
        // not-defects, with the reasoning written where it will be found: the `DurableChangeGate`
        // schedule-only gap is real but unreachable (no `setScheduleOnly` exists on `RulesDraft`) and
        // both halves now carry a tripwire, and `AddressWatch`'s per-package key costs nothing because
        // two windows of one browser cannot disagree about an id. ⚠️ Desk-verified only — 652 tests,
        // five mutations biting, nothing on hardware.
        //
        // 8 / 0.8.0: the split-screen P0 and the multi-display rewrite. `resolveForeground()` kept a
        // single `packageTarget` filled by the first match in the window loop, so exactly ONE package
        // target ever reached the engine however many budgeted apps were on screen — park TikTok in an
        // unfocused split-screen pane under Instagram and it was neither blocked nor metered. The engine
        // was never wrong; the whole loss was in the untested service adapter, whose own KDoc claimed
        // the opposite. Fixed by `AppTargets.foregroundTargets(...)`, replacing `targetsFor`, which was
        // dead code two KDocs pointed at as the mechanism. Same build carries the DeX/multi-display work:
        // detection, the settings-watch and the overlay were all single-display, so a Settings page about
        // App-Block opened on a monitor reached no rule at all. ⚠️ Eleven assumptions in that half are
        // unverified on hardware and A1 fails OPEN — `AppBlockDsp`'s `untracked=` answers it on the first
        // plug-in. Display 0 is protected by construction (key 0 is refilled from the legacy call), so
        // the phone cannot be worse than 0.7.0; that is what gate G0 exists to confirm.
        //
        // 7 / 0.7.0: the Explore press-and-hold preview. Holding a thumbnail in the Explore grid plays
        // the reel in a preview card with **no reel pager anywhere on screen**, so the pager rule never
        // fired — a live bypass, reproduced over the cap for three minutes and confirmed as one already
        // used. The new rule is the cross-window pair `context_menu` + `explore_action_bar`; a held-open
        // photo is budgeted the same, by the owner's call, because Instagram's menu is identical for the
        // two. ⚠️ This is the first build whose newest rule has never fired on hardware — one input
        // (`explore_action_bar` surviving in the grid window while the popup has focus) is unverifiable
        // from the shell. Check `igSignals=` on debugFast before trusting it.
        //
        // 6 / 0.6.0: the first build off a merged `main` (audit Batches A and B, the N-2 second channel,
        // the Instagram popup-window fix, the third cable's two P0s) — it exists because 0.5.0 was built
        // on a branch that did NOT carry the popup-window fix, and two binaries answering to "0.5.0" is
        // the exact confusion the versionCode prevents. 5 / 0.5.0: the accessibility-button picker
        // (rule 3) + repair mode; superseded before it was ever installed. 4 / 0.4.0: the N-2 second
        // channel. 3 / 0.3.0: audit Batch B. 2 / 0.2.0: Batch A. Bumped per batch so App info on the
        // phone says which build is installed; installs go in ascending order because a release build
        // can't be downgraded.
        // 32 / 0.16.0: holiday mode (RULES_VERSION 8) - built-in dates, a per-app holiday cap and
        // hours, and `holiday MM-DD` lines in the seed file for private dates.
        versionCode = 32
        versionName = "0.16.0"

        // Real caps everywhere by default; only the debugFast variant flips this on.
        buildConfigField("boolean", "FAST_CAPS", "false")
        // Empty for debug + debugFast on purpose: unit tests run the debug variant and must not change
        // with whether this laptop has a seed.txt. Only `release` carries it.
        buildConfigField("String", "SEED", "\"\"")
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // Its own applicationId, for the opposite reason to debugFast's below: not to stop this
        // build swapping itself in, but so it can get onto the phone at all. This variant is what
        // CI publishes, and CI is the only build route that doesn't need the laptop and a cable.
        // Unsuffixed it was package `com.appblock` signed with the debug key — the same package as
        // the release daily driver but a different signature, so it could neither update it
        // (INSTALL_FAILED_UPDATE_INCOMPATIBLE) nor install beside it. A green CI run produced an
        // APK that could not reach the device by any route. As com.appblock.debug it installs
        // alongside: download the artifact on the phone, install, no cable involved.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // R8 on: smaller APK, and stripped metadata makes on-device bypass tinkering harder.
            isMinifyEnabled = true
            buildConfigField("String", "SEED", javaString(seedText))
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystoreProps.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // Throwaway QA build: 1-minute caps so the block can be verified in ~90s instead of 15 min.
        // Its own applicationId so `adb install -r` can NEVER swap it in over the strict install
        // while inheriting the Accessibility/overlay grants — it installs alongside instead.
        // Non-debuggable so `run-as` can't edit its prefs either.
        create("debugFast") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".fast"
            versionNameSuffix = "-fast"
            isDebuggable = false
            buildConfigField("boolean", "FAST_CAPS", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // Robolectric: real resources + manifest in local unit tests (still JVM-only, no device).
        unitTests.isIncludeAndroidResources = true
    }
}

/**
 * Compose screen tests run in the **debug** variant only.
 *
 * `createComposeRule()` launches the bare `ComponentActivity` that `ui-test-manifest` declares, and
 * that artifact is `debugImplementation` — deliberately, since it adds an exported activity and the
 * release/`debugFast` builds are the hardened ones that go on the phone. Without this filter every
 * Compose test failed in those two variants with "Unable to resolve activity for …ComponentActivity",
 * so `./gradlew test` was red on a clean tree even though `testDebugUnitTest` was green. The engine
 * tests still run in every variant — only the screen tests are scoped.
 */
// `kotlinOptions` is deprecated in KGP 2.x; `compilerOptions` on the Kotlin extension is its
// replacement. Same value as compileOptions above — the two must agree or AGP fails the build.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    if (name != "testDebugUnitTest") {
        filter {
            excludeTestsMatching("com.appblock.*ScreenTest")
            isFailOnNoMatchingTests = false
        }
    }
}

/**
 * Desk-only: predict what installing this source (release, package com.appblock) does to the rules a
 * phone snapshot says are stored. See tools/phone-config/README.md.
 *
 *     ./gradlew :app:predictInstall -Psnapshot="<Dropbox>/phone-config/latest.txt"
 *
 * Runs `com.appblock.desk.PredictInstallRunner` inside testDebugUnitTest (the engine is pure JVM, and
 * that variant is already compiled by every `test` run), then prints the report and deletes it. The
 * report is written to the system temp dir, never into the repo: it holds the phone's real hours and
 * blocklist, and this repo is public.
 */
val predictSnapshot: String? = providers.gradleProperty("snapshot").orNull
val predictOut: File = File(
    providers.gradleProperty("predictOut").orNull
        ?: File(System.getProperty("java.io.tmpdir"), "appblock-predict-install.txt").path,
)
if (predictSnapshot != null) {
    tasks.withType<Test>().configureEach {
        if (name == "testDebugUnitTest") {
            filter { includeTestsMatching("com.appblock.desk.PredictInstallRunner") }
            systemProperty("appblock.snapshot", File(predictSnapshot).absolutePath)
            systemProperty("appblock.predictOut", predictOut.absolutePath)
            systemProperty("appblock.seedFile", rootProject.file("seed.txt").absolutePath)
            systemProperty("appblock.versionName", android.defaultConfig.versionName ?: "?")
            systemProperty("appblock.versionCode", (android.defaultConfig.versionCode ?: 0).toString())
            // Always run, never from the build cache: the snapshot file's *contents* are not an input.
            outputs.upToDateWhen { false }
            outputs.cacheIf { false }
            val stale = predictOut
            doFirst { stale.delete() }
        }
    }
}
tasks.register("predictInstall") {
    group = "verification"
    description = "Predict the rule changes installing this build makes, from -Psnapshot=<phone snapshot>."
    dependsOn("testDebugUnitTest")
    val report = predictOut
    val given = predictSnapshot
    doLast {
        if (given == null) throw GradleException("predictInstall needs -Psnapshot=<path to a phone config snapshot>")
        if (!report.exists()) throw GradleException("no prediction written (was PredictInstallRunner skipped?)")
        println(report.readText())
        report.delete()
    }
}

/**
 * Loud bootstrap for the phone-config leak hooks: a fresh clone runs no git hooks until
 * `git config core.hooksPath .githooks` is set, so every build checks it first and fails until it is.
 * (The SessionStart Claude hook .claude/hooks/bootstrap-githooks.sh sets it automatically.)
 * Skipped on CI (CI=true; the CI job runs the scanner itself) and outside a git checkout.
 */
val checkGitHooks by tasks.registering {
    group = "verification"
    description = "Fails the build unless git core.hooksPath is .githooks (phone-config leak hooks)."
    val onCi = providers.environmentVariable("CI").orNull == "true"
    val inGit = rootProject.file(".git").exists()
    val hooksPath = providers.exec {
        workingDir = rootDir
        commandLine("git", "config", "--get", "core.hooksPath")
        isIgnoreExitValue = true
    }.standardOutput.asText
    doLast {
        if (onCi || !inGit) return@doLast
        val value = runCatching { hooksPath.get().trim() }.getOrElse { "<git failed: ${it.message}>" }
        if (value != ".githooks") {
            throw GradleException(
                "\n\n*** App-Block: git hooks are OFF in this clone (core.hooksPath='$value'). ***\n" +
                    "The phone-config leak hooks (.githooks/) must run before anything is committed or pushed.\n" +
                    "Fix once per clone:   git config core.hooksPath .githooks\n",
            )
        }
    }
}
tasks.named("preBuild") { dependsOn(checkGitHooks) }

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")

    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("com.google.android.material:material:1.12.0")

    // Pure-Java QR encoder (no camera, no Google Play Services, offline) — renders the durable-change
    // "stash" QR at key setup. Trust-minimal by design.
    implementation("com.google.zxing:core:3.5.3")
    // Embedded zxing camera scanner (still offline, no Play Services): scans the stashed QR back at
    // unlock time. Typing the code stays as the fallback path.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    // Provides the ComponentActivity that createComposeRule() launches; merged into the debug
    // manifest, which is what Robolectric unit tests run against.
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    // Robolectric UI/worker tests: real Android framework on the JVM — screens and workers get
    // coverage without a device. SDK pinned in each test via @Config for JDK-17 compatibility.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.work:work-testing:2.10.1")
}
