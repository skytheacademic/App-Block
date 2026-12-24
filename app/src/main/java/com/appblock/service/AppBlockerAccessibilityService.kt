package com.appblock.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.appblock.ActiveRules
import com.appblock.BuildConfig
import com.appblock.MainActivity
import com.appblock.R
import com.appblock.data.InstalledApps
import com.appblock.data.OmniboxWitnessStore
import com.appblock.data.WindowKindStore
import com.appblock.data.PrefsEngineStore
import com.appblock.data.PrefsRuleStore
import com.appblock.data.SignalWitnessStore
import com.appblock.engine.Access
import com.appblock.engine.AddressWatch
import com.appblock.engine.AppTargets
import com.appblock.engine.SecureFolderGate
import com.appblock.engine.AutoExit
import com.appblock.engine.BlockFacts
import com.appblock.engine.BlockReason
import com.appblock.engine.BrowserPolicy
import com.appblock.engine.BrowserTargets
import com.appblock.engine.BudgetCoordinator
import com.appblock.engine.Decision
import com.appblock.engine.DisplayCensus
import com.appblock.engine.DisplayCoverage
import com.appblock.engine.DisplayHolds
import com.appblock.engine.DisplayOverlays
import com.appblock.engine.DomainMatcher
import com.appblock.engine.ConfigSnapshot
import com.appblock.engine.EngineCodec
import com.appblock.engine.ExploreWall
import com.appblock.engine.InstagramSurface
import com.appblock.engine.OverlayRepairWatch
import com.appblock.engine.ReelsTabCover
import com.appblock.engine.Rule
import com.appblock.engine.RuleSource
import com.appblock.engine.ServiceLiveness
import com.appblock.engine.SettingsWatch
import com.appblock.engine.SignalCanary
import com.appblock.engine.Target
import com.appblock.engine.WindowKindMemo
import com.appblock.security.BlocklistStore
import com.appblock.security.DurableUnlockController
import com.appblock.security.LockStore
// The shared formatters, so the block screen's clock readings and durations are rendered by the same
// rules as the Today hero and the limits table. See com.appblock.ui.Format's own doc — the fact row
// is one of the three call sites it exists for.
import com.appblock.ui.formatCoarse
import com.appblock.ui.formatHm
import com.appblock.ui.formatWindow
import com.appblock.util.overlayAppOpAllows

/**
 * The live blocker. Inputs that drive it:
 *  1. Window events (TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOWS_CHANGED) — something on screen changed.
 *  2. A window *scan* on every event and tick: a budgeted app counts as foreground if it occupies ANY
 *     visible window, not just the focused one — split-screen / Samsung App Pairs can't park TikTok
 *     in an unfocused pane for free. ⚠️ **This was only half true until 2026-08-30.** The scan did walk
 *     every window, but it kept the *first* package target it found and discarded the rest, so with two
 *     budgeted apps on screen the one underneath was neither gated nor metered. The claim above is the
 *     one this line was always making; [AppTargets.foregroundTargets] is what finally makes it hold.
 *  3. A ~5s heartbeat while a budgeted app / Instagram / a browser is on screen — so the block appears
 *     the *moment* the budget runs out (or a reel opens, or a blocked URL loads), not only on the next
 *     app switch.
 *  4. Self-defense (settings-watch, [SettingsWatch]): content + window events from system Settings are
 *     scanned for screens about App-Block itself; found one → bounce Home, unless a change window is open.
 *  5. Website blocking (CONSTRAINTS §2, [BrowserPolicy]): on an allowlisted browser (Chrome/Brave) the
 *     omnibox URL is matched against the private blocklist; any *other* browser is blocked outright.
 *
 * The decision itself is the pure engine's; this class maps it to the overlay. If the overlay can't draw
 * (permission revoked mid-session), blocking falls back to kicking the user Home every tick. A block
 * screen that did draw sends the user Home as soon as it is up and leaves the reason behind as a small
 * card on the home screen ([autoExit], [showReasonCard]).
 *
 * Still the weak tier: force-stop / uninstall defeat it — that's what the watchdog notification and the
 * optional Device Owner tier are for (see STATUS.md).
 */
class AppBlockerAccessibilityService : AccessibilityService() {

    private val windowManager by lazy {
        getSystemService(WINDOW_SERVICE) as WindowManager
    }

