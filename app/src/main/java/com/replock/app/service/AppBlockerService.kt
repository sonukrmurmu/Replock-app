package com.replock.app.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.replock.app.MainActivity
import com.replock.app.RepLockApplication
import com.replock.app.data.ClockGuard
import com.replock.app.data.TimeBankRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AppBlockerService : AccessibilityService() {

    companion object {
        private const val TAG = "RepLockTamper"

        /** True while the accessibility service is bound; read by [PowerSaveGuard]. */
        @Volatile
        var isConnected: Boolean = false
            private set

        /**
         * ColorOS battery / Super Power Saving packages. Never blocked or scanned for
         * tamper text, so the user can always switch Super Power Saving on and off.
         */
        val powerSavingPackages = setOf(
            "com.coloros.superpowersaving",
            "com.oplus.battery",
            "com.coloros.oppoguardelf",
            "com.oplus.powermonitor"
        )

        @Volatile
        var settingsUnlockedUntilMs: Long = 0L

        fun unlockSettings(durationMs: Long = 120_000L) {
            settingsUnlockedUntilMs = SystemClock.elapsedRealtime() + durationMs
        }

        fun isSettingsUnlockActive(): Boolean {
            return SystemClock.elapsedRealtime() < settingsUnlockedUntilMs
        }
    }

    private lateinit var repository: TimeBankRepository
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var blockedPackages: Set<String> = emptySet()

    @Volatile
    private var earnedSeconds: Long = 0L

    private var safetyAllowlist: Set<String> = emptySet()
    private var countdownJob: Job? = null
    private var lastKickOutTimeMs: Long = 0L
    private var lastToastTimeMs: Long = 0L

    private val browserPackages = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.brave.browser",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.sec.android.app.sbrowser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "com.vivaldi.browser",
        // realme / ColorOS / OPPO built-in browsers
        "com.heytap.browser",
        "com.coloros.browser",
        "com.android.browser",
        // other common browsers
        "org.mozilla.focus",
        "org.mozilla.fennec_fdroid",
        "org.mozilla.firefox_nightly",
        "com.opera.gx",
        "com.opera.browser.beta",
        "com.UCMobile.intl",
        "com.uc.browser.en",
        "com.mi.globalbrowser",
        "com.microsoft.bing",
        "com.google.android.googlequicksearchbox",
        "com.yandex.browser",
        "mark.via.gp",
        "com.ecosia.android"
    )

    private val blockedWebDomains = listOf(
        "instagram.com",
        "threads.net",
        "threads.com",
        "x.com",
        "twitter.com"
    )

    /** Keywords for RepLock's own accessibility toggle screen */
    private val accessibilityToggleKeywords = listOf(
        "use replock",
        "replock shortcut",
        "stop replock",
        "turn off replock"
    )

    /** Keywords for RepLock's App Info / Storage / Uninstall screens */
    private val appInfoTamperKeywords = listOf(
        "force stop",
        "uninstall",
        "clear data",
        "storage usage",
        "app info",
        "disable",
        "deactivate",
        "device admin",
        "device administrator"
    )

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                stopCountdown()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        repository = (application as RepLockApplication).timeBankRepository
        safetyAllowlist = buildSafetyAllowlist()

        serviceScope.launch {
            repository.blockedPackages.collect { packages ->
                blockedPackages = packages
                SensitiveAppDetector.blockedPackages = packages
                evaluateVisibleWindows(fallbackPkg = null)
            }
        }
        serviceScope.launch {
            repository.earnedSeconds.collect { seconds ->
                earnedSeconds = seconds
            }
        }

        // Re-enabled while a banking app is still open? Pause again right away.
        val activePkg = rootInActiveWindow?.packageName?.toString()
        if (SensitiveAppDetector.isSensitive(this, activePkg)) {
            shutOffForSensitiveApp(activePkg)
            return
        }

        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType

        // ---- FIRST: banking / UPI app → accessibility off instantly (before any traversal) ----
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            val sensitive = SensitiveAppDetector.getSensitivePackages(this)
            val fromEvent = event.packageName?.toString()
            val hit = when {
                fromEvent != null && fromEvent in sensitive -> fromEvent
                type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                    rootInActiveWindow?.packageName?.toString()?.takeIf { it in sensitive }
                else -> null
            }
            if (hit != null) {
                shutOffForSensitiveApp(hit)
                return
            }
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return

        val eventPkg = event.packageName?.toString() ?: return
        if (isTransientOverlay(eventPkg)) return
        if (eventPkg in powerSavingPackages) return
        if (isBankingApp(eventPkg)) return

        // ---- Anti-Tamper Check ----
        if (isSettingsOrSystemPackage(eventPkg)) {
            // Only read the window that belongs to the event's package. During app switches
            // the active window can already be ANOTHER app (e.g. RepLock's own dashboard,
            // which mentions "uninstall protection"), and scanning it caused RepLock to
            // kick itself to the home screen.
            val activeRoot = rootInActiveWindow
            val root = if (activeRoot?.packageName?.toString() == eventPkg) activeRoot else event.source
            if (root != null && root.packageName?.toString() == eventPkg) {
                val allText = collectNodeTexts(root).joinToString(" ").lowercase()
                Log.d(TAG, "pkg=$eventPkg text=${allText.take(120)}")

                if (!isSettingsUnlockActive() && isTamperScreen(allText)) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showTamperToast()
                    return
                }
            }
        }

        evaluateVisibleWindows(fallbackPkg = eventPkg)
    }

    /** Saves the cooldown start (commit), removes RepLock's component and unbinds at once. */
    private fun shutOffForSensitiveApp(pkg: String?) {
        stopCountdown()
        AccessibilityPause.onSensitiveSeen(this, pkg)
        GuardService.start(this)
        try {
            disableSelf()
        } catch (e: Exception) {
            Log.w(TAG, "disableSelf failed", e)
        }
    }

    // ---- Anti-Tamper Helper Methods ----

    private fun isSettingsOrSystemPackage(pkg: String): Boolean {
        // RepLock's own screens are never tamper screens
        if (pkg == packageName) return false
        if (pkg in powerSavingPackages) return false
        val lower = pkg.lowercase()
        return lower.contains("settings") ||
            lower.contains("appdetail") ||
            lower.contains("safecenter") ||
            lower.contains("packageinstaller") ||
            lower.contains("permissioncontroller") ||
            lower.contains("securitypermission") ||
            lower.contains("securitycenter") ||
            lower.contains("phonemanager") ||
            // realme / OPPO / OnePlus system apps (Phone Manager, battery, app management)
            lower.startsWith("com.oplus.") ||
            lower.startsWith("com.coloros.") ||
            lower.startsWith("com.oppo.") ||
            lower.startsWith("com.realme.") ||
            lower.startsWith("com.heytap.") ||
            // App stores can uninstall apps too
            lower == "com.android.vending"
    }

    private fun isBankingApp(pkg: String): Boolean {
        // A substring match (e.g. "upi") must never exempt an app the user chose to block
        if (pkg in blockedPackages) return false
        val lower = pkg.lowercase()
        return lower.startsWith("com.sbi.") ||
            lower == "cris.org.in.prs.ima" ||
            lower.contains("yono") ||
            lower.contains("banking") ||
            lower.contains("upi") ||
            lower.contains("paytm") ||
            lower.contains("phonepe") ||
            lower.contains("gpay") ||
            lower.contains("bhim")
    }

    private fun isTamperScreen(allText: String): Boolean {
        // 1. Allow the Accessibility list screens (user viewing the list of all accessibility apps)
        if (allText.contains("downloaded apps") || allText.contains("downloaded services")) {
            return false
        }

        // Date & Time is guarded while the clock is trusted (extra layer on top of the
        // Device Owner DISALLOW_CONFIG_DATE_TIME). If automatic time is OFF the screen stays
        // open, so the user can always turn it back on.
        if (ClockGuard.isClockTrusted(this) && isDateTimeScreen(allText)) return true

        // Developer Options / USB debugging are never guarded (UPI apps need them OFF,
        // updates need them ON): they never mention RepLock, so the check below lets them through.
        // Must contain "replock" to be a RepLock-specific screen
        if (!allText.contains("replock")) return false

        // Let the user ACTIVATE uninstall protection (only DEactivation is blocked)
        if (allText.contains("activate") && !allText.contains("deactivate")) return false

        // 2. Block ONLY RepLock's own toggle / App Info / Clear Data screens
        val isRepLockToggleScreen = accessibilityToggleKeywords.any { allText.contains(it) }
        val isRepLockAppInfoScreen = appInfoTamperKeywords.any { allText.contains(it) }

        return isRepLockToggleScreen || isRepLockAppInfoScreen
    }

    private fun isDateTimeScreen(allText: String): Boolean =
        allText.contains("set time automatically") ||
            allText.contains("set time zone automatically") ||
            allText.contains("automatic date & time") ||
            allText.contains("automatic date and time") ||
            allText.contains("use network-provided time") ||
            allText.contains("use location to set time zone") ||
            (allText.contains("date & time") && allText.contains("time zone"))

    private fun showTamperToast() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToastTimeMs < 2000L) return
        lastToastTimeMs = now
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, "Settings locked by RepLock", Toast.LENGTH_SHORT).show()
        }
    }

    private fun collectNodeTexts(node: AccessibilityNodeInfo?, depth: Int = 0): List<String> {
        if (node == null || depth > 12) return emptyList()
        val texts = mutableListOf<String>()

        node.text?.toString()?.let { if (it.isNotBlank()) texts.add(it) }
        node.contentDescription?.toString()?.let { if (it.isNotBlank()) texts.add(it) }

        val childCount = node.childCount.coerceAtMost(50)
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            texts.addAll(collectNodeTexts(child, depth + 1))
        }
        return texts
    }

    /**
     * Checks all visible application windows on screen (including split-screen).
     * Triggers countdown/kick-out if ANY visible app is in [blockedPackages]
     * OR if a visible browser is currently on a blocked domain (instagram.com, x.com, twitter.com).
     */
    private fun evaluateVisibleWindows(fallbackPkg: String?) {
        val visibleAppPackages = mutableSetOf<String>()
        var hasBlockedWebDomain = false

        try {
            val activeWindows = windows
            if (!activeWindows.isNullOrEmpty()) {
                for (window in activeWindows) {
                    if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val root = window.root ?: continue
                        val pkg = root.packageName?.toString()
                        if (!pkg.isNullOrBlank()) {
                            if (isBankingApp(pkg) || pkg in powerSavingPackages) continue
                            visibleAppPackages.add(pkg)

                            // Anti-Tamper check across visible windows
                            if (isSettingsOrSystemPackage(pkg)) {
                                val allText = collectNodeTexts(root).joinToString(" ").lowercase()
                                Log.d(TAG, "pkg=$pkg text=${allText.take(120)}")
                                if (!isSettingsUnlockActive() && isTamperScreen(allText)) {
                                    performGlobalAction(GLOBAL_ACTION_HOME)
                                    showTamperToast()
                                    return
                                }
                            }

                            if (!hasBlockedWebDomain && pkg in browserPackages) {
                                if (containsBlockedDomainInUrlBar(root, depth = 0)) {
                                    hasBlockedWebDomain = true
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fall back to event package if window inspection fails
        }

        if (visibleAppPackages.isEmpty() && !fallbackPkg.isNullOrBlank()) {
            if (!isBankingApp(fallbackPkg)) {
                visibleAppPackages.add(fallbackPkg)
            }
        }

        val hasBlockedAppVisible = visibleAppPackages.any { pkg ->
            pkg in blockedPackages && pkg !in safetyAllowlist
        }

        if (hasBlockedAppVisible || hasBlockedWebDomain) {
            if (earnedSeconds <= 0L) {
                stopCountdown()
                kickOutUser()
            } else {
                startCountdown()
            }
        } else {
            stopCountdown()
        }
    }

    private fun containsBlockedDomainInUrlBar(node: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (node == null || depth > 8) return false

        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val className = node.className?.toString() ?: ""
        val isUrlCandidate = className == "android.widget.EditText" ||
            viewId.contains("url") ||
            viewId.contains("address") ||
            viewId.contains("location_bar")

        if (isUrlCandidate) {
            val text = node.text?.toString()?.lowercase() ?: ""
            if (text.isNotBlank() && blockedWebDomains.any { domain -> text.contains(domain) }) {
                return true
            }
        }

        val childCount = node.childCount.coerceAtMost(20)
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            if (containsBlockedDomainInUrlBar(child, depth + 1)) {
                return true
            }
        }
        return false
    }

    private fun startCountdown() {
        if (countdownJob?.isActive == true) return

        countdownJob = serviceScope.launch {
            var lastSyncMs = SystemClock.elapsedRealtime()

            while (isActive) {
                delay(500L)
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedSec = (nowMs - lastSyncMs) / 1000L

                if (elapsedSec >= 1L) {
                    lastSyncMs += elapsedSec * 1000L
                    val remaining = repository.consumeSeconds(elapsedSec)
                    earnedSeconds = remaining

                    if (remaining <= 0L) {
                        kickOutUser()
                        break
                    }
                }
            }
        }
    }

    private fun stopCountdown() {
        countdownJob?.cancel()
        countdownJob = null
    }

    private fun kickOutUser() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKickOutTimeMs < 1500L) return
        lastKickOutTimeMs = now

        stopCountdown()
        performGlobalAction(GLOBAL_ACTION_HOME)

        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        startActivity(intent)
    }

    private fun isTransientOverlay(packageName: String): Boolean {
        val lower = packageName.lowercase()
        // Status bar, notification shade, ColorOS systemui plugins (clock / weather widgets)
        return lower.contains("systemui") ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard")
    }

    private fun buildSafetyAllowlist(): Set<String> {
        val allowlist = mutableSetOf(
            applicationContext.packageName,
            "com.android.providers.settings"
        )
        allowlist.addAll(powerSavingPackages)
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }
        val homeResolve = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        homeResolve?.activityInfo?.packageName?.let { allowlist.add(it) }
        return allowlist
    }

    override fun onInterrupt() {
        stopCountdown()
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
        stopCountdown()
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: IllegalArgumentException) {
        }
        serviceScope.cancel()
    }
}
