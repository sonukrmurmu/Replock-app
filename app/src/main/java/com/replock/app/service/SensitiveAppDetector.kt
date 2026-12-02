package com.replock.app.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock

/**
 * Detects banking / UPI / government apps that refuse to run while an accessibility
 * service is on. RepLock pauses its own accessibility service while one is in use
 * (see [AccessibilityPause]).
 *
 * A package is sensitive if it is NOT on RepLock's blocklist and either:
 *  a. it handles `upi://pay`,
 *  b. its name matches a known banking / UPI / government prefix or package, or
 *  c. the user marked it manually (minus anything the user excluded).
 */
object SensitiveAppDetector {

    private const val PREFS = "sensitive_apps"
    private const val KEY_MANUAL = "manualSensitivePackages"
    private const val KEY_EXCLUDED = "excludedSensitivePackages"
    private const val CACHE_MS = 30_000L

    private val sensitivePrefixes = listOf(
        "cris.org.in.", "org.cris.", "in.gov.", "nic.in.", "com.sbi."
    )

    private val knownPackages = setOf(
        "com.phonepe.app",
        "cris.org.in.prs.ima",
        "org.cris.aikyam",
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "net.one97.paytm",
        "in.org.npci.upiapp", // BHIM
        "com.sbi.lotusintouch", // YONO SBI
        "com.sbi.SBIFreedomPlus",
        "com.snapwork.hdfc", // HDFC Bank
        "com.hdfcbank.payzapp",
        "com.csam.icici.bank.imobile", // ICICI iMobile
        "com.axis.mobile", // Axis
        "com.msf.kbank.mobile", // Kotak
        "com.bankofbaroda.mconnect",
        "com.canarabank.mobility",
        "com.dreamplug.androidapp", // CRED
        "com.mobikwik_new",
        "in.amazon.mShop.android.shopping"
    )

    private val sensitiveKeywords = listOf("yono", "banking", "upi", "paytm", "phonepe", "gpay", "bhim")

    /** Kept up to date by [com.replock.app.RepLockApplication]; blocked apps are never sensitive. */
    @Volatile
    var blockedPackages: Set<String> = emptySet()

    @Volatile
    private var cache: Set<String> = emptySet()

    @Volatile
    private var cacheAtMs = 0L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun manualPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_MANUAL, emptySet()).orEmpty()

    fun excludedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_EXCLUDED, emptySet()).orEmpty()

    /** Packages that handle `upi://pay`. */
    fun upiHandlers(context: Context): Set<String> {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("upi://pay"))
        val pm = context.packageManager
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return list.mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    /** Rule (b): name-based match. */
    fun matchesKnownRules(pkg: String): Boolean {
        if (pkg in knownPackages) return true
        val lower = pkg.lowercase()
        return sensitivePrefixes.any { lower.startsWith(it.lowercase()) } ||
            sensitiveKeywords.any { lower.contains(it) }
    }

    /** True if [pkg] is auto-detected (rules a/b), ignoring user overrides. */
    fun isAutoDetected(pkg: String, upi: Set<String>): Boolean = pkg in upi || matchesKnownRules(pkg)

    /** Launchable apps only (MAIN + LAUNCHER) — never background services or system daemons. */
    fun launchablePackages(context: Context): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pm = context.packageManager
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return list.mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    /**
     * All sensitive launchable apps, cached for 30 s. Blocked apps are ALWAYS subtracted,
     * so a blocked app (e.g. Instagram) can never pause accessibility.
     */
    fun getSensitivePackages(context: Context): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (now - cacheAtMs >= CACHE_MS || cacheAtMs == 0L) {
            val launchable = try { launchablePackages(context) } catch (_: Exception) { emptySet() }
            val upi = try { upiHandlers(context) } catch (_: Exception) { emptySet() }
            val result = launchable.filter { isAutoDetected(it, upi) }.toMutableSet()
            result += manualPackages(context).filter { it in launchable }
            result -= excludedPackages(context)
            result -= context.packageName
            cache = result
            cacheAtMs = now
        }
        return cache.minus(blockedPackages)
    }

    /** Whenever apps are added to the blocklist, drop them from the manual sensitive list. */
    fun onBlockedPackagesChanged(context: Context, blocked: Set<String>) {
        blockedPackages = blocked
        val manual = manualPackages(context)
        val pruned = manual - blocked
        if (pruned.size != manual.size) {
            prefs(context).edit().putStringSet(KEY_MANUAL, pruned).apply()
            cacheAtMs = 0L
        }
    }

    fun isSensitive(context: Context, pkg: String?): Boolean =
        pkg != null && pkg in getSensitivePackages(context)

    /** Sets the user's choice for [pkg]; [autoDetected] decides which override list is used. */
    fun setSensitive(context: Context, pkg: String, sensitive: Boolean, autoDetected: Boolean) {
        val manual = manualPackages(context).toMutableSet()
        val excluded = excludedPackages(context).toMutableSet()
        if (sensitive) {
            excluded -= pkg
            if (!autoDetected) manual += pkg
        } else {
            manual -= pkg
            if (autoDetected) excluded += pkg
        }
        prefs(context).edit()
            .putStringSet(KEY_MANUAL, manual)
            .putStringSet(KEY_EXCLUDED, excluded)
            .apply()
        cacheAtMs = 0L
    }
}
