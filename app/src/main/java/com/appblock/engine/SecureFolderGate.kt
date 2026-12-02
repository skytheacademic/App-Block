package com.appblock.engine

/**
 * Recognises the door into Knox Secure Folder, so [Target.SECURE_FOLDER]'s closing hours have
 * something to close.
 *
 * ## What the door is (measured on the S25 FE, One UI 8, 2026-12-01)
 *
 * Tapping the Secure Folder icon does **not** show a Secure Folder screen. The icon's activity
 * trampolines and finishes at once, and Android's own profile challenge takes over:
 *
 * 1. `TYPE_WINDOW_STATE_CHANGED` · `com.android.settings` ·
 *    `com.android.settings.password.ConfirmDeviceCredentialActivity$InternalActivity`
 * 2. `TYPE_WINDOW_STATE_CHANGED` · `com.samsung.android.biometrics.app.setting` — the fingerprint
 *    prompt ("Settings · Verify your identity · Scan your fingerprint. · Use password"), a full-screen
 *    system window over the first.
 *
 * `$InternalActivity` is the handler for `CONFIRM_DEVICE_CREDENTIAL_WITH_USER`, the intent the
 * framework uses when something starts an activity in a **locked profile** — icon, Recents or a
 * notification alike. Ordinary apps asking for the screen lock get the exported, non-internal
 * activity, so this class name is a narrow signal. Home dismisses the whole flow and the folder
 * stays locked (verified by adb the same day).
 *
 * ## Why a latch and not a package rule
 *
 * Neither package is about Secure Folder on its own: Settings is Settings, and the biometric prompt
 * serves every app that asks for a fingerprint. Only the class in step 1 says "profile unlock", and
 * it arrives on an *event*, while the block decision is made from the *window list*, which carries
 * no class names. So step 1 arms this latch, and while it is armed a window owned by one of
 * [GATE_PACKAGES] counts as the door. Anything else taking the foreground disarms it, and a
 * [TTL_MS] backstop means a missed disarm can never leave Settings blocked for long.
 *
 * Pure and clock-injected so it is JVM-testable; the service feeds it.
 */
class SecureFolderGate {

    private var armedAtMs: Long? = null

    /** Feed every `TYPE_WINDOW_STATE_CHANGED` event, before any other filtering. */
    fun onWindowState(pkg: String, className: String?, nowMs: Long) {
        when {
            pkg == SETTINGS_PACKAGE && className == GATE_CLASS -> armedAtMs = nowMs
            // The password fallback ("Use password") is still the door; other Settings pages are not.
            pkg == SETTINGS_PACKAGE && className != null && className.startsWith(PASSWORD_PREFIX) -> Unit
            pkg == SETTINGS_PACKAGE -> armedAtMs = null
            pkg in PASSTHROUGH_PACKAGES -> Unit
            else -> armedAtMs = null
        }
    }

    fun isArmed(nowMs: Long): Boolean {
        val at = armedAtMs ?: return false
        if (nowMs - at > TTL_MS) {
            armedAtMs = null
            return false
        }
        return true
    }

    /** True when [pkg] owning a visible window is the Secure Folder door right now. */
    fun isDoor(pkg: String, nowMs: Long): Boolean = pkg in GATE_PACKAGES && isArmed(nowMs)

    companion object {
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val GATE_CLASS = "com.android.settings.password.ConfirmDeviceCredentialActivity\$InternalActivity"
        const val PROMPT_PACKAGE = "com.samsung.android.biometrics.app.setting"
        private const val PASSWORD_PREFIX = "com.android.settings.password."

        /** Packages whose windows are the door while the latch is armed. */
        val GATE_PACKAGES: Set<String> = setOf(SETTINGS_PACKAGE, PROMPT_PACKAGE)

        /**
         * Events from these never disarm: the prompt itself, and system surfaces that draw over
         * whatever is in front (status bar, volume panel) without the user leaving it.
         */
        private val PASSTHROUGH_PACKAGES: Set<String> = setOf(PROMPT_PACKAGE, "com.android.systemui", "android")

        /** Longest the door can stay recognised without a fresh step-1 event. */
        const val TTL_MS: Long = 60_000L

        /**
         * True for a browser window that can only be inside Secure Folder: a browser by name, yet
         * absent from user 0's own browser probe ([user0Browsers]). The folder's Brave on 2026-12-01
         * had exactly this shape (`User 0: installed=false`, `User 150: installed=true`).
         *
         * Deliberately browsers only. "Any package user 0 cannot see" would also match user-0 system
         * dialogs the app has no package visibility into — permission prompts, the share sheet —
         * which would break the phone for ten hours a day. A browser is the bypass that matters
         * (SECURE-FOLDER-2026-08-29), and is the one shape this can name without guessing.
         */
        fun isContainerBrowser(pkg: String, user0Browsers: Set<String>): Boolean =
            pkg !in user0Browsers && (BrowserTargets.isAllowlisted(pkg) || BrowserTargets.isKnownBrowser(pkg))
    }
}