    private val displayManager by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }

    /**
     * One block overlay per covered display. Replaces the single `overlayView` / `overlayKey` /
     * `overlayExitBrowserPkg` triple, each of which was a service-wide singleton that becomes wrong the
     * moment two displays can be covered at once — see [DisplayOverlays] for what each one broke.
     *
     * Display 0 still draws through the service's own [windowManager] and inflates from the service
     * context, i.e. literally today's code path, on a change that ships unverified on DeX hardware.
     */
    private val overlays by lazy {
        DisplayOverlays<WindowManager, View, FactRows>(
            mayDraw = { Settings.canDrawOverlays(this) },
            defaultWindowManager = { windowManager },
            secondaryWindowManager = ::secondaryWindowManager,
            inflate = ::inflateOverlay,
            add = { wm, view -> runCatching { wm.addView(view, overlayParams()) }.isSuccess },
            remove = { wm, view -> runCatching { wm.removeView(view) } },
            bindMessage = { view, message ->
                runCatching { view.findViewById<TextView>(R.id.block_message).text = message }
            },
            bindFacts = ::writeFactRows,
        )
    }
    private lateinit var clock: AndroidEngineClock
    private lateinit var coordinator: BudgetCoordinator

    /** Latches the tamper guard the moment automatic date/time or time zone is switched off. */
    private var clockSettingsWatch: ClockSettingsWatch? = null

    /** Takes the app back out of `accessibility_button_targets` every time Android puts it back —
     *  which it does at every boot, so the floating button returns after a restart however many
     *  times it is cleared from the cable. See [ShortcutTargetGuard]. */
    private var shortcutGuard: ShortcutTargetGuard? = null
    private lateinit var ruleSource: RuleSource
    private lateinit var unlockController: DurableUnlockController
    private lateinit var blocklistStore: BlocklistStore
    private lateinit var witnessStore: SignalWitnessStore
    private lateinit var omniboxWitnessStore: OmniboxWitnessStore

    /** Briefly-cached set of targets with a live rule — see [activeTargets]. */
    private var activeTargetsCache: Set<Target>? = null
    private var activeTargetsAtMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var ticking = false
    private var lastForegroundTargets: List<Target> = emptyList()
    /** True while an Instagram window is visible — keeps the tick alive so a reel open is caught even
     *  when the current surface (e.g. the feed) isn't itself budgeted. */
    private var surfaceAppVisible = false
    /** True while an allowlisted browser is visible — keeps the tick alive so navigation to a blocked
     *  site is caught by re-reading the omnibox. */
    private var browserVisible = false
    private var lastBounceToastElapsedMs = 0L
    private var lastContentPumpElapsedMs = 0L
    /**
     * The last content event of a burst, kept instead of dropped by the throttle. That event is the page
     * settling, and nothing else comes after it until the next tick, [TICK_MS] away.
     */
    private var contentTrailPending = false
    private val contentTrail = Runnable {
        contentTrailPending = false
        lastContentPumpElapsedMs = SystemClock.elapsedRealtime()
        requestPump()
    }
    private var browserCache: Set<String> = emptySet()
    private var browserCacheAtMs = 0L
    /** Last line emitted by [diagnose], so debug logging only fires when the resolved state changes. */
    private var lastDiagLine: String? = null
    /** Last line emitted by [diagnoseSelfDefense] — same once-per-distinct-state rule as [lastDiagLine]. */
    private var lastWatchDiagLine: String? = null
    /** Last line emitted by [diagnoseDisplays] — same once-per-distinct-state rule as [lastDiagLine]. */
    private var lastDspDiagLine: String? = null
    /** Which displays only just appeared — `settling=` in the census line. Diagnostics only. */
    private val displayArrivals = DisplayCensus.Arrivals()
    /**
     * One more pass once a settling display's time is up, so the census line states a verdict on it
     * (`untracked=` or not) instead of leaving `settling=` as the last word. Posted only from the
     * QA-gated [diagnoseDisplays], so the release build never runs it.
     */
    private val settleRecheck = Runnable { requestPump() }
    /** Whether the last window read used `getWindowsOnAllDisplays()`. `api=legacy` on an Android 16
     *  phone means the SDK guard is inverted and the multi-display path never ran. */
    private var lastAllDisplaysApi = false
    /** The display holding the active window on the last scan — where `GLOBAL_ACTION_HOME` will land. */
    private var lastActiveDisplayId: Int? = null
    /** Which displays offered watched Settings windows on the last self-defense pass. */
    private var lastWatchedDisplays: Set<Int> = emptySet()
    /** Node budget left after the last settings walk — an existing silent fail-open, now instrumented. */
    private var lastSettingsBudgetLeft = 0
    /** The displays [applyDecision] last decided to cover. */
    private var lastCover: Set<Int> = emptySet()
    /** Per-display census of the last scan, for [diagnose] and [diagnoseDisplays]. */
    private var lastCensus: List<DisplayCensus.Display> = emptyList()
    /** App windows on the last scan with no readable root/package — `opaque=` in [diagnose]. Log-only. */
    private val lastOpaqueWindows = ArrayList<String>(2)
    /** Last time a [DisplayManager.DisplayListener] callback drove a pump — see [scheduleDisplayPump]. */
    private var lastDisplayPumpElapsedMs = 0L
    private var displayListener: DisplayManager.DisplayListener? = null
    /** Whether the last [visibleWatchedScreen] read had to fall back to the active window because
     *  `getWindows()` had not offered it. Diagnostic only, but it is *the* N-2 question: if this is
     *  true on the device-admin page, `getWindows()` was the silent failure. */
    private var lastActiveWindowRescued = false
    /** Nodes walked by the last Instagram signal scan — diagnostic only (tells a pruned tree apart
     *  from a tree that simply doesn't have the reel pager in it). */
    private var lastIgNodeCount = 0

    /** How many Instagram windows the last scan walked. >1 means a popup/sheet was stacked over the
     *  app, which is exactly the case that used to read the wrong one. Diagnostic only. */
    private var lastIgWindowCount = 0
    /**
     * The last real read taken on each display before our own overlay started occluding it.
     *
     * One hold **per display**, because the framework's occlusion pruning is computed per display: with
     * one global hold, a tap on the phone releases the monitor's block. [DisplayHolds] carries the whole
     * argument, including the Gate B measurements this used to document. It also owns the per-display
     * "last window package" the moved-on test needs — see [noteForegroundPackage] for what deliberately
     * does not count as moving on.
     */
    private val holds = DisplayHolds<Foreground>()

    /** Which covered displays have been sent Home, and when — see [AutoExit] and [runAutoExits]. */
    private val autoExit = AutoExit()
    private val autoExitRunnable = Runnable { runCatching { runAutoExits() } }

    /** The reason card on each display — see [showReasonCard]. */
    private val reasonCards = HashMap<Int, ReasonCard>()

    /** The panel over Instagram's Explore grid — see [ExploreWall] and [updateExploreWall]. */
    private val exploreWall = ExploreWall()
    private var exploreWallView: ExploreWallView? = null
    private val exploreWallRunnable = Runnable { requestPump() }
    /** Last line emitted by [diagnoseExploreWall] — same once-per-distinct-state rule as [lastDiagLine]. */
    private var lastWallDiagLine: String? = null

    /** The tile over Instagram's Reels tab — see [ReelsTabCover] and [updateReelsTabCover]. */
    private val reelsTabCover = ReelsTabCover()
    private var reelsTabView: ReelsTabView? = null
    private val reelsTabRunnable = Runnable { requestPump() }
    /** Last line emitted by [diagnoseReelsTab] — once per distinct state, like [lastWallDiagLine]. */
    private var lastTabDiagLine: String? = null

    /** Recognises the Secure Folder unlock screen from its event class — see [SecureFolderGate]. */
    private val secureFolderGate = SecureFolderGate()

    /** Which packages own application windows and which are system chrome — see [WindowKindMemo]. */
    private val windowKinds = WindowKindMemo()
    /** Where [windowKinds] is saved, so a reboot does not bring the volume-press flicker back. Null
     *  until connected; nothing is noted before then. */
    private var windowKindStore: WindowKindStore? = null
    /** Cached overlay readings — see [readOverlayGrant]. */
    private var overlayGranted = true to true
    private var overlayGrantedAtMs = 0L
    /**
     * Owns the repair-mode stand-down, which used to be the bare expression `!canDrawOverlays()` and
     * on 2026-08-29 disarmed the entire Settings tier for minutes on a reading that was wrong. See
     * [OverlayRepairWatch] — it needs both readings to agree, and says so when it engages.
     */
    private val repairWatch = OverlayRepairWatch()
    /** Last Settings-side watchdog check — see [checkHealthWhileInSettings]. */
    private var lastHealthCheckElapsedMs = 0L
    /** When each witnessed Instagram id was last recorded as seen. An id absent from the map has not
     *  been seen this service lifetime and must confirm immediately rather than wait out the throttle.
     *  Keyed per id (rather than one timestamp for all) so a signal seen constantly cannot throttle a
     *  rarer one out of ever being confirmed. See [noteSignals]. */
    private val lastSignalConfirmElapsedMs = HashMap<String, Long>()
    /** Per-browser address-bar watch: turns a missing url_bar into "not yet" or "not ever". Fed the
     *  read by [omniboxFor], the on-screen browser set by [scanDisplays], and the durable
     *  version-keyed vouch by [omniboxIdsVouched]. */
    private val addressWatch = AddressWatch(idsVouched = ::omniboxIdsVouched)
    /** Cached omnibox-vouch verdicts, package → (vouched, elapsed-at). See [omniboxIdsVouched]. */
    private val omniboxVouchCache = HashMap<String, Pair<Boolean, Long>>()
    /** Last time each browser's readable omnibox was written through to the witness store. */
    private val lastOmniboxConfirmElapsedMs = HashMap<String, Long>()
    /** What each display's address bar said on the last scan — diagnostics only, for [diagnose]'s
     *  `addr=` field. Cleared at the start of every scan so a departed display cannot keep vouching. */
    private val lastOmniboxRead = HashMap<Int, BrowserTargets.Omnibox>()
    /** The union of Instagram signal ids seen on the last scan, across every display — the `igSignals=`
     *  field, and the canary's input. Diagnostic use only; the *decision* is per window per display. */
    private var lastSignals: Set<String> = emptySet()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!ticking) return
            pump()                       // re-scan: split panes / in-app surface changes fire no event
            if (ticking) handler.postDelayed(this, TICK_MS)
        }
    }

    /**
     * One pass for a whole burst of events, instead of one pass per event.
     *
     * Opening an app delivers ~10 window events within ~100 ms (measured 2026-10-01, 0.10.1 probe on the
     * S25). Pumping inline ran ten full scans back to back on the main thread, and the block overlay —
     * added by the FIRST of them — could not lay out or draw until the main thread came free: added at
     * +133 ms after launch, first laid out at +204. The pass the overlay needed had already run; the
     * other nine only kept it from appearing.
     *
     * Posting the pass puts it behind the events already queued on the main looper, and the flag turns
     * every one of those into a no-op, so the burst costs one scan. Nothing is lost by deferring: every
     * event's own bookkeeping ([noteForegroundPackage], [selfDefense]) still runs inline, and the pass
     * re-reads the whole screen from scratch, so the newest state is the only one that matters.
     *
     * Measured on the S25 (10 adb launches of a blocked app per build, median time from launch to the
     * overlay's first frame): one pass per event ~210 ms · this, 162 ms · a leading-edge pass inline plus
     * a 50 ms trailing throttle, 180 ms (two runs, 179 and 180). ⚠️ The leading edge is the trap: the
     * first event of a launch usually lands BEFORE the app's window is in the list, so that inline pass
     * finds nothing to block, and the throttle then holds back the pass that would have, for up to 50 ms.
     * Waiting for the queue to drain is what lets the one pass see the app.
     */
    private var pumpPending = false
    private val pumpRunnable = Runnable {
        pumpPending = false
        runCatching { pump() }
    }

    private fun requestPump() {
        if (pumpPending) return
        pumpPending = true
        handler.post(pumpRunnable)
    }

    /**
     * The read-only config dump the desk reads to learn the phone's real rules
     * (`tools/phone-config/snapshot.sh`; [ConfigSnapshot] for what is in it and what is left out):
     *
     *     adb shell dumpsys activity service com.appblock/.service.AppBlockerAccessibilityService config
     *
     * **Why `dumpsys activity service` and not `dumpsys accessibility`.** This route is
     * [android.app.Service.dump]'s documented one: ActivityManager asks the app's own process to run
     * it (`IApplicationThread.dumpService`), so it works on the **non-debuggable release build** —
     * the caller needs only the DUMP permission, which `adb shell` holds. `run-as` is refused on that
     * build, and `dumpsys accessibility` prints the framework's view of the connection without ever
     * calling into the service, so neither can read the app-private prefs.
     *
     * **Why only with the `config` argument.** With no arguments this prints one hint line. A bug
     * report runs `dumpsys activity service` over every app service with no arguments, and the
     * snapshot carries the private blocklist; it should never ride along in one.
     *
     * Read-only by construction: the stored blob is peeked ([PrefsRuleStore.peekStoredBlob]) rather
     * than [ActiveRules.ruleStore]`.load()`, which can seed, migrate and write, and
     * [BlocklistStore.domains] only reads. No argument changes anything.
     */
    override fun dump(fd: java.io.FileDescriptor?, writer: java.io.PrintWriter?, args: Array<out String>?) {
        val out = writer ?: return
        if (args?.contains("config") != true) {
            out.println("App-Block: add the argument `config` for the read-only rules snapshot.")
            return
        }
        val text = runCatching {
            val raw = PrefsRuleStore.peekStoredBlob(this)
            val settings = raw?.let { EngineCodec.decodeDurable(it) }
            ConfigSnapshot.render(
                build = ConfigSnapshot.Build(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong()),
                settings = settings,
                domains = BlocklistStore(this).domains(),
                rawUnreadable = raw != null && settings == null,
            )
        }.getOrElse { "App-Block: config snapshot failed: ${it.javaClass.simpleName}" }
        out.print(text)
        out.flush()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        liveness.connected(this)
        clock = AndroidEngineClock()
        ruleSource = ActiveRules.ruleSource(this)
        coordinator = BudgetCoordinator(
            clock,
            PrefsEngineStore(this, clock),
            AndroidClockIntegrity(this),
            ruleSource,
            exceptionWaitMs = ActiveRules.exceptionWaitMs,
            calendar = ActiveRules.holidays,
        )
        unlockController = DurableUnlockController(this)
        blocklistStore = ActiveRules.blocklistStore(this)
        witnessStore = SignalWitnessStore(this)
        omniboxWitnessStore = OmniboxWitnessStore(this)
        windowKindStore = WindowKindStore(this).also { windowKinds.restore(it.load()) }
        clockSettingsWatch?.stop()
        clockSettingsWatch = ClockSettingsWatch(this) {
            runCatching { coordinator.onClockSettingChanged() }
        }.also { it.start() }
        // The boot path for the accessibility button: the system binds an enabled accessibility
        // service on every start, so this is where "every start" is reachable from. start() sweeps
        // once and then keeps watching, because our connect and the framework's own write to
        // `accessibility_button_targets` happen during the same config read and nothing orders them.
        shortcutGuard?.stop()
        shortcutGuard = ShortcutTargetGuard(this).also { it.start() }
        registerDisplayListener()
    }

    /**
     * Watch for displays appearing and disappearing, so plugging a monitor in is noticed without waiting
     * for the next accessibility event.
     *
     * Registered with the service's own main-looper [handler], which is what keeps every display
     * callback on the same thread as the rest of the service state: **no new concurrency** around the
     * hold map or the attachment map, no locks, nothing volatile.
     *
     * The whole registration is wrapped, because [onServiceConnected] must never throw — a throw here
     * would kill the service and the watchdog would not notice for up to fifteen minutes.
     */
    private fun registerDisplayListener() {
        runCatching {
            displayListener?.let { displayManager.unregisterDisplayListener(it) }   // reconnect guard
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = scheduleDisplayPump()
                override fun onDisplayRemoved(displayId: Int) = scheduleDisplayPump()
                // Fires on every rotation of display 0 and, on this LTPO panel, on adaptive
                // refresh-rate changes. It must NEVER tear down a live overlay — that is a dropped
                // block-screen frame per rotation, i.e. the C-1 defect class. A re-pump is safe
                // because nothing is cached per display.
                override fun onDisplayChanged(displayId: Int) = scheduleDisplayPump()
            }
            displayManager.registerDisplayListener(listener, handler)
            displayListener = listener
        }
    }

    /**
     * All three display callbacks mean the same thing: re-enumerate.
     *
     * Deliberately non-load-bearing — every outcome is reachable from the window map on the next event
     * or tick, so a callback that never arrives costs latency, never correctness. Throttled so that an
     * adaptive-refresh-rate storm on the phone's own panel cannot become a pump storm.
     */
    private fun scheduleDisplayPump() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDisplayPumpElapsedMs < DISPLAY_PUMP_THROTTLE_MS) return
        lastDisplayPumpElapsedMs = now
        runCatching { pump() }
        diagnoseDisplays()
    }

    /**
     * Targets with a live rule — which is what makes a user-added app (Batch 4) enforced, since the
     * rule list *is* the registry.
     *
     * Cached briefly because this runs inside the per-window resolve (~700ms while Instagram is up)
     * and would otherwise re-read and re-decode prefs every pass. The staleness can only delay a
     * *newly added* block by a couple of seconds, immediately after the user deliberately added it;
     * a removal has already cost a 2-hour wait by the time it lands, so a moment of extra strictness
     * there is the safe direction.
     */
    private fun activeTargets(): Set<Target> {
        val now = SystemClock.elapsedRealtime()
        activeTargetsCache?.let { if (now - activeTargetsAtMs < ACTIVE_TARGETS_TTL_MS) return it }
        val fresh = ruleSource.rules().mapTo(mutableSetOf()) { it.target }
        activeTargetsCache = fresh
        activeTargetsAtMs = now
        return fresh
    }

    /**
     * Every event goes through here, so nothing thrown inside may escape: an uncaught exception on
     * this callback kills the service, and a dead service blocks nothing until the watchdog notices up
     * to 15 minutes later. The `lateinit` fields are the concrete risk — events can arrive before
     * [onServiceConnected] has finished wiring them, and that throws
     * `UninitializedPropertyAccessException` rather than anything the inner guards catch.
     *
     * Swallowing is the right call here specifically because the loop is self-healing: the next event
     * or the 5-second tick re-runs the whole decision from scratch, so one lost pass costs nothing.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching { handleEvent(event) }
    }

    private fun handleEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        val windowEvent = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (!windowEvent && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // First, and unfiltered: the gate's class name exists only on this event, and the prompt
            // that follows is a system window the foreground filter below would drop.
            event.packageName?.toString()?.let { pkg ->
                secureFolderGate.onWindowState(pkg, event.className?.toString(), SystemClock.elapsedRealtime())
            }
            noteForegroundPackage(event)
        }
        if (selfDefense(event)) return
        if (windowEvent) {
            requestPump()
            return
        }
        // Content-changed: Instagram (reel↔feed flips) and allowlisted browsers (navigating to a new URL)
        // change what to block without a window event, so poll them (throttled) while they're on screen.
        val pkg = event.packageName?.toString()
        if (pkg == InstagramSurface.PACKAGE || (pkg != null && BrowserTargets.isAllowlisted(pkg))) {
            val now = SystemClock.elapsedRealtime()
            val wait = lastContentPumpElapsedMs + CONTENT_THROTTLE_MS - now
            if (wait <= 0) {
                lastContentPumpElapsedMs = now
                requestPump()
            } else if (!contentTrailPending) {
                contentTrailPending = true
                handler.postDelayed(contentTrail, wait)
            }
        }
    }

    /**
     * Record who owns the screen, for the occlusion hold's "the user moved on" test.
     *
     * Two kinds of event carry our own package and must NOT count as moving on:
     *  - the block overlay itself being added or removed, and the self-defense Toast. Treating those as
     *    a foreground change would release the hold every time the overlay appears, which is precisely
     *    the once-a-second oscillation [DisplayHolds] exists to stop.
     *  - so only our real UI qualifies, identified by class: opening App-Block *is* leaving the blocked
     *    app, and the block screen shouldn't sit on top of the app's own settings.
     *
     * ## Which display the event is filed under
     *
     * At API 33+ an event carries its own display id, and one it could not attribute
     * (`INVALID_DISPLAY` = −1) is **dropped rather than filed under display 0** — filing it there would
     * let it release the *phone's* hold, which is the loosening direction. Below 33 no event carries a
     * display id at all, so every event files under display 0, byte-identical to today.
     */
    private fun noteForegroundPackage(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName && event.className?.toString() != MainActivity::class.java.name) return
        // Only an APPLICATION window changing means the user moved between apps. A system window
        // appearing over the current one does not — and on 2026-08-30 that was a user-drivable flicker:
        // press volume, the panel is `TYPE_SYSTEM`, its event named `com.android.systemui`, the moved-on
        // test read that as "left", and the block screen dropped for ~40-80 ms on every press. Measured
        // on hardware with the panel open: Instagram and TikTok `TYPE_APPLICATION`, One UI Home
        // `TYPE_APPLICATION`, Volume and the accessibility button `TYPE_SYSTEM`.
        //
        // ⚠️ Structural, not a package blocklist — the same discriminator shape as the settings-watch's
        // "our label on a *checkable* control". A list of system packages would go stale the first time
        // Samsung renamed one, and would be silently wrong rather than loudly wrong.
        //
        // A system window appearing over the current one is not the user leaving — press volume and the
        // panel's `com.android.systemui` event used to read as "left", dropping the block for 40–80 ms
        // on every press. See [WindowKindMemo] for why this is a *learned* judgement rather than the
        // obvious `type != TYPE_APPLICATION` test, which was built, measured, and broke the exit outright
        // (0/5 Home presses released, because a pruned launcher window has no readable type either).
        val type = changedWindowType(event)
        if (windowKinds.note(pkg, type, AccessibilityWindowInfo.TYPE_APPLICATION)) {
            windowKindStore?.save(windowKinds.snapshot())
        }
        if (BuildConfig.FAST_CAPS) {
            android.util.Log.d(
                EVT_TAG,
                "pkg=$pkg winId=${event.windowId} type=$type sysOnly=${windowKinds.isSystemOnly(pkg)} " +
                    "cls=${event.className}",
            )
        }
        if (windowKinds.isSystemOnly(pkg)) return
        val displayId =
            if (attributable) DisplayCensus.attribute(eventDisplayId(event)) ?: return
            else DisplayCensus.DEFAULT_DISPLAY
        // Reaching here is the proof that the moved-on release condition has a live channel to work
        // with, which is what retires that display's timeout backstop (C-1). It is fed only by the
        // events that survive the filter above, so the overlay cannot prove the point by its own churn.
        //
        // 💡 The system-window filter above deliberately gates the LATCH as well as the package. The
        // latch claims "the moved-on test has a live channel here", and only events that can actually
        // release are evidence of that. Retiring the backstop on volume-panel events, on a device where
        // no app event ever arrived, would leave a hold with no exit at all.
        holds.noteForegroundEvent(displayId, pkg)
    }

    /**
     * The accessibility window type of the window [event] is about, or null when it cannot be read.
     *
     * One extra `windowsOnAllDisplays` read per window-state event, deliberately **not** routed through
     * [windowsByDisplay]: that one owns the `lastAllDisplaysApi` diagnostic and the display-0 backfill
     * invariant, and neither belongs on this path. It is cheap next to what the pass this event triggers
     * is about to do — window enumeration is one binder call from the accessibility cache, while the
     * node walking that follows is what actually costs.
     */
    private fun changedWindowType(event: AccessibilityEvent): Int? {
        val id = event.windowId
        // -1 literal, not AccessibilityWindowInfo.UNDEFINED_WINDOW_ID: that constant is not public API.
        if (id == -1) return null
        fun typeIn(list: List<AccessibilityWindowInfo>?): Int? =
            list?.firstOrNull { runCatching { it.id }.getOrDefault(-1) == id }
                ?.let { runCatching { it.type }.getOrNull() }
        if (multiDisplay) {
            runCatching { windowsOnAllDisplays }.getOrNull()?.let { sparse ->
                for (i in 0 until sparse.size()) typeIn(sparse.valueAt(i))?.let { return it }
            }
        }
        return typeIn(runCatching { windows }.getOrNull())
    }

    /** The event's own display, or null below API 33 / when the framework never filled it in. */
    private fun eventDisplayId(event: AccessibilityEvent): Int? =
        if (attributable) runCatching { event.displayId }.getOrNull() else null

    /** Can the multi-display window read run? `getWindowsOnAllDisplays()` is API 30. */
    private val multiDisplay get() = Build.VERSION.SDK_INT >= MULTI_DISPLAY_SDK

    /**
     * Can an event be attributed to a display? `AccessibilityRecord.getDisplayId()` is API 33. Below
     * that NO event carries one, so every event files under display 0 — exactly what every line of this
     * service assumed before DeX.
     */
    private val attributable get() = Build.VERSION.SDK_INT >= EVENT_DISPLAY_SDK

    /**
     * One decision cycle: resolve what's foreground on **every** display (surface-aware for Instagram,
     * URL-aware for browsers), tick the engine once, cover the displays that need covering, and keep
     * ticking while anything blockable — a live target, a visible Instagram window, or a visible
     * browser — is on any screen.
     *
     * ⚠️ **The order below is load-bearing in two places, and both traps have been paid for once in
     * this file already.**
     *
     *  1. `coveredOnEntry` is the set as of **entry**, never after [DisplayOverlays.reconcile]. Reading
     *     it afterwards would treat a display we just covered as having been covered when its read was
     *     taken, flipping the arm/sustain branch. This is the per-display form of the old
     *     `holdThroughOcclusion` relying on `overlayView == null` being the *previous* pass's state.
     *  2. The **seed stays after** the overlay goes up, or the one-scan free frame comes back: the
     *     overlay appears, the next scan is already pruned, nothing has been held yet, and the block
     *     drops for ~200 ms.
     */
    private fun pump() {
        val now = SystemClock.elapsedRealtime()
        val coveredOnEntry = overlays.covered()
        val raw = scanDisplays()
        holds.retain(raw.keys + enumeratedDisplayIds())
        val effective = holds.effective(
            raw, Foreground::blockable, Foreground::holdPackages, coveredOnEntry, now, Foreground::subsumes,
        )
        diagnose(raw, effective)
        refreshForeground(mergeForegrounds(effective))
        val decision = coordinator.tick()
        applyDecision(decision, effective)
        updateExploreWall(effective, now)
        updateReelsTabCover(effective, now)
        val coveredNow = overlays.covered()
        for ((id, read) in effective) {
            if (id in coveredNow && read.blockable) holds.seed(id, read, read.holdPackages, now)
        }
        scheduleAutoExits(now)
        diagnoseDisplays()
        if (decision.target != null || surfaceAppVisible || browserVisible) startTicking() else stopTicking()
    }

    /**
     * The settings-watch (CONSTRAINTS lever A). A Settings screen about App-Block itself — the
     * Accessibility toggle, its "Turn off?" dialog, App info with Force stop / Uninstall, the
     * overlay-permission page — gets bounced to Home, so disabling the blocker isn't a zero-friction
     * escape. It also covers the wireless-debugging screen, which names nothing of ours (B-10).
     *
     * What counts as "about App-Block" is [SettingsWatch]'s call, and it is narrower than it looks:
     * a screen merely *containing* our label is a list of every app on the phone as often as it is a
     * page about us (C-4). The service's job is only to hand over the screen's identity along with
     * its words — see [visibleWatchedScreens].
     *
     * ⚠️ **One [SettingsWatch.Screen] per display, OR-ed — never merged into one.** That is a
     * correctness argument, not a preference: `isBypassScreen` is `markers && !exclusions`, so a string
     * from the *phone's* Settings screen could satisfy an exclusion and suppress a bounce the monitor
     * had earned — a fail-open manufactured by a refactor, on the tier that guards every other tier.
     *
     * An open durable-change window makes "switch the service off" a gated loosening like any other
     * (CONSTRAINTS §6) — but only that. It no longer stands down the *installer* tier, so it can't
     * also buy an uninstall; see [SettingsWatch.shouldBounce] for why that mattered. Setup being
     * incomplete stands down everything, and a missing overlay permission drops the Settings tier to
     * repair mode so the blocker can't guard the app out of its own repair.
     *
     * Returns true when it bounced (the event needs no further handling).
     */
    private fun selfDefense(event: AccessibilityEvent): Boolean {
        val pkg = event.packageName?.toString()
        if (!SettingsWatch.isWatched(pkg)) return false
        checkHealthWhileInSettings()
        // The stand-downs are passed through rather than short-circuited here, because they no longer
        // agree: an open window stands down the Settings tier but leaves the installer tier armed
        // (B-8). Only setup-incomplete disarms everything. Cost is one text walk while a window is
        // open in Settings, which is bounded and rare.
        val screens = visibleWatchedScreens()
        lastWatchedDisplays = screens.keys
        val setupIncomplete = !Watchdog.setupCompleted(this)
        val windowOpen = unlockController.isOpen()
        val (canDraw, opAllows) = readOverlayGrant()
        val repairMode = repairWatch.observe(canDraw, opAllows, SystemClock.elapsedRealtime())
        // Repair mode disarms every rule below, so it may never be silent again (2026-08-29). Forcing
        // the health report past its throttle is what turns "the guard is down" into a notification the
        // user can see, on the pass it happens rather than up to fifteen minutes later.
        if (repairWatch.justEngaged) announceRepairMode()
        // The three stand-downs are read ONCE per pass, above, and applied identically to every
        // display's screen. Only the screen itself is per display.
        val bounce = screens.values.any { screen ->
            SettingsWatch.shouldBounce(
                packageName = pkg,
                screen = screen,
                selfLabel = getString(R.string.app_name),
                setupIncomplete = setupIncomplete,
                windowOpen = windowOpen,
                repairMode = repairMode,
            )
        }
        diagnoseSelfDefense(pkg, screens, setupIncomplete, windowOpen, repairMode, bounce)
        if (!bounce) return false
        performGlobalAction(GLOBAL_ACTION_HOME)
        DisplayCoverage.bounceDisplay(screens.keys, lastActiveDisplayId)?.let { launchHomeOn(it) }
        val now = SystemClock.elapsedRealtime()
        if (now - lastBounceToastElapsedMs > BOUNCE_TOAST_THROTTLE_MS) {
            lastBounceToastElapsedMs = now
            // Which price this bounce actually carries. Read at toast time rather than cached: the
            // key can be created while the service is alive, and the throttle makes this at most one
            // prefs read per 3 s.
            val message =
                if (LockStore(this).isConfigured()) R.string.self_defense_bounce
                else R.string.self_defense_bounce_nokey
            Toast.makeText(this, getString(message), Toast.LENGTH_SHORT).show()
        }
        return true
    }

    /**
     * A second, display-targeted Home for a watched Settings screen the global action may miss.
     *
     * `performGlobalAction(GLOBAL_ACTION_HOME)` injects a HOME key event, which goes to the
     * **input-focused** display and is not selectable. In DeX dual mode the phone can hold focus while a
     * page about App-Block sits open on the monitor, so the global action lands on the wrong screen —
     * a fail-open on the tier that guards every other tier.
     *
     * Purely additive: the global action has already fired, so if the platform refuses this we are
     * exactly where we would have been without it, and `active=` in the `AppBlockWatch` line says so.
     * `setLaunchDisplayId` is API 26, i.e. minSdk, so it needs no guard.
     */
    private fun launchHomeOn(displayId: Int) {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle(),
            )
        }
    }

    /**
     * The watchdog's check, run from here as well as from its 15-minute worker, throttled to once per
     * [HEALTH_CHECK_THROTTLE_MS] and only while a watched Settings package is on screen.
     *
     * Two of the doors the 2026-08-21 audit found — the device-admin entry (N-2) and the battery
     * exemption (N-3) — are switched off on *list* pages, which the settings-watch rightly never
     * bounces; detection plus self-repair is the answer for those, not a bounce. The worker alone
     * would notice up to fifteen minutes later, by which time the user has moved on and the nag reads
     * as noise. Checked here, the toggle flips and the notification lands while the page is still on
     * screen, which is the moment it reads as a consequence. Settings is the only place any of these
     * can change from, so this is also the only place worth paying for the check.
     */
    private fun checkHealthWhileInSettings() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHealthCheckElapsedMs < HEALTH_CHECK_THROTTLE_MS) return
        lastHealthCheckElapsedMs = now
        if (!Watchdog.setupCompleted(this)) return
        Watchdog.report(this, Watchdog.currentHealth(this))
    }

    /**
     * Repair mode has just engaged, so the Settings tier is standing down — say so out loud.
     *
     * The throttle is reset rather than respected: [checkHealthWhileInSettings] has almost always run
     * moments earlier on this same screen, so honouring it would swallow the one report that matters.
     * The health this posts is `NO_OVERLAY`, which is exactly right — repair mode only engages when
     * both readings agree the permission is gone, or when a disagreement has outlived its grace, and
     * "Appear on top is off, blocked apps just throw you Home" is the honest description of both.
     *
     * This is the fix for the *silence*, which is what made the 2026-08-29 outage a P0 rather than a
     * bug: the guard came down, nothing said so, and the two symptoms it produced were written up that
     * morning as two unrelated mysteries.
     */
    private fun announceRepairMode() {
        if (!Watchdog.setupCompleted(this)) return
        lastHealthCheckElapsedMs = SystemClock.elapsedRealtime()
        runCatching { Watchdog.report(this, Watchdog.currentHealth(this)) }
    }

    /**
     * Why a settings-watch decision came out the way it did, on QA builds only, logged once per
     * distinct state. The instrument N-2 needed and did not have: on the phone the device-admin page
     * simply failed to bounce, and separating "the screen never reached the rules" from "the rules
     * said no" cost a whole cable session of `dumpsys` and inference.
     *
     * Read it as: `pkg` · how many strings the screen offered · whether our label was among them ·
     * which control word matched, if any · whether it sat on a **checkable** control (rule 3, the
     * accessibility-button picker) · `rescued=true` when the active window had to be pulled in
     * because `getWindows()` had not offered it (**this is the N-2 answer** — true on the device-admin
     * page means `getWindows()` was the silent failure) · the three stand-downs · the verdict.
     *
     * `repairMode` now carries its evidence rather than just its value: `repairMode=false(disagree 42s)`
     * means `canDrawOverlays()` is saying no while the app op says the permission is held, and the tier
     * is deliberately staying armed. That is the state that ran silently for minutes on 2026-08-29 and
     * cost two mis-written audit entries; printed, it names itself.
     *
     * `adb logcat -s AppBlockWatch`, open Device admin apps, tap the App-Block row, read one line.
     *
     * Strings are counted, never printed. Every string on a watched Settings screen is fair game to
     * log by the same argument the omnibox diagnostic uses in reverse — but titles alone would leak
     * which Settings pages were visited, and the counts answer the question just as well.
     */
    private fun diagnoseSelfDefense(
        packageName: String?,
        screens: Map<Int, SettingsWatch.Screen>,
        setupIncomplete: Boolean,
        windowOpen: Boolean,
        repairMode: Boolean,
        bounce: Boolean,
    ) {
        if (!BuildConfig.DEBUG && !BuildConfig.FAST_CAPS) return
        val label = getString(R.string.app_name)
        // Counts sum across displays so titles=/texts=/checkables= keep meaning what they meant, and the
        // three `namesUs` flags stay "anywhere on any watched screen", which is what the rules ask.
        val titles = screens.values.flatMap { it.titles }
        val texts = screens.values.flatMap { it.texts }
        val checkables = screens.values.flatMap { it.checkables }
        val namesUs = texts.any { it.contains(label, ignoreCase = true) }
        val titleNamesUs = titles.any { it.contains(label, ignoreCase = true) }
        val checkNamesUs = checkables.any { it.contains(label, ignoreCase = true) }
        val control = SettingsWatch.settingsControls.firstOrNull { needle ->
            texts.any { it.contains(needle, ignoreCase = true) }
        }
        // Bucketed, not exact: this line is deduplicated by equality, and a per-second value would make
        // every event a new line — an instrument that floods the log it is read from is not one.
        val disagreeMs = repairWatch.disagreementMs(SystemClock.elapsedRealtime())
        val repair =
            if (disagreeMs >= DISAGREE_BUCKET_MS) {
                "$repairMode(disagree ~${disagreeMs / DISAGREE_BUCKET_MS * (DISAGREE_BUCKET_MS / 1_000)}s)"
            } else {
                "$repairMode"
            }
        // dsp= says whether the self-defense tier can even SEE the monitor's Settings page; active= says
        // where the injected HOME is going to land. `dsp=[3] active=0` with `bounce=true` is the
        // fail-open shape: the tier fired and the kick went to the wrong screen. budgetLeft= covers an
        // EXISTING silent fail-open — running the settings walk out of budget makes it miss the screen,
        // and until now there was no instrument for it at all.
        val line = "pkg=${packageName?.substringAfterLast('.')} " +
            "titles=${titles.size} texts=${texts.size} " +
            "checkables=${checkables.size} " +
            "namesUs=$namesUs titleNamesUs=$titleNamesUs checkNamesUs=$checkNamesUs control=$control " +
            "rescued=$lastActiveWindowRescued " +
            "dsp=${DisplayCensus.order(screens.keys)} active=$lastActiveDisplayId " +
            "budgetLeft=$lastSettingsBudgetLeft " +
            "setupIncomplete=$setupIncomplete windowOpen=$windowOpen repairMode=$repair " +
            "bounce=$bounce"
        if (line == lastWatchDiagLine) return
        lastWatchDiagLine = line
        android.util.Log.d(WATCH_TAG, line)
    }

    /**
     * The two overlay-permission readings — `Settings.canDrawOverlays()` and the corroborating app-op
     * check — cached together for [OVERLAY_CHECK_TTL_MS] because this is consulted per Settings event
     * and both are binder calls. Defaults to granted-and-allowed so a check that hasn't happened yet
     * leaves the self-defense armed rather than open.
     *
     * Cached as a pair on purpose: [OverlayRepairWatch] is judging whether the two *agree*, so reading
     * them at different moments would let the cache manufacture a disagreement that never existed.
     */
    private fun readOverlayGrant(): Pair<Boolean, Boolean> {
        val now = SystemClock.elapsedRealtime()
        if (now - overlayGrantedAtMs > OVERLAY_CHECK_TTL_MS) {
            overlayGranted = Settings.canDrawOverlays(this) to overlayAppOpAllows(this)
            overlayGrantedAtMs = now
        }
        return overlayGranted
    }

    /**
     * All visible text (text + contentDescription) of windows owned by watched settings packages,
     * with each window's *identity* offered separately — see [SettingsWatch.Screen] for why a flat bag
     * of strings was audit finding C-4.
     *
     * Two title candidates are taken per window and **both** kept rather than the first that answers:
     * the framework's window title is often just the activity label ("Settings"), and letting that
     * mask the collapsing-toolbar heading would quietly disarm the title rule on the one screen that
     * matters most, the Accessibility toggle page.
     *
     * The first text in reading order is a candidate only when a window offers neither, and that
     * restraint is the point. It is right on every Settings screen captured at Gate F — the toolbar
     * comes first in the tree, giving "Apps", "Appear on top", "Installed apps", "Developer options" —
     * but a list scrolled so that App-Block's own row is at the top would read as a screen about
     * App-Block, which is the exact false positive this whole change exists to remove.
     *
     * ## One screen per display, and a budget per display
     *
     * A Settings page about App-Block can be opened on a DeX monitor, and until 2026-08-30 this read
     * only the default display's windows — so that page reached no rule at all and was never bounced.
     * The tier that guards every other tier was single-display.
     *
     * The budget is **per display, not shared**, and that is mandatory rather than tidy: a shared 800
     * lets a deep Settings page on one display starve the walk on the other, and a starved walk reads as
     * an innocent screen. The `walked` window-id set stays shared, because accessibility window ids come
     * from one global counter and cannot collide across displays.
     *
     * `getRootInActiveWindow()` is documented **global** — *"It could be from any logical display"* — so
     * the N-2 second channel does not go blind on DeX. But its result no longer belongs to display 0 by
     * assumption, which is what the attribution below is for.
     */
    private fun visibleWatchedScreens(): Map<Int, SettingsWatch.Screen> {
        val out = LinkedHashMap<Int, SettingsWatch.Screen>(2)
        val walked = HashSet<Int>(6)
        val byDisplay = windowsByDisplay()
        var lowestBudget = NODE_BUDGET
        for (displayId in DisplayCensus.order(byDisplay.keys)) {
            val titles = ArrayList<CharSequence>(6)
            val texts = ArrayList<CharSequence>(64)
            val checkables = ArrayList<CharSequence>(8)
            var budget = NODE_BUDGET
            for (window in byDisplay[displayId].orEmpty()) {
                runCatching {
                    val root = window.root ?: return@runCatching
                    if (!SettingsWatch.isWatched(root.packageName?.toString())) return@runCatching
                    walked.add(window.id)
                    val firstIndex = texts.size
                    val heading = ArrayList<CharSequence>(1)
                    budget = collectTexts(root, texts, heading, checkables, budget)
                    val found = titles.size
                    window.title?.takeIf { it.isNotBlank() }?.let { titles.add(it) }
                    titles.addAll(heading)
                    if (titles.size == found) texts.getOrNull(firstIndex)?.let { titles.add(it) }
                }
                if (budget <= 0) break
            }
            lowestBudget = minOf(lowestBudget, budget)
            if (texts.isNotEmpty() || titles.isNotEmpty()) {
                out[displayId] = SettingsWatch.Screen(titles, texts, checkables)
            }
        }
        lastActiveWindowRescued = false
        // Second channel for the window the user is actually looking at — see
        // [SettingsWatch.shouldWalkActiveWindow] for the N-2 hardware failure that bought it. Only
        // ever *adds* a window the first pass missed, so on the ordinary screen this is one set lookup.
        if (lowestBudget > 0) {
            runCatching {
                val active = rootInActiveWindow ?: return@runCatching
                if (!SettingsWatch.shouldWalkActiveWindow(
                        walkedWindowIds = walked,
                        activeWindowId = active.windowId,
                        activePackageName = active.packageName?.toString(),
                    )
                ) {
                    return@runCatching
                }
                lastActiveWindowRescued = true
                val heading = ArrayList<CharSequence>(1)
                val rescuedTexts = ArrayList<CharSequence>(64)
                val rescuedCheckables = ArrayList<CharSequence>(8)
                lowestBudget = collectTexts(active, rescuedTexts, heading, rescuedCheckables, lowestBudget)
                // Heading yes, first-text-in-reading-order no. The window title this window would have
                // been judged against isn't available on this path, and the first-text candidate is
                // only safe *because* it is the last resort of a window that offered neither (C-4): a
                // list scrolled so App-Block's row sits at the top would otherwise read as a page about
                // App-Block. Rule 2 still sees every string, which is what N-2 needs.
                val id = rescuedDisplayId(active)
                val existing = out[id]
                out[id] = SettingsWatch.Screen(
                    titles = (existing?.titles.orEmpty() + heading),
                    texts = (existing?.texts.orEmpty() + rescuedTexts),
                    checkables = (existing?.checkables.orEmpty() + rescuedCheckables),
                )
            }
        }
        lastSettingsBudgetLeft = lowestBudget
        return out
    }

    /**
     * Which display the rescued active window belongs to.
     *
     * `AccessibilityWindowInfo.getDisplayId()` is API 30; below that only one display can exist, so
     * defaulting to [DisplayCensus.DEFAULT_DISPLAY] is exact rather than a guess.
     */
    private fun rescuedDisplayId(active: AccessibilityNodeInfo): Int = runCatching {
        if (Build.VERSION.SDK_INT >= MULTI_DISPLAY_SDK) {
            active.window?.displayId ?: DisplayCensus.DEFAULT_DISPLAY
        } else {
            DisplayCensus.DEFAULT_DISPLAY
        }
    }.getOrDefault(DisplayCensus.DEFAULT_DISPLAY)

    /**
     * Depth-first text collection, capped at [budget] nodes so a huge tree can't stall the service.
     * The first node marked as a heading also lands in [heading] — that is a screen title on every
     * layout that bothers to declare one, and it survives scrolling, which the position of the text
     * itself does not.
     *
     * A node the framework reports as `isCheckable` also lands in [checkables], which is what lets the
     * watch tell "a switch **called** App-Block" from "a row *next to* an unlabelled switch" — the one
     * distinction that separates the accessibility-button picker from every list it otherwise looks
     * exactly like. See [SettingsWatch.Screen.checkables] for the two captures that settled it. Both
     * text and contentDescription are taken, because on the picker One UI fills in both and there is no
     * reason to bet on which survives a Samsung layout change.
     */
    private fun collectTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<CharSequence>,
        heading: MutableList<CharSequence>,
        checkables: MutableList<CharSequence>,
        budget: Int,
    ): Int {
        if (budget <= 0) return 0
        var remaining = budget - 1
        runCatching {
            val checkable = runCatching { node.isCheckable }.getOrDefault(false)
            node.text?.let {
                out.add(it)
                if (checkable) checkables.add(it)
                if (heading.isEmpty() && isHeading(node)) heading.add(it)
            }
            node.contentDescription?.let {
                out.add(it)
                if (checkable) checkables.add(it)
            }
        }
        for (child in childrenOf(node)) {
            if (remaining <= 0) break
            remaining = collectTexts(child, out, heading, checkables, remaining)
        }
        return remaining
    }

    /**
     * Android's own "this node is a heading" flag, added in API 28 — below that it simply never fires
     * and the window title / first-text candidates carry the rule. Read through a version check rather
     * than a min-SDK bump because 26 costs nothing to keep and this is one of three sources.
     */
    private fun isHeading(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading

    /**
     * Inform the coordinator if the *target* changed. Tracking by target — not package — is what lets
     * Instagram flip between budgeted (reel player) and free (feed/DMs) within the one package.
     *
     * ⚠️ [fg] is the **merged** read across displays, and its target list must be order-stable between
     * passes with unchanged content. An order that flapped would call `onForegroundTargets` every pass,
     * which banks the accrued time and re-picks the accruing target — splitting one sitting between two
     * budgets so that neither ever reaches its cap. That is why the ordering lives in
     * [DisplayCensus.mergeTargets], with a test, rather than in a map's iteration order.
     */
    private fun refreshForeground(fg: Foreground) {
        surfaceAppVisible = fg.instagramVisible
        browserVisible = fg.browserVisible
        if (fg.targets != lastForegroundTargets) {
            lastForegroundTargets = fg.targets
            coordinator.onForegroundTargets(fg.targets)
        }
    }

    /**
     * One [Foreground] for the coordinator and the block message, folded from the per-display reads.
     *
     * Deliberately impure and short: **coverage is decided per display from the per-display reads and
     * never from this merge**, so a mistake here can only pick the wrong *message*. The one part that is
     * not cosmetic — the target order, which decides accrual — is delegated to
     * [DisplayCensus.mergeTargets], which is pure and tested.
     *
     * Visibility flags are OR-ed across displays, so a browser or Instagram on the monitor keeps the
     * 5-second tick alive.
     */
    private fun mergeForegrounds(reads: Map<Int, Foreground>): Foreground {
        val ordered = DisplayCensus.order(reads.keys).mapNotNull { reads[it] }
        return Foreground(
            targets = DisplayCensus.mergeTargets(reads.mapValues { it.value.targets }),
            instagramVisible = ordered.any { it.instagramVisible },
            browserVisible = ordered.any { it.browserVisible },
            webBlock = ordered.firstNotNullOfOrNull { it.webBlock },
            webHost = ordered.firstNotNullOfOrNull { it.webHost },
            webPkg = ordered.firstNotNullOfOrNull { it.webPkg },
        )
    }

    private data class Foreground(
        /**
         * Every target on screen, strictest-wins, in precedence order: the package match first, then
         * any surface-detected one. Usually 0 or 1 — two only for Instagram, which carries app-wide
         * closing hours *and* a reels budget.
         */
        val targets: List<Target>,
        val instagramVisible: Boolean,
        val browserVisible: Boolean = false,
        val webBlock: BrowserPolicy.WebBlock? = null,
        val webHost: String? = null,
        /** Which browser produced [webBlock] — the overlay's exit needs to steer that same browser. */
        val webPkg: String? = null,
        /**
         * The packages on this display that [targets] came from — see [holdPackages], the only reader.
         * Kept beside [targets] rather than derived from them because a built-in `Target` carries a key,
         * not a package.
         */
        val budgetedPackages: Set<String> = emptySet(),
        /** Instagram's tab bar and Explore page on this display — see [updateExploreWall]. */
        val exploreRead: ExploreWall.Read? = null,
        /** Instagram's tab bar on this display — see [updateReelsTabCover]. */
        val reelsTabRead: ReelsTabCover.Read? = null,
    ) {
        /**
         * "Is anything limited on screen?" — the question every existing caller was really asking of
         * the old single-target field. Kept as a derived property so those readers stay correct while
         * the resolution underneath became plural.
         */
        val target: Target? get() = targets.firstOrNull()

        /**
         * Is anything block-worthy on this display? — the arm condition the old `holdThroughOcclusion`
         * used inline, named so [DisplayHolds.effective] can take it as `Foreground::blockable`.
         */
        val blockable: Boolean get() = target != null || webBlock != null

        /**
         * Does this read still carry every cause [held] did? A covered read that does not is partly
         * pruned and must not replace the hold — see [DisplayHolds.effective]. The case that made this
         * necessary: Instagram behind our overlay still reads as `ig_app` (whole-app hours) after the
         * reel pager has been pruned away, which used to re-arm the hold without `ig_reels_explore`.
         */
        fun subsumes(held: Foreground): Boolean =
            targets.containsAll(held.targets) && (held.webBlock == null || webBlock != null)

        /**
         * Every package whose presence on screen justifies keeping this block up — what
         * [DisplayHolds.effective] arms the occlusion hold with.
         *
         * ⚠️ **[webPkg] is in here for a reason and removing it is a lockout, not a loosening.** A web
         * block has no [targets] at all, so without the browser this set would be empty for every
         * blocked URL; the hold would then release on the browser's own next event, which is a flicker,
         * and — worse — the set would carry no way to distinguish "still on the blocked page" from
         * "left". `webPkg` is non-null whenever [webBlock] is, set on the same pass in `resolveDisplay`.
         *
         * The launcher is deliberately **absent**: pressing Home must release the hold, and that is the
         * whole exit this test exists to provide (see [OcclusionHold]).
         */
        val holdPackages: Set<String>
            get() = if (webPkg == null) budgetedPackages else budgetedPackages + webPkg
    }

    /**
     * Scan **every** display's visible windows, one [Foreground] each.
     *
     * ⚠️ **Two things must happen once for the whole pass, not once per display**, and getting either
     * wrong looks like tidy refactoring:
     *
     *  - **`addressWatch.retain`** takes the union of browsers visible on *any* display. Called per
     *    display it would evict a browser visible on the other one, and eviction hands back a fresh
     *    settling grace — so a missing `url_bar` resolves to "not yet" (allow) instead of "not ever"
     *    (block), and **website blocking silently stops firing, on the phone too, the moment a monitor
     *    is connected.**
     *  - **`noteSignals`** takes the union, per its own KDoc. Per display it would still be correct — a
     *    union of a union — but would pay the [SignalCanary] confirm throttle twice.
     *
     * [InstagramSurface.targetForWindows] is called **once per display**, on that display's own
     * per-window signal list. Flattening across displays would let `explorePreview` pair a
     * `context_menu` on the monitor with an `explore_action_bar` on the phone and manufacture a block —
     * over-blocking, so the safe direction, but a false block nobody could explain. Per-display costs
     * nothing real: a `PopupWindow` is anchored to its host window and can never land on a different
     * display from its own grid.
     *
     * Node budgets are spent **per display**, deliberately. A shared budget's failure mode is
     * starvation, and a starved walk reads as "free surface" — fail-open.
     *
     * **Single display: one iteration, the identical body, the same accumulators over the same window
     * set.** Identical to what this did before.
     */
    private fun scanDisplays(): Map<Int, Foreground> {
        lastIgWindowCount = 0
        lastIgNodeCount = 0
        lastOmniboxRead.clear()
        lastOpaqueWindows.clear()
        val byDisplay = windowsByDisplay()
        val enumerated = enumeratedDisplayIds()
        lastActiveDisplayId = activeDisplayId(byDisplay)
        val visibleBrowsers = HashSet<String>()
        val allSignals = HashSet<String>()
        var sawInstagram = false
        val out = LinkedHashMap<Int, Foreground>(byDisplay.size)
        val census = ArrayList<DisplayCensus.Display>(byDisplay.size + 1)
        for (displayId in DisplayCensus.order(byDisplay.keys + enumerated)) {
            val windows = byDisplay[displayId]
            if (windows == null) {
                // DisplayManager lists it, accessibility gave us no window list for it. `untracked=` in
                // the census is what names this, and on DeX it is the answer to whether the detection
                // half works on this hardware at all.
                census.add(DisplayCensus.Display(displayId, enumerated = true, windowCount = null))
                continue
            }
            val scan = resolveDisplay(displayId, windows, visibleBrowsers, allSignals)
            out[displayId] = scan.foreground
            if (scan.foreground.instagramVisible) sawInstagram = true
            census.add(
                DisplayCensus.Display(
                    id = displayId,
                    enumerated = displayId in enumerated,
                    windowCount = windows.size,
                    topPackage = scan.topPackage?.substringAfterLast('.'),
                    target = scan.foreground.target?.key,
                    carriesCause = scan.foreground.blockable,
                ),
            )
        }
        lastCensus = census
        lastSignals = allSignals
        // Once for the whole pass — see the KDoc. A per-display call here is a silent website-blocking
        // bypass, and a per-display noteSignals double-pays the canary throttle.
        addressWatch.retain(visibleBrowsers)
        if (sawInstagram) noteSignals(allSignals)
        return out
    }

    /** One display's scan result, plus the two log-only facts the census needs from it. */
    private class DisplayScan(val foreground: Foreground, val topPackage: String?)

    /**
     * One display's foreground, resolving three things from that display's own windows: the budgeted
     * [Target] (a whole-app TikTok/X in any pane wins, else Instagram's reel surface), whether Instagram
     * is visible, and the website decision (an allowlisted browser on a blocked URL, or any
     * non-allowlisted browser at all).
     *
     * The body is what [scanDisplays] used to be in full; [visibleBrowsers] and [allSignals] are the two
     * cross-display accumulators it must contribute to rather than act on.
     */
    private fun resolveDisplay(
        displayId: Int,
        windowList: List<AccessibilityWindowInfo>,
        visibleBrowsers: MutableSet<String>,
        allSignals: MutableSet<String>,
    ): DisplayScan {
        // Every distinct package owning a visible window, in getWindows() order (topmost first) — not
        // the first one that happened to match a target. This used to be a single `packageTarget` var
        // filled by the first hit, which meant exactly one budgeted app reached the engine however many
        // were on screen, and a second app in the other split-screen pane was neither gated nor metered.
        // See AppTargets.foregroundTargets, which owns the mapping and the reasoning.
        val onScreenPackages = LinkedHashSet<String>(4)
        // Every Instagram window, not the first one. A reel's long-press menu is a second window owned
        // by com.instagram.android, and getWindows() offers it first (topmost). Taking only the first
        // meant reading a 28-node context menu instead of the reel player under it. See
        // InstagramSurface.targetForWindows.
        val instagramRoots = ArrayList<AccessibilityNodeInfo>(2)
        var browserVisible = false
        var webBlock: BrowserPolicy.WebBlock? = null
        var webHost: String? = null
        var browserPkg: String? = null      // whose omnibox we read — also the overlay's exit target
        var omnibox: BrowserTargets.Omnibox? = null   // diagnostics only — what the address bar said
        // Every allowlisted browser *on screen*, which is wider than the one we read: only the first
        // browser window gets an omnibox read, but a second one in the other split-screen pane is still
        // present and its watch must survive the pass. Accumulated ACROSS displays — see AddressWatch.retain.
        val browsers = browserPackages()
        // Windows that are Secure Folder's door (the unlock screen while the gate is armed) or a
        // browser that can only live inside the folder. They answer to Target.SECURE_FOLDER below.
        val folderPackages = LinkedHashSet<String>(2)
        val nowElapsed = SystemClock.elapsedRealtime()
        for (window in windowList) {
            // Isolate each window. A live tree churns under the walk (a playing reel especially), so
            // reading it can throw on a recycled / not-sealed node. One bad window must never collapse
            // the whole resolution to "nothing foreground" - silently doing that stops accrual AND the
            // 5s tick, which is exactly how a blocker fails open.
            runCatching {
                val root = window.root
                val pkg = root?.packageName?.toString()
                if (pkg == null) {
                    // Secure Folder canary, log-only. An app window we were handed but cannot read is
                    // the one shape a user-150 window could take if the system lists it and withholds
                    // its tree; Samsung Internet in there (same package as user 0's, which IS blocked)
                    // went unblocked on 2026-11-03. A non-empty `opaque=` names that case; an empty one
                    // while the container browser is on screen means it is not listed at all.
                    if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        lastOpaqueWindows.add("d$displayId:${window.title ?: "?"}")
                    }
                    return@runCatching
                }
                onScreenPackages.add(pkg)
                if (secureFolderGate.isDoor(pkg, nowElapsed) || SecureFolderGate.isContainerBrowser(pkg, browsers)) {
                    folderPackages.add(pkg)
                }
                if (pkg == InstagramSurface.PACKAGE) instagramRoots.add(root)
                if (BrowserTargets.isAllowlisted(pkg)) visibleBrowsers.add(pkg)
                if (webBlock == null &&
                    (BrowserTargets.isAllowlisted(pkg) || BrowserTargets.isWebApp(pkg) ||
                        pkg in browsers || BrowserTargets.isKnownBrowser(pkg))
                ) {
                    browserVisible = true
                    val read =
                        if (BrowserTargets.isAllowlisted(pkg)) omniboxFor(root, pkg)
                        else BrowserTargets.Omnibox.Unknown
                    browserPkg = pkg
                    omnibox = read
                    webBlock = BrowserPolicy.decide(
                        pkg,
                        isBrowser = pkg in browsers,
                        omnibox = read,
                        blocklist = blocklistStore.domains().toSet(),
                    )
                    if (webBlock == BrowserPolicy.WebBlock.BLOCKED_SITE && read is BrowserTargets.Omnibox.Url) {
                        webHost = DomainMatcher.host(read.value)
                    }
                }
            }
        }
        // One signal set per Instagram window, sharing this DISPLAY's node budget so a cheap popup
        // cannot starve the walk of the window that actually matters.
        val probe = ExploreProbe()
        val tabProbe = ReelsTabProbe()
        val perWindowSignals = collectInstagramSignals(instagramRoots, probe, tabProbe)
        // Union — for the canary and the log only, and accumulated across displays by the caller. The
        // *decision* is per-window within this display (see below).
        perWindowSignals.forEach { allSignals.addAll(it) }
        // Both, not either. The package match used to win outright, which made the surface target
        // unreachable whenever a package also matched — and for Instagram a package now always
        // matches (its whole-app closing hours), so the reels budget would have gone dark.
        // Strictest-wins across windows, never on the union: a share sheet carrying a sender field
        // must not exempt a firehose reel playing in a different window. Per DISPLAY, so a preview card
        // on one screen cannot pair with a grid on the other.
        val surfaceTarget = InstagramSurface.targetForWindows(perWindowSignals)
        // The mapping itself is pure and tested; this side only supplies what it saw. Order matters —
        // the engine gates every target here but accrues to the first, so topmost must stay first.
        // Hoisted: read once so the target list and the package set below cannot be resolved against
        // two different rule snapshots, which would let the hold be justified by a package that did not
        // produce a target on this same pass.
        val active = activeTargets()
        val topmost = onScreenPackages.toList()
        // Secure Folder's door and container-only browsers carry no package mapping of their own
        // (Settings and the fingerprint prompt are not Secure Folder outside the gate), so they join
        // here, only while the rule is active. Schedule-only, so its place in the list never decides
        // which budget accrues.
        val folderTarget = folderPackages.isNotEmpty() && Target.SECURE_FOLDER in active
        val packageTargets = AppTargets.foregroundTargets(topmost, active, surfaceTarget)
        val targets =
            if (folderTarget && Target.SECURE_FOLDER !in packageTargets) packageTargets + Target.SECURE_FOLDER
            else packageTargets
        // Instagram is added explicitly when only the *surface* matched: a reels/Explore block can exist
        // with no package target at all (it did before RULES_VERSION 5 made Instagram one), and without
        // this the hold for a reel would be justified by nothing and drop on the first event. The folder's
        // door packages likewise, or the hold over the unlock screen would be justified by nothing.
        val budgeted = AppTargets.budgetedPackages(topmost, active) +
            (if (surfaceTarget != null) setOf(InstagramSurface.PACKAGE) else emptySet()) +
            (if (folderTarget) folderPackages else emptySet())
        omnibox?.let { lastOmniboxRead[displayId] = it }
        return DisplayScan(
            Foreground(
                targets,
                instagramRoots.isNotEmpty(),
                browserVisible,
                webBlock,
                webHost,
                browserPkg,
                budgeted,
                probe.read(),
                tabProbe.read(),
            ),
            topPackage = onScreenPackages.firstOrNull(),
        )
    }

    /**
     * The visible windows **per logical display**, or an empty map if the system refuses them (never
     * throw out of a scan).
     *
     * Needs **no** new `accessibility_service_config.xml` flag: `getWindowsOnAllDisplays()`'s
     * requirements are character-for-character `getWindows()`' — `canRetrieveWindowContent` plus
     * `flagRetrieveInteractiveWindows` — and both are already declared. Worth saying out loud, because
     * silently-failing declared config is this project's recurring theme.
     *
     * It also costs nothing extra: `getWindows()` is literally `getWindowsOnAllDisplays().get(0)`, one
     * binder call served from the same accessibility cache. Only the node walking that follows scales
     * with the number of displays.
     *
     * ⚠️ **INVARIANT: display 0's list is never worse than it is today.** That a one-display device
     * returns a single entry keyed 0 is inference from AOSP, not something measured on this phone, so it
     * is enforced here as a rule rather than assumed elsewhere: if the all-displays read comes back
     * empty, or without key 0, key 0 is refilled from the legacy call that has always worked.
     */
    private fun windowsByDisplay(): Map<Int, List<AccessibilityWindowInfo>> {
        val out = LinkedHashMap<Int, List<AccessibilityWindowInfo>>(2)
        if (multiDisplay) {
            runCatching { windowsOnAllDisplays }.getOrNull()?.let { sparse ->
                for (i in 0 until sparse.size()) out[sparse.keyAt(i)] = sparse.valueAt(i).orEmpty()
            }
        }
        lastAllDisplaysApi = out.isNotEmpty()
        if (DisplayCensus.mustBackfillDefault(out.keys)) {
            out[DisplayCensus.DEFAULT_DISPLAY] = runCatching { windows }.getOrNull().orEmpty()
        }
        return out
    }

    /**
     * The display holding the active window — where an injected HOME key will land.
     *
     * `AccessibilityWindowInfo.isActive` is API 21, so no guard is needed; on a single-display device
     * this is 0 or null and [DisplayCoverage.homeFallback]'s third clause coincides with its second.
     */
    private fun activeDisplayId(byDisplay: Map<Int, List<AccessibilityWindowInfo>>): Int? =
        byDisplay.entries.firstOrNull { (_, windows) ->
            windows.any { runCatching { it.isActive }.getOrDefault(false) }
        }?.key

    /**
     * What `DisplayManager` lists for this uid. Another app's private virtual display — a screen
     * recorder's, a cast's — is never returned, which is one of the three independent layers that keep
     * us off screens we have no business covering.
     *
     * Feeds [DisplayHolds.retain] (unioned with the window-map keys) and the census's `dm=` field.
     * **Never a policy input:** coverage follows the window map, never enumeration.
     */
    private fun enumeratedDisplayIds(): Set<Int> =
        runCatching { displayManager.displays.map { it.displayId }.toSet() }.getOrDefault(emptySet())

    /**
     * Why a decision came out the way it did, on QA builds only, logged once per distinct state so
     * logcat stays readable. This is the instrument Gate B needed: `adb logcat -s AppBlockFg` answers
     * "was Instagram enumerated / did the reel signal appear / what target resolved" in one line.
     *
     * Gated on FAST_CAPS as well as DEBUG on purpose: `debugFast` is built non-debuggable (so `run-as`
     * can't reach its prefs), which makes BuildConfig.DEBUG false — and debugFast is precisely the
     * build the phone gates are run on. The signed release logs nothing.
     */
    private fun diagnose(raw: Map<Int, Foreground>, effective: Map<Int, Foreground>) {
        if (!BuildConfig.DEBUG && !BuildConfig.FAST_CAPS) return
        // The main line is DISPLAY 0's, character-for-character what it has always been. Other displays
        // are appended by DisplayCensus.blocks(), which returns the empty string when there is only one
        // — so on a phone with no monitor this line does not change at all, and every existing log note
        // and grep in the repo stays valid.
        val default = DisplayCensus.DEFAULT_DISPLAY
        val rawRead = raw[default]
        val effectiveRead = effective[default]
        val windowCount = lastCensus.firstOrNull { it.id == default }?.windowCount ?: 0
        val targets = rawRead?.targets.orEmpty()
        val instagramVisible = rawRead?.instagramVisible == true
        val signals = if (instagramVisible) lastSignals else null
        val target = rawRead?.target
        val effectiveTarget = effectiveRead?.target
        val browserPkg = rawRead?.webPkg
        val omnibox = lastOmniboxRead[default]
        val webBlock = rawRead?.webBlock
        val effectiveWeb = effectiveRead?.webBlock
        // Report the hold for *either* kind of block. Comparing only targets hid it entirely for
        // websites (both sides are null there), so Gate D's log showed HELD zero times while the hold
        // was in fact doing its job — an instrument that lies about the thing it exists to measure.
        val held = when {
            effectiveTarget != target -> " HELD=$effectiveTarget"
            effectiveWeb != webBlock -> " HELD=$effectiveWeb"
            else -> ""
        }
        // Browser half, for Gate D. addr distinguishes every way website blocking can fail: browser
        // not recognised at all, address bar being typed in, not found yet, proven unreadable, or read
        // fine but not matched.
        //
        // Host only, never the full URL. The whole point of the omnibox read is that it sees every
        // page you visit, and debugFast is the build that runs on the real phone during real browsing
        // — so logging paths and query strings would put your actual browsing history in logcat, where
        // any app holding READ_LOGS could take it. The host is the only part the matcher uses anyway,
        // so nothing diagnostic is lost.
        val addr = when (omnibox) {
            null -> "NONE"
            is BrowserTargets.Omnibox.Url -> DomainMatcher.host(omnibox.value) ?: "UNPARSED"
            else -> omnibox.toString().substringAfterLast('$')
        }
        val web = if (browserPkg == null) "" else
            " browser=${browserPkg.substringAfterLast('.')} addr=$addr web=$webBlock"
        // `targets=` replaced the old `pkgTarget=` (2026-08-30). The single value could not show the
        // defect it was most needed for: a second budgeted app on screen being dropped. The winner is
        // still printed separately as `target=`, so nothing is lost and the list is what shows a miss.
        val line = "windows=$windowCount targets=$targets ig=$instagramVisible " +
            "igWindows=$lastIgWindowCount igNodes=$lastIgNodeCount " +
            "igSignals=${signals?.map { it.substringAfterLast('/') }} " +
            "target=$target overlay=${default in overlays.covered()}$held$web" +
            (if (lastOpaqueWindows.isEmpty()) "" else " opaque=$lastOpaqueWindows") +
            DisplayCensus.blocks(censusNow())
        if (line == lastDiagLine) return
        lastDiagLine = line
        android.util.Log.d(DIAG_TAG, line)
    }

    /**
     * [lastCensus] with the two facts that are only known *after* the fold and the reconcile — whether a
     * hold is sustaining that display, and whether our overlay is actually on it.
     */
    private fun censusNow(): List<DisplayCensus.Display> {
        val covered = overlays.covered()
        val failed = overlays.failed()
        return lastCensus.map { display ->
            display.copy(
                held = holds.isArmed(display.id),
                overlay = when {
                    display.id in covered -> DisplayCensus.Overlay.UP
                    display.id in failed -> DisplayCensus.Overlay.FAILED
                    else -> DisplayCensus.Overlay.NONE
                },
            )
        }
    }

    /**
     * The per-display census, on its own tag so `-s AppBlockDsp` isolates it from the per-frame
     * foreground chatter. Emitted from every scan **and** from every [DisplayManager.DisplayListener]
     * callback, so plugging a monitor in produces a line even when nothing is blocked. Deduplicated per
     * distinct state and gated exactly like [diagnose] — the signed release logs nothing.
     *
     * `untracked=[…]` is the load-bearing field: what `DisplayManager` listed that accessibility gave no
     * window list for. It answers the one question this change cannot answer from source.
     */
    private fun diagnoseDisplays() {
        if (!BuildConfig.DEBUG && !BuildConfig.FAST_CAPS) return
        val census = censusNow()
        val settling = displayArrivals.observe(
            census.filter { it.enumerated }.map { it.id }.toSet(),
            SystemClock.uptimeMillis(),
        )
        val line = DisplayCensus.line(
            displays = census,
            allDisplaysApi = lastAllDisplaysApi,
            cover = lastCover,
            covered = overlays.covered(),
            holds = holds.describe(),
            crossCheck = crossCheckAnnotation(),
            dexDisplays = dexAnnotation(),
            settling = settling,
        )
        if (settling.isNotEmpty()) {
            handler.removeCallbacks(settleRecheck)
            handler.postDelayed(settleRecheck, DisplayCensus.SETTLE_MS)
        }
        if (line == lastDspDiagLine) return
        lastDspDiagLine = line
        android.util.Log.d(DSP_TAG, line)
    }

    /**
     * Each window's own `getDisplayId()` cross-checked against the map key it arrived under.
     * `MISMATCH` means the two authorities disagree, and the key is the one to trust.
     *
     * `AccessibilityWindowInfo.getDisplayId()` is API 30 and the check is written explicitly rather than
     * left to an enclosing branch. Diagnostics only — never a scan input.
     */
    private fun crossCheckAnnotation(): String? {
        if (Build.VERSION.SDK_INT < MULTI_DISPLAY_SDK) return null
        return runCatching {
            val byDisplay = windowsByDisplay()
            val agree = byDisplay.all { (id, windows) ->
                windows.all { runCatching { it.displayId }.getOrDefault(id) == id }
            }
            if (agree) "ok" else "MISMATCH"
        }.getOrNull()
    }

    /**
     * Whether a display appears in Samsung's DESKTOP display category.
     *
     * ⚠️ **Annotation only, never a mechanism.** Depending on an OEM category string to decide anything
     * would be a fail-open dependency of exactly the kind the threat model forbids — one rename and the
     * blocker goes quiet. Coverage follows the window map, always.
     */
    private fun dexAnnotation(): List<Int>? = runCatching {
        displayManager.getDisplays(DEX_DISPLAY_CATEGORY).map { it.displayId }.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Depth-first collect only the Instagram resource-ids the surface rule cares about
     * ([InstagramSurface.SIGNAL_IDS]), capped at [IG_NODE_BUDGET] nodes and short-circuiting once every
     * signal is seen — so a large Instagram tree can't stall the service.
     *
     * **One set per window, kept apart on purpose.** Instagram can own more than one window at a time
     * (a reel's long-press menu is an anchored `PopupWindow` of the same package), and which window a
     * signal came from is load-bearing: [InstagramSurface.targetForWindows] exempts a reel only when
     * the DM sender field shares a window with the pager. Flattening here would throw that away.
     */
    private fun collectInstagramSignals(
        roots: List<AccessibilityNodeInfo>,
        probe: ExploreProbe,
        tabProbe: ReelsTabProbe,
    ): List<Set<String>> {
        // Accumulated across displays within one pass, and reset at the start of scanDisplays() — this
        // is now called once per display, so clobbering would report only the last one.
        lastIgWindowCount += roots.size
        if (roots.isEmpty()) return emptyList()
        // One budget per DISPLAY, shared by that display's windows, so N windows can't cost N × the
        // walk. A reel's popup menu is ~28 nodes against a 1_200 budget, so in the case this fix exists
        // for the second walk is nearly free. `igWindows` in the diagnostic line is what would show a
        // future Instagram spending the budget before the player is reached.
        //
        // Per display rather than per pass, deliberately: a shared budget's failure mode is starvation,
        // and a starved walk reads as "free surface" — the fail-open direction. Worst case doubles to
        // 2 × 1_200 against a measured real cost of 99 + 28 nodes for the case this exists for.
        var budget = IG_NODE_BUDGET
        var walked = 0
        val perWindow = ArrayList<Set<String>>(roots.size)
        for (root in roots) {
            val found = HashSet<String>(SIGNAL_COUNT)
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty() && budget-- > 0) {
                val node = stack.removeLast()
                walked++
                probe.note(node)
                tabProbe.note(node)
                idOf(node)?.let { id ->
                    // An unreadable visibility counts as visible: a read that throws must not become
                    // a free reel (fail closed).
                    if (id in InstagramSurface.SIGNAL_IDS &&
                        InstagramSurface.counts(id, runCatching { node.isVisibleToUser }.getOrDefault(true))
                    ) {
                        found.add(id)
                    }
                }
                if (found.size == SIGNAL_COUNT) break   // seen everything the rule needs
                stack.addAll(childrenOf(node))
            }
            perWindow.add(found)
        }
        lastIgNodeCount += walked
        return perWindow
    }

    /**
     * Record which of Instagram's ids were really seen, which is what re-confirms [SignalCanary]
     * against the installed Instagram version.
     *
     * Judged on the **union** across windows, unlike every rule in [InstagramSurface]: a sighting is a
     * sighting wherever it came from, and the per-window discipline exists to stop one window's signal
     * *exempting* something in another — a concern this has no counterpart to.
     *
     * Only [InstagramSurface.WITNESSED_IDS] are confirmed, and which ids those are is decided there,
     * with the reasoning. Throttled hard and per id: the scan runs a couple of times a second while
     * Instagram is open and each confirmation is a PackageManager lookup plus a prefs write, whereas
     * one sighting an hour carries exactly the same information.
     */
    private fun noteSignals(seen: Set<String>) {
        val now = SystemClock.elapsedRealtime()
        for (id in InstagramSurface.WITNESSED_IDS) {
            if (id !in seen) continue
            val last = lastSignalConfirmElapsedMs[id]
            if (last != null && now - last < SIGNAL_CONFIRM_THROTTLE_MS) continue
            lastSignalConfirmElapsedMs[id] = now
            runCatching { witnessStore.confirm(id, clock.wallClockMs()) }
        }
    }

    /**
     * What the Instagram walk saw of the Explore page, across that display's Instagram windows. Rides
     * the same walk as the signals, so the wall costs no second walk of the tree.
     */
    private inner class ExploreProbe {
        private var tabSeen = false
        private var tabSelected = false
        private var tabTop: Int? = null
        private var barVisible = false
        private var barBottom: Int? = null
        private var gridVisible = false
        private var typing = false

        fun note(node: AccessibilityNodeInfo) {
            runCatching {
                if (node.isEditable && node.isFocused) typing = true
                when (val id = idOf(node)) {
                    InstagramSurface.SEARCH_TAB -> {
                        tabSeen = true
                        tabSelected = node.isSelected
                        tabTop = boundsOf(node).top
                    }
                    InstagramSurface.EXPLORE_ACTION_BAR -> if (node.isVisibleToUser) {
                        barVisible = true
                        barBottom = boundsOf(node).bottom
                    }
                    else -> if (id in InstagramSurface.GRID_ITEM_IDS && node.isVisibleToUser) gridVisible = true
                }
            }
        }

        /** Null without the tab bar: nothing was seen that could say which page Instagram is on. */
        fun read(): ExploreWall.Read? =
            if (tabSeen) ExploreWall.Read(tabSelected, tabTop, barVisible, barBottom, gridVisible, typing)
            else null

        private fun boundsOf(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }
    }

    /**
     * What the Instagram walk saw of the tab bar, for [ReelsTabCover]. Rides the same walk as the signals.
     *
     * The Reels tab's bounds are taken whether or not it reads as visible, because the tile over it may
     * make it read as not visible; the other tabs and the bottom sheet count only when visible.
     */
    private inner class ReelsTabProbe {
        private var reelsTab: ReelsTabCover.Box? = null
        private var reelsTabSelected = false
        private var visibleTab: ReelsTabCover.Box? = null
        private var sheet: ReelsTabCover.Box? = null

        fun note(node: AccessibilityNodeInfo) {
            runCatching {
                when (idOf(node)) {
                    InstagramSurface.CLIPS_TAB -> {
                        reelsTab = boxOf(node)
                        reelsTabSelected = node.isSelected
                    }
                    InstagramSurface.BOTTOM_SHEET -> if (node.isVisibleToUser) sheet = boxOf(node)
                    in InstagramSurface.OTHER_TAB_IDS ->
                        if (visibleTab == null && node.isVisibleToUser) visibleTab = boxOf(node)
                }
            }
        }

        /** Null when neither the Reels tab nor any visible tab was seen: nothing says the bar is there. */
        fun read(): ReelsTabCover.Read? =
            if (reelsTab != null || visibleTab != null) {
                ReelsTabCover.Read(reelsTab, reelsTabSelected, visibleTab, sheet)
            } else {
                null
            }

        private fun boxOf(node: AccessibilityNodeInfo): ReelsTabCover.Box {
            val r = Rect().also { node.getBoundsInScreen(it) }
            return ReelsTabCover.Box(r.left, r.top, r.right, r.bottom)
        }
    }

    /** [node]'s resource-id, or null if the node died under us mid-walk. */
    private fun idOf(node: AccessibilityNodeInfo): String? =
        runCatching { node.viewIdResourceName }.getOrNull()

    /**
     * [node]'s children, tolerating a tree that changes during the walk: a recycled node throws from
     * `childCount`/`getChild`, and losing one subtree is far better than losing the whole scan.
     */
    private fun childrenOf(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val count = runCatching { node.childCount }.getOrDefault(0)
        if (count <= 0) return emptyList()
        val children = ArrayList<AccessibilityNodeInfo>(count)
        for (i in 0 until count) {
            runCatching { node.getChild(i) }.getOrNull()?.let { children.add(it) }
        }
        return children
    }

    /**
     * What an allowlisted browser's address bar ([BrowserTargets.urlBarId]) is showing, or null when
     * the node isn't in the tree at all. Bounded DFS — the url_bar sits near the top of the tree.
     *
     * Null and [BrowserTargets.Omnibox.Editing] are deliberately different answers: "there is no
     * address bar here" and "the address bar is showing nothing committed" look identical to the old
     * nullable-String return, and only [omniboxFor] can tell them apart into allow and block.
     */
    private fun omniboxIn(root: AccessibilityNodeInfo, pkg: String): BrowserTargets.Omnibox? {
        val id = BrowserTargets.urlBarId(pkg)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var budget = URL_NODE_BUDGET
        while (stack.isNotEmpty() && budget-- > 0) {
            val node = stack.removeLast()
            if (idOf(node) == id) {
                // Only a committed URL counts - not mid-typing autocomplete, not the empty-field hint.
                // See BrowserTargets.committedUrl; both failures were seen live at Gate D.
                val url = runCatching {
                    BrowserTargets.committedUrl(
                        text = node.text?.toString(),
                        focused = node.isFocused,
                        showingHintText = node.isShowingHintText,
                    )
                }.getOrNull()
                return if (url != null) BrowserTargets.Omnibox.Url(url) else BrowserTargets.Omnibox.Editing
            }
            stack.addAll(childrenOf(node))
        }
        return null
    }

    /**
     * The raw read plus the timing that resolves a missing address bar into "not yet" or "not ever" —
     * see [AddressWatch], which owns that judgement and the state behind it. All this side contributes
     * is the tree read and the clock, neither of which can leave the service.
     */
    private fun omniboxFor(root: AccessibilityNodeInfo, pkg: String): BrowserTargets.Omnibox {
        // Clock read before the walk, so the walk's own cost never counts against the grace.
        val now = SystemClock.elapsedRealtime()
        val resolved = addressWatch.observe(omniboxIn(root, pkg), pkg, now)
        if (resolved is BrowserTargets.Omnibox.Url) noteOmniboxRead(pkg, now)
        return resolved
    }

    /**
     * Record that this browser's address bar really was readable, which is what re-confirms its id for
     * the installed version (see [OmniboxWitnessStore]). Throttled per package, because a committed URL
     * reads on every pass while a browser is on screen and each confirm is a prefs write plus a
     * PackageManager hit — but never throttled the *first* time in a service lifetime, since that is
     * the write that clears a stale canary.
     */
    private fun noteOmniboxRead(pkg: String, nowMs: Long) {
        val last = lastOmniboxConfirmElapsedMs[pkg]
        if (last != null && nowMs - last < OMNIBOX_CONFIRM_THROTTLE_MS) return
        lastOmniboxConfirmElapsedMs[pkg] = nowMs
        runCatching { omniboxWitnessStore.confirm(pkg, clock.wallClockMs()) }
    }

    /**
     * Whether an absent address bar in [pkg] is still innocent on the strength of the durable,
     * version-keyed vouch — the fix for the scrolled-tab false block (B-7, 2026-08-03).
     *
     * Cached per package for [OMNIBOX_HEALTH_TTL_MS]: this is asked on every pass while a browser is
     * visible, and answering it costs a prefs read and a PackageManager lookup. Staleness is harmless
     * in both directions — the window is a minute, and the underlying fact only changes when a browser
     * is updated.
     *
     * Fails **open** if anything goes wrong, including being asked before [onServiceConnected] has
     * wired the store. An exception here would otherwise mean "no vouch", i.e. the block this whole
     * change exists to stop, fired because a prefs read threw.
     */
    private fun omniboxIdsVouched(pkg: String): Boolean = runCatching {
        val now = SystemClock.elapsedRealtime()
        val cached = omniboxVouchCache[pkg]
        if (cached != null && now - cached.second < OMNIBOX_HEALTH_TTL_MS) return@runCatching cached.first
        val vouched = OmniboxWitnessStore.vouches(
            omniboxWitnessStore.refresh(pkg, clock.wallClockMs()),
        )
        omniboxVouchCache[pkg] = vouched to now
        vouched
    }.getOrDefault(true)

    /**
     * Installed browsers = packages handling a wildcard http VIEW+BROWSABLE intent, cached for
     * [BROWSER_CACHE_TTL_MS] so a freshly-installed browser is noticed within the minute without a
     * per-tick query. The `.invalid` probe host matches only true wildcard browsers, not apps with
     * specific http deep links. Needs the <queries> block in the manifest (Android 11+ visibility).
     */
    private fun browserPackages(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (browserCache.isEmpty() || now - browserCacheAtMs > BROWSER_CACHE_TTL_MS) {
            browserCache = runCatching {
                val probe = Intent(Intent.ACTION_VIEW, Uri.parse("http://appblock.invalid"))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                packageManager.queryIntentActivities(probe, PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.packageName }
                    .toSet()
            }.getOrDefault(browserCache)
            browserCacheAtMs = now
        }
        return browserCache
    }

    /**
     * Apply the decision to **every display**: work out which ones must be covered and why, build each
     * one's block screen, reconcile the overlays, and kick Home when the coverage could not be achieved.
     *
     * A website/browser block takes precedence over a target block — a browser is never itself a
     * budgeted target, so the two don't really collide, but web-first is the clear rule, and it is now
     * applied **per display** because the phone can be blocked for one reason while the monitor is
     * blocked for the other.
     *
     * **Single display:** [DisplayCoverage.causes] yields at most `{0 → WEB|TARGET}` by that same
     * web-first precedence, producing the same message, and [DisplayCoverage.homeFallback] reduces to
     * `covered.isEmpty()` — i.e. exactly today's `if (!showOverlay(...)) performGlobalAction(HOME)`.
     */
    private fun applyDecision(decision: Decision, effective: Map<Int, Foreground>) {
        val cover = DisplayCoverage.causes(
            webBlocked = effective.filterValues { it.webBlock != null }.keys,
            targetsOn = effective.filterValues { it.targets.isNotEmpty() }.keys,
            engineBlocking = decision.access == Access.BLOCK && decision.target != null,
        )
        val want = cover.mapNotNull { (displayId, cause) ->
            contentFor(cause, decision, effective[displayId])?.let { displayId to it }
        }.toMap()
        // What we actually asked for, not what `causes` proposed: a display whose content could not be
        // built is never going to be covered, and recording it here would pin `sat=false` forever.
        lastCover = want.keys
        val covered = overlays.reconcile(want)
        if (DisplayCoverage.homeFallback(want.keys, covered, lastActiveDisplayId)) {
            // Overlay permission revoked or addView failed: blocking must not silently vanish.
            // Home, not the browser-steering exit - this fires every tick, and re-issuing a
            // navigation intent at 5s intervals would be its own kind of loop.
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    /**
     * What one display's block screen says, and where its Close button steers.
     *
     * The three branches are the ones [applyDecision] used to hold inline, unchanged apart from reading
     * the web half from **that display's own** read rather than from a single service-wide value.
     */
    private fun contentFor(
        cause: DisplayCoverage.Cause,
        decision: Decision,
        read: Foreground?,
    ): DisplayOverlays.Content<FactRows>? = when (cause) {
        DisplayCoverage.Cause.WEB -> {
            val webBlock = read?.webBlock
            if (webBlock == null) null else DisplayOverlays.Content(
                message = webMessage(webBlock, read.webHost),
                key = "w:$webBlock:${read.webHost ?: ""}",
                facts = render(BlockFacts.forWeb(webBlock)),
                // Only a blocked *site* steers the browser; a non-allowlisted browser is an app block.
                exitBrowserPkg =
                    if (webBlock == BrowserPolicy.WebBlock.BLOCKED_SITE) read.webPkg else null,
            )
        }
        DisplayCoverage.Cause.TARGET -> {
            val target = decision.target
            if (target == null) null else DisplayOverlays.Content(
                message = blockMessage(target, decision.reason),
                key = "t:$target:${decision.reason}",
                facts = render(
                    ruleFor(target).let { rule ->
                        BlockFacts.forTarget(
                            reason = decision.reason,
                            schedule = rule?.schedule,
                            alwaysBlocked = target in AppTargets.alwaysBlockedTargets,
                            now = clock.nowLocal(),
                            exceptionWaitMs = ActiveRules.exceptionWaitMs,
                            holiday = rule?.holiday,
                            calendar = ActiveRules.holidays,
                        )
                    },
                ),
                exitBrowserPkg = null,
            )
        }
    }

    /**
     * Leave whatever was blocked, when the user taps the overlay's Close.
     *
     * An app block means "leave this app" → Home. A blocked *site* means "leave this page", and getting
     * that right took two attempts on hardware (Gate D, 2026-07-24):
     *  - **Home is wrong.** It leaves the blocked page loaded in the tab, so the next Chrome launch
     *    restores it and blocks instantly. With the overlay taking every touch, the user can't navigate
     *    off it either — a lock-out loop, not a block. On a daily driver behind the 72-h removal gate,
     *    that's the browser bricked for three days.
     *  - **Back is also wrong**, and fails *worse*, because redirects live in the history. Measured:
     *    `old.reddit.com/r/all` → server redirects to `/r/all/`. Back returns to `/r/all`, which
     *    immediately bounces forward to `/r/all/` — blocked again, ~700ms per cycle, indefinitely. Any
     *    `http→https` or bare→`www` redirect reproduces this, so it would have been constant.
     *
     * So steer the browser to [NEUTRAL_URL] instead. It's a destination no redirect can bounce off,
     * it needs no network and no third-party page, and it leaves the tab in a state that won't
     * re-block on the next launch. Falls back to Home if the browser refuses the intent.
     *
     * ⚠️ **Where to steer is read before the overlay comes down.** [DisplayOverlays.hideOn] drops the
     * attachment record, and the steering lives in that record. Close used to hide first and ask second,
     * so from the multi-display change (0.7.0) until 0.11.0 `contentOn` always answered null and a blocked
     * site's Close went Home — the lock-out loop above, back through a reordering.
     *
     * The overlay comes down **before** the steer, as it always has: behind an opaque overlay the
     * browser's tree is pruned, so the occlusion hold would keep a steered tab covered for as long as the
     * browser stayed in front. Only the user leaving the browser releases that hold, and a steer alone
     * never does. (The automatic exit can leave it up, because it always follows with Home — see
     * [autoExitOverlay].)
     */
    private fun exitOverlay(displayId: Int) {
        val pkg = overlays.contentOn(displayId)?.exitBrowserPkg
        // Per display, never global: tearing down every overlay on one Close would hand back a
        // repeatable free window on the other display.
        overlays.hideOn(displayId)
        if (pkg != null && navigateToNeutral(pkg, displayId)) return
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * The automatic exit: send [displayId] Home **with its block screen still up**, then show why.
     *
     * Leaving the overlay up is the point. Home behind the overlay is the same as the user pressing Home
     * on it, the path Gate F measured releasing 5/5: the launcher's window event is a package the hold
     * is not about, so the next pass drops the overlay. Taking it down first, as Close does, would show
     * the blocked app, tappable, for the length of the Home animation.
     *
     * A blocked site is steered to [NEUTRAL_URL] **and then** sent Home. The steer still matters (Home
     * alone leaves the blocked page in the tab, which re-blocks on the next launch), and the Home is what
     * releases the hold, which a steer alone never does — the reason Close has to hide first and this
     * does not. If the browser comes back in front of the launcher anyway, the block screen is still up
     * over a blank tab and [AutoExit]'s retry sends it Home again.
     *
     * Home is aimed: an exit with no tap carries no input focus to [displayId], so a display that is not
     * the active one gets a HOME intent of its own ([AutoExit.globalHomeLands]).
     *
     * [showCard] is false on a retry: the block screen is still up and already says why.
     */
    private fun autoExitOverlay(displayId: Int, showCard: Boolean) {
        val content = overlays.contentOn(displayId) ?: return
        content.exitBrowserPkg?.let { navigateToNeutral(it, displayId) }
        val global = AutoExit.globalHomeLands(displayId, lastActiveDisplayId)
        if (global) performGlobalAction(GLOBAL_ACTION_HOME) else launchHomeOn(displayId)
        if (showCard) showReasonCard(displayId, content)
        if (BuildConfig.DEBUG || BuildConfig.FAST_CAPS) {
            android.util.Log.d(
                EXIT_TAG,
                "exit d=$displayId key=${content.key} steer=${content.exitBrowserPkg} " +
                    "home=${if (global) "global" else "aimed"} active=$lastActiveDisplayId",
            )
        }
    }

    /**
     * Note each newly covered display, forget the uncovered ones, and wake for the next exit due.
     *
     * Called at the end of every [pump], which is the only place coverage changes on purpose; Close and a
     * platform detach change it too, and [runAutoExits] reads that from [DisplayOverlays.covered] rather
     * than trusting the last pass.
     */
    private fun scheduleAutoExits(nowMs: Long) {
        autoExit.observe(overlays.covered(), nowMs)
        handler.removeCallbacks(autoExitRunnable)
        autoExit.delayUntilNext(nowMs)?.let { handler.postDelayed(autoExitRunnable, it) }
    }

    /**
     * Send Home every display whose block screen is due: each new one once it has settled, and any still
     * up [AutoExit.DEFAULT_RETRY_MS] after its last exit.
     *
     * Coverage is re-read first, so a block screen that came down since that pass is
     * never exited a second time.
     */
    private fun runAutoExits() {
        val now = SystemClock.elapsedRealtime()
        autoExit.observe(overlays.covered(), now)
        for (id in autoExit.due(now)) {
            val retry = autoExit.hasExited(id)
            autoExit.fired(id, now)
            autoExitOverlay(id, showCard = !retry)
        }
        scheduleAutoExits(now)
    }

    /** The Explore wall's window: what added it, and the edges it was last laid out with. */
    private class ExploreWallView(
        val displayId: Int,
        val windowManager: WindowManager,
        val view: View,
        var top: Int,
        var bottom: Int,
    )

    /**
     * Put the wall over Instagram's Explore grid while the Reels + Explore pool is spent, and keep it in
     * step with what is on screen. [ExploreWall] decides; this only draws it.
     *
     * It gives way to anything stronger: with a block screen up anywhere, or Instagram gone, it comes
     * down at once rather than after the release grace. The wall shows on one display, the first with
     * the grid on it, because it is a nudge and not a block, and a second wall on DeX is not worth a map.
     *
     * The status is read only on the Explore tab or with the wall up, so the feed costs nothing here.
     */
    private fun updateExploreWall(reads: Map<Int, Foreground>, nowMs: Long) {
        val displayId = DisplayCensus.order(reads.keys).firstOrNull { reads[it]?.exploreRead != null }
        val read = displayId?.let { reads[it]?.exploreRead }
        val blockUp = lastCover.isNotEmpty()
        val instagramGone = reads.values.none { it.instagramVisible }
        val mayStand = !blockUp && !instagramGone &&
            (exploreWall.up || read?.searchTabSelected == true) && reelsExploreClosed()
        if (!mayStand) exploreWall.reset()
        val panel = if (mayStand) exploreWall.observe(read, nowMs) else null
        diagnoseExploreWall(panel, read)
        renderExploreWall(displayId, panel)
        handler.removeCallbacks(exploreWallRunnable)
        exploreWall.delayUntilNext(nowMs)?.let { handler.postDelayed(exploreWallRunnable, it) }
    }

    /** Whether the Reels + Explore pool is closed right now, exceptions and tampering included. */
    private fun reelsExploreClosed(): Boolean =
        coordinator.snapshot().any { it.target == Target.INSTAGRAM_REELS_EXPLORE && it.access == Access.BLOCK }

    private fun renderExploreWall(displayId: Int?, panel: ExploreWall.Panel?) {
        val (top, bottom) = panel ?: return hideExploreWall()
        val target = displayId ?: exploreWallView?.displayId ?: return
        if (exploreWallView?.displayId != target) hideExploreWall()
        val wall = exploreWallView ?: showExploreWall(target, top, bottom) ?: return
        if (wall.top == top && wall.bottom == bottom) return
        runCatching {
            wall.windowManager.updateViewLayout(wall.view, exploreWallParams(top, bottom))
            wall.top = top
            wall.bottom = bottom
        }
    }

    private fun showExploreWall(displayId: Int, top: Int, bottom: Int): ExploreWallView? {
        val wm =
            (if (displayId == DisplayCensus.DEFAULT_DISPLAY) windowManager else secondaryWindowManager(displayId))
                ?: return null
        val view = inflateOn(displayId, R.layout.overlay_explore_wall) ?: return null
        // A window taken down underneath us is put back by the next pass, like a block screen is.
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (exploreWallView?.view === v) exploreWallView = null
            }
        })
        if (!runCatching { wm.addView(view, exploreWallParams(top, bottom)) }.isSuccess) return null
        return ExploreWallView(displayId, wm, view, top, bottom).also { exploreWallView = it }
    }

    private fun hideExploreWall() {
        exploreWallView?.let { wall ->
            exploreWallView = null
            runCatching { wall.windowManager.removeView(wall.view) }
        }
    }

    /**
     * The wall's window, placed in the same screen coordinates the accessibility bounds are in.
     *
     *  - **Not focusable, not touch-modal.** The keyboard and Back belong to Instagram, and a touch off
     *    the panel reaches the search bar and the tabs. [overlayParams] is the opposite on purpose,
     *    because that one is a barrier and this one has a door.
     *  - **`fitInsetsTypes = 0`.** The default would push the window clear of the status bar and put
     *    every edge ~100 px off the bar it is meant to meet.
     */
    private fun exploreWallParams(top: Int, bottom: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        bottom - top,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.OPAQUE,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        y = top
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * The wall's reads, on QA builds only, once per distinct state. Written for the first test on the
     * phone: `adb logcat -s AppBlockWall` on the search page is what shows whether [ExploreWall]'s
     * `typing` and `bar` signals tell it from the grid.
     */
    private fun diagnoseExploreWall(panel: ExploreWall.Panel?, read: ExploreWall.Read?) {
        if (!BuildConfig.DEBUG && !BuildConfig.FAST_CAPS) return
        if (panel == null && read?.searchTabSelected != true) return
        val line = "panel=$panel read=$read"
        if (line == lastWallDiagLine) return
        lastWallDiagLine = line
        android.util.Log.d(WALL_TAG, line)
    }

    /** The Reels-tab tile's window: what added it, and the rectangle it was last laid out with. */
    private class ReelsTabView(
        val displayId: Int,
        val windowManager: WindowManager,
        val view: View,
        var box: ReelsTabCover.Box,
    )

    /**
     * Cover Instagram's Reels tab while the Reels + Explore pool is closed. [ReelsTabCover] decides; this
     * only draws it. Gives way at once to a block screen or to Instagram leaving, like the Explore wall,
     * and shows on one display: the first with Instagram's tab bar on it.
     */
    private fun updateReelsTabCover(reads: Map<Int, Foreground>, nowMs: Long) {
        val displayId = DisplayCensus.order(reads.keys).firstOrNull { reads[it]?.reelsTabRead != null }
        val read = displayId?.let { reads[it]?.reelsTabRead }
        val blockUp = lastCover.isNotEmpty()
        val instagramGone = reads.values.none { it.instagramVisible }
        val mayStand = !blockUp && !instagramGone && reelsExploreClosed()
        if (!mayStand) reelsTabCover.reset()
        val tile = if (mayStand) reelsTabCover.observe(read, nowMs) else null
        diagnoseReelsTab(tile, read, mayStand)
        renderReelsTab(displayId, tile)
        handler.removeCallbacks(reelsTabRunnable)
        reelsTabCover.delayUntilNext(nowMs)?.let { handler.postDelayed(reelsTabRunnable, it) }
    }

    private fun renderReelsTab(displayId: Int?, tile: ReelsTabCover.Box?) {
        tile ?: return hideReelsTab()
        val target = displayId ?: reelsTabView?.displayId ?: return
        if (reelsTabView?.displayId != target) hideReelsTab()
        val shown = reelsTabView ?: showReelsTab(target, tile) ?: return
        if (shown.box == tile) return
        runCatching {
            shown.windowManager.updateViewLayout(shown.view, reelsTabParams(tile))
            shown.box = tile
        }
    }

    private fun showReelsTab(displayId: Int, tile: ReelsTabCover.Box): ReelsTabView? {
        val wm =
            (if (displayId == DisplayCensus.DEFAULT_DISPLAY) windowManager else secondaryWindowManager(displayId))
                ?: return null
        val view = inflateOn(displayId, R.layout.overlay_reels_tab) ?: return null
        // A window taken down underneath us is put back by the next pass, like the Explore wall.
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (reelsTabView?.view === v) reelsTabView = null
            }
        })
        if (!runCatching { wm.addView(view, reelsTabParams(tile)) }.isSuccess) return null
        return ReelsTabView(displayId, wm, view, tile).also { reelsTabView = it }
    }

    private fun hideReelsTab() {
        reelsTabView?.let { shown ->
            reelsTabView = null
            runCatching { shown.windowManager.removeView(shown.view) }
        }
    }

    /**
     * The tile's window: exactly the Reels tab's rectangle, in the same screen coordinates the
     * accessibility bounds are in. Same flags as [exploreWallParams] for the same reasons: a touch on the
     * tile stops there, a touch anywhere else is Instagram's, and the keyboard and Back are never ours.
     */
    private fun reelsTabParams(tile: ReelsTabCover.Box) = WindowManager.LayoutParams(
        tile.right - tile.left,
        tile.bottom - tile.top,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.OPAQUE,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = tile.left
        y = tile.top
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * The tile's reads, on QA builds only, once per distinct state. `adb logcat -s AppBlockTab` is what
     * shows, on the first phone test, whether the Reels tab drops out of the tree under the tile and
     * which pages keep the bar in the tree while hiding it.
     */
    private fun diagnoseReelsTab(tile: ReelsTabCover.Box?, read: ReelsTabCover.Read?, mayStand: Boolean) {
        if (!BuildConfig.DEBUG && !BuildConfig.FAST_CAPS) return
        if (!mayStand && tile == null) return
        val line = "tile=$tile read=$read"
        if (line == lastTabDiagLine) return
        lastTabDiagLine = line
        android.util.Log.d(TAB_TAG, line)
    }

    /** One display's reason card, the window manager that added it, and its own timeout. */
    private class ReasonCard(val windowManager: WindowManager, val view: View, val dismiss: Runnable)

    /**
     * The reason, left on the home screen after an automatic exit: the block screen's message and its
     * two fact rows, as a card at the bottom of [displayId] for [REASON_CARD_MS] or until it is tapped.
     *
     * It is a courtesy, never a barrier, so it is built to stay out of the way of the blocker and the
     * user alike:
     *  - **Not focusable, not touch-modal.** Keys and Back go to the launcher, and a touch anywhere off
     *    the card reaches the launcher as if the card were not there. Tapping the card dismisses it.
     *  - **Not part of [overlays].** It never counts as coverage, so nothing in [DisplayCoverage] or the
     *    occlusion hold can mistake it for a block screen, and its window events are our own package's,
     *    which [noteForegroundPackage] already ignores.
     *  - **Best effort.** If it cannot be drawn, nothing else changes; the exit has already happened.
     *
     * One per display: a newer exit replaces the card rather than stacking another under it.
     */
    private fun showReasonCard(displayId: Int, content: DisplayOverlays.Content<FactRows>) {
        hideReasonCard(displayId)
        val wm =
            (if (displayId == DisplayCensus.DEFAULT_DISPLAY) windowManager else secondaryWindowManager(displayId))
                ?: return
        val view = inflateOn(displayId, R.layout.overlay_reason_card) ?: return
        runCatching {
            view.findViewById<TextView>(R.id.block_message).text = content.message
            writeFactRows(view, content.facts)
        }
        view.setOnClickListener { hideReasonCard(displayId) }
        if (!runCatching { wm.addView(view, reasonCardParams()) }.isSuccess) return
        val dismiss = Runnable { if (reasonCards[displayId]?.view === view) hideReasonCard(displayId) }
        reasonCards[displayId] = ReasonCard(wm, view, dismiss)
        handler.postDelayed(dismiss, REASON_CARD_MS)
    }

    private fun hideReasonCard(displayId: Int) {
        reasonCards.remove(displayId)?.let { card ->
            handler.removeCallbacks(card.dismiss)
            runCatching { card.windowManager.removeView(card.view) }
        }
    }

    /**
     * The reason card's window: full width, as tall as its text, at the bottom of the screen. Translucent
     * so its rounded corners show the launcher, and kept clear of the navigation bar by the platform's own
     * default insets for an overlay window.
     */
    private fun reasonCardParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.BOTTOM }

    /**
     * Point [pkg] at [NEUTRAL_URL] **on [displayId]**; false if it wouldn't take the intent (caller
     * falls back to Home).
     *
     * Display 0 passes no `ActivityOptions` at all, so its behaviour is byte-identical to before. A
     * secondary display asks for the launch to land there — without it, Close on the monitor's blocked
     * browser yanks Chrome onto the phone instead of steering the tab that is actually blocked.
     */
    private fun navigateToNeutral(pkg: String, displayId: Int): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(NEUTRAL_URL))
            .setPackage(pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (displayId == DisplayCensus.DEFAULT_DISPLAY) {
            startActivity(intent)
        } else {
            startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
        }
        true
    }.getOrDefault(false)

    private fun startTicking() {
        if (ticking) return
        ticking = true
        handler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun stopTicking() {
        ticking = false
        handler.removeCallbacks(tickRunnable)
    }

    /**
     * The block overlay's layout params — identical on every display, deliberately.
     *
     * ⚠️ **No `FLAG_NOT_FOCUSABLE`, and that matters more on DeX than on the phone.** Samsung's own
     * multi-display sample sets it, but that sample is a decorative overlay and this is a *barrier*: a
     * non-focusable overlay would let a DeX hardware keyboard's keystrokes reach the blocked app
     * underneath. Consequence accepted: a focusable overlay can take that display's input focus, so a
     * physical keyboard may stop typing into the phone while the monitor is blocked — an annoyance,
     * not a bypass.
     */
    private fun overlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.OPAQUE,
    )

    /**
     * The window manager for a **secondary** display — `createDisplayContext(display)`, deliberately
     * **not** `createWindowContext`.
     *
     * ⚠️ TODO.md's DeX sketch named `createWindowContext(display, TYPE_APPLICATION_OVERLAY, null)`. That
     * overload is **API 31, not 30**, and the API-30 call it would be mistaken for —
     * `createWindowContext(int, Bundle)` — is documented to throw `UnsupportedOperationException` on a
     * `Context` that does not attach to a display, *"such as Application or Service"*. This **is** a
     * Service. Under the `runCatching` this path needs anyway, that throw becomes a **silent
     * no-overlay**: the blocker reports healthy and covers nothing.
     *
     * `createDisplayContext` is API 17, needs no guard at minSdk 26, and is what Samsung's own DeX
     * documentation prescribes for drawing with `TYPE_APPLICATION_OVERLAY` on the DeX display.
     *
     * Nothing is cached: DeX display ids are reported regenerated per session, and a cached context for
     * a recycled id would `addView` onto a dead display.
     */
    private fun secondaryWindowManager(displayId: Int): WindowManager? = runCatching {
        val display = displayManager.getDisplay(displayId) ?: return null
        createDisplayContext(display).getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }.getOrNull()

    /**
     * Build one display's block screen.
     *
     * Display 0 inflates from the service context — byte-identical to what it has always done. A
     * secondary display inflates from **its own** display context, so the monitor gets display-correct
     * density instead of phone metrics: at phone density the block screen renders oversized and the
     * Close button can land off-screen, which turns a block into a lock-out with no visible exit.
     *
     * But a render nicety is never traded for a missing overlay: if the display context throws, this
     * falls back to the service context and still produces a view.
     */
    private fun inflateOverlay(displayId: Int, content: DisplayOverlays.Content<FactRows>): View? =
        inflateOn(displayId, R.layout.overlay_block)
            ?.also { view ->
                view.findViewById<TextView>(R.id.block_message).text = content.message
                writeFactRows(view, content.facts)
                view.findViewById<Button>(R.id.block_close).setOnClickListener { exitOverlay(displayId) }
                // The only channel that can tell us the window went away without us asking, and the
                // reason `overlays.covered()` is a fact rather than a memory of one. Registered at
                // inflate so it is in place before `addView` — a listener added after the add would
                // miss a same-frame teardown, which is exactly the case worth catching.
                //
                // Our own removals reach here too: `hideOn` drops the record BEFORE calling
                // `removeView`, so this finds nothing and is a no-op. See DisplayOverlays.noteDetached.
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) = overlays.noteDetached(displayId, v)
                })
            }

    /** Inflate [layout] for [displayId] with that display's own context — see [inflateOverlay]. */
    // InflateParams: the inflated view has no parent by design — it is handed to WindowManager.
    @SuppressLint("InflateParams")
    private fun inflateOn(displayId: Int, layout: Int): View? {
        val context =
            if (displayId == DisplayCensus.DEFAULT_DISPLAY) this
            else runCatching { displayManager.getDisplay(displayId)?.let(::createDisplayContext) }
                .getOrNull() ?: this
        return runCatching { LayoutInflater.from(context).inflate(layout, null) }
            .recoverCatching { LayoutInflater.from(this).inflate(layout, null) }
            .getOrNull()
    }

    /** The overlay's explanation, matched to why the engine blocked a budgeted target. */
    private fun blockMessage(target: Target, reason: BlockReason?): CharSequence = when (reason) {
        BlockReason.TAMPER -> getString(R.string.block_message_tamper)
        BlockReason.SCHEDULE -> getString(R.string.block_message_schedule, labelFor(target))
        // The only hard blocks that exist are the always-blocked bypass tools (B-10), and a generic
        // "you chose to block this" would be a lie there — the user never chose it and can't undo it
        // from the phone. Say which, and say so.
        BlockReason.HARD_BLOCK ->
            if (target in AppTargets.alwaysBlockedTargets) getString(R.string.block_message_bypass_tool)
            else getString(R.string.block_message)
        else -> getString(R.string.block_message_budget, labelFor(target))
    }

    /** The overlay text for a website / browser block (CONSTRAINTS §2). */
    private fun webMessage(webBlock: BrowserPolicy.WebBlock, host: String?): CharSequence = when (webBlock) {
        BrowserPolicy.WebBlock.BLOCKED_SITE ->
            if (host != null) getString(R.string.block_message_site_named, host)
            else getString(R.string.block_message_site)
        BrowserPolicy.WebBlock.NON_ALLOWLISTED_BROWSER -> getString(R.string.block_message_browser)
        BrowserPolicy.WebBlock.WEB_APP -> getString(R.string.block_message_web_app)
        BrowserPolicy.WebBlock.UNREADABLE_ADDRESS -> getString(R.string.block_message_unreadable)
    }

    /** The blocked target's own rule, for the countdown to its next window. */
    private fun ruleFor(target: Target): Rule? =
        ruleSource.rules().firstOrNull { it.target == target }

    /**
     * Write the four fact-row strings into one overlay's view.
     *
     * ⚠️ It only **writes**. The "has anything changed?" comparison that used to live here against a
     * single service-wide `overlayFacts` now lives **per attachment** inside [DisplayOverlays] — with
     * one shared cache the first display's write populates it, the second display's rows compare equal,
     * the write is skipped, and the second block screen renders the layout's placeholder rows forever.
     * Those placeholders quote a wrong price, twice in the loosening direction.
     */
    private fun writeFactRows(view: View, rows: FactRows) {
        view.findViewById<TextView>(R.id.block_fact_when_label).text = rows.whenLabel
        view.findViewById<TextView>(R.id.block_fact_when_value).text = rows.whenValue
        view.findViewById<TextView>(R.id.block_fact_route_label).text = rows.routeLabel
        view.findViewById<TextView>(R.id.block_fact_route_value).text = rows.routeValue
    }

    /**
     * [BlockFacts] carries no strings, so this is the one place its cases become words. Every clock
     * reading and duration is rendered by the shared formatters, not typed — the same rule the Today
     * hero and the limits table follow, so the block screen can't disagree with them about a minute.
     */
    private fun render(facts: BlockFacts.Facts): FactRows {
        val (whenLabel, whenValue) = when (val r = facts.returns) {
            is BlockFacts.Returns.AtDayReset -> R.string.block_fact_when_resets to
                getString(R.string.block_fact_at, formatHm(r.minuteOfDay), formatCoarse(r.secondsUntil))
            is BlockFacts.Returns.AtWindow -> R.string.block_fact_when_reopens to
                getString(R.string.block_fact_at, formatHm(r.minuteOfDay), formatCoarse(r.secondsUntil))
            BlockFacts.Returns.NoAllowedHours -> R.string.block_fact_when_reopens to
                getString(R.string.block_fact_no_hours)
            BlockFacts.Returns.NotOnItsOwn -> R.string.block_fact_when_lifts to
                getString(R.string.block_fact_not_on_its_own)
            BlockFacts.Returns.WhenAddressReadable -> R.string.block_fact_when_clears to
                getString(R.string.block_fact_when_readable)
        }
        val (routeLabel, routeValue) = when (val r = facts.route) {
            is BlockFacts.Route.ExceptionWait -> R.string.block_fact_route_more_time to
                getString(R.string.block_fact_wait, formatWindow((r.waitMs / 60_000L).toInt()))
            is BlockFacts.Route.ChangeWindow -> R.string.block_fact_route_unblocking to
                getString(
                    R.string.block_fact_change_window,
                    formatWindow((DurableUnlockController.waitMsFor(r.category) / 60_000L).toInt()),
                )
            BlockFacts.Route.EditTheHours -> R.string.block_fact_route_more_time to
                getString(R.string.block_fact_edit_hours)
            BlockFacts.Route.RestoreAutomaticTime -> R.string.block_fact_route_to_clear to
                getString(R.string.block_fact_auto_time)
            BlockFacts.Route.NotFromThisPhone -> R.string.block_fact_route_unblocking to
                getString(R.string.block_fact_not_from_phone)
            BlockFacts.Route.UseAnAllowedBrowser -> R.string.block_fact_route_way_through to
                getString(R.string.block_fact_allowed_browser)
            BlockFacts.Route.ShowTheAddressBar -> R.string.block_fact_route_way_through to
                getString(R.string.block_fact_show_address_bar)
        }
        return FactRows(getString(whenLabel), whenValue, getString(routeLabel), routeValue)
    }

    /** Built-in names are curated; a user-added app borrows its own launcher label. */
    private fun labelFor(target: Target): String = when (target) {
        Target.TIKTOK -> "TikTok"
        // Plain "Instagram" on the block screen: the overlay is covering the whole app, so naming a
        // scope there would be noise. The Apps tab is where the two rows need telling apart.
        Target.INSTAGRAM_APP -> "Instagram"
        Target.INSTAGRAM_REELS_EXPLORE -> "Instagram Reels & Explore"
        Target.X -> "X"
        Target.SECURE_FOLDER -> "Secure Folder"
        else -> target.userPackage?.let { InstalledApps.labelFor(this, it) } ?: target.key
    }

    override fun onInterrupt() {
        // Required override; nothing to do.
    }

    override fun onDestroy() {
        // Identity-checked: if a replacement has already connected, this instance is a corpse and must
        // not retract its claim. See ServiceLiveness.
        liveness.destroyed(this)
        clockSettingsWatch?.stop()
        clockSettingsWatch = null
        shortcutGuard?.stop()
        shortcutGuard = null
        runCatching { displayListener?.let { displayManager.unregisterDisplayListener(it) } }
        displayListener = null
        stopTicking()
        handler.removeCallbacks(pumpRunnable)
        handler.removeCallbacks(contentTrail)
        handler.removeCallbacks(autoExitRunnable)
        handler.removeCallbacks(settleRecheck)
        handler.removeCallbacks(exploreWallRunnable)
        hideExploreWall()
        handler.removeCallbacks(reelsTabRunnable)
        hideReelsTab()
        reasonCards.keys.toList().forEach(::hideReasonCard)
        overlays.removeAll()
        super.onDestroy()
    }

    companion object {
        private const val TICK_MS = 5_000L        /** `getWindowsOnAllDisplays()` is API 30 — the detection half's only guard. */
        private const val MULTI_DISPLAY_SDK = 30
        /** `AccessibilityRecord.getDisplayId()` is API 33 — the attribution guard. Below it every event
         *  files under display 0, which is exactly what every line of this service assumed before DeX. */
        private const val EVENT_DISPLAY_SDK = 33
        /** Min gap between DisplayListener-driven pumps — see [scheduleDisplayPump]. */
        private const val DISPLAY_PUMP_THROTTLE_MS = 1_000L
        /** Samsung's DeX display category. **Annotation only** — see [dexAnnotation]. */
        private const val DEX_DISPLAY_CATEGORY =
            "com.samsung.android.hardware.display.category.DESKTOP"
        /** Settings-watch text walk. Raised with flagIncludeNotImportantViews (more nodes per screen)
         *  so a deep Settings page can't exhaust the budget before the App-Block text is reached -
         *  running out early would make the self-defense fail open. */
        private const val NODE_BUDGET = 800
        /** Instagram trees are large; cap the reel-signal walk and stop early once signals are found. */
        private const val IG_NODE_BUDGET = 1_200
        private val SIGNAL_COUNT = InstagramSurface.SIGNAL_IDS.size
        /** Cap the omnibox search; the url_bar sits near the top, so this is plenty. */
        private const val URL_NODE_BUDGET = 600
        /** Min gap between content-change polls (Instagram + browsers), so per-frame events don't thrash. */
        private const val CONTENT_THROTTLE_MS = 700L
        /** How long the installed-browser set is cached before re-query (catches a new browser install). */
        private const val BROWSER_CACHE_TTL_MS = 60_000L

        /** How long the active-target set is reused before re-reading the rules — see [activeTargets]. */
        private const val ACTIVE_TARGETS_TTL_MS = 3_000L
        private const val BOUNCE_TOAST_THROTTLE_MS = 3_000L
        /** How long the overlay readings are cached before re-checking — see [readOverlayGrant]. Short,
         *  because they decide when the self-defense stands down to let the user re-grant it. */
        private const val OVERLAY_CHECK_TTL_MS = 5_000L
        /** Bucket size for the diagnostic's disagreement age — see [diagnoseSelfDefense]. */
        private const val DISAGREE_BUCKET_MS = 30_000L
        /** Min gap between Settings-side watchdog checks — see [checkHealthWhileInSettings]. Five
         *  binder reads per interval, only while Settings is up; short enough that a flipped toggle
         *  is nagged about before the user leaves the page. */
        private const val HEALTH_CHECK_THROTTLE_MS = 15_000L
        /** Min gap between Instagram signal confirmations, per id — see [noteSignals]. */
        private const val SIGNAL_CONFIRM_THROTTLE_MS = 60L * 60 * 1_000
        /** Min gap between omnibox confirmations, per browser — see [noteOmniboxRead]. Shorter than the
         *  reel throttle because a readable omnibox is the ordinary case, so it costs a write far more
         *  often, and losing one confirmation costs nothing. */
        private const val OMNIBOX_CONFIRM_THROTTLE_MS = 10L * 60 * 1_000
        /** How long an omnibox vouch verdict is cached — see [omniboxIdsVouched]. The fact behind it
         *  only changes when a browser updates, so a minute of staleness is free. */
        private const val OMNIBOX_HEALTH_TTL_MS = 60_000L
        /** `adb logcat -s AppBlockFg` — debug builds only, see [diagnose]. */
        private const val DIAG_TAG = "AppBlockFg"
        /** Settings-watch diagnostic — see [diagnoseSelfDefense]. Its own tag so `-s AppBlockWatch`
         *  isolates it from the per-frame foreground chatter on [DIAG_TAG]. */
        private const val WATCH_TAG = "AppBlockWatch"
        /** Per-display census — see [diagnoseDisplays]. Its own tag so `-s AppBlockDsp` isolates it. */
        private const val DSP_TAG = "AppBlockDsp"
        private const val EVT_TAG = "AppBlockEvt"
        /** One line per automatic exit — see [autoExitOverlay]. `adb logcat -s AppBlockExit`. */
        private const val EXIT_TAG = "AppBlockExit"
        /** The Explore wall — see [diagnoseExploreWall]. `adb logcat -s AppBlockWall`. */
        private const val WALL_TAG = "AppBlockWall"
        /** The Reels-tab tile — see [diagnoseReelsTab]. `adb logcat -s AppBlockTab`. */
        private const val TAB_TAG = "AppBlockTab"
        /** How long the reason card stays on the home screen unless tapped — see [showReasonCard]. */
        private const val REASON_CARD_MS = 4_000L
        /** Where a blocked page's exit sends the browser — verified on-device that Chrome accepts it
         *  as a VIEW intent and lands on a blank page. No network, no third-party site, and nothing a
         *  redirect can bounce off. See [exitOverlay]. */
        private const val NEUTRAL_URL = "about:blank"

        /**
         * Liveness for the watchdog and the Lock tab's protection list.
         *
         * Delegated to [ServiceLiveness] rather than kept as a `Boolean` here, because Android does not
         * promise to destroy the outgoing instance before connecting its replacement, and a plain flag
         * shared by two instances is then written last by the corpse. Defensive, not a fix for anything
         * observed — see that class for why the 2026-08-04 report turned out not to be this.
         */
        private val liveness = ServiceLiveness()

        val isRunning: Boolean get() = liveness.isRunning
    }
}
