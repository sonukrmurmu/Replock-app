package com.replock.app.service

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Asymmetric-speed accessibility pause for banking / UPI apps.
 *
 *  - OFF instantly: the accessibility service itself switches off the moment a sensitive app
 *    appears (see [AppBlockerService]), or when the user taps "Pause Accessibility (10 min)".
 *  - ON slowly: [GuardService]'s 1.5 s loop turns it back on once no sensitive app has been in
 *    the foreground for 10 continuous minutes AND any manual pause has ended.
 *  - ON immediately if a blocked app comes to the foreground (cooldown is cancelled).
 *
 * Needs WRITE_SECURE_SETTINGS. Blocked apps stay blocked while paused: Device Owner suspension
 * and the guard loop's Time Bank drain don't depend on accessibility.
 */
object AccessibilityPause {

    private const val TAG = "RepLockPause"
    const val COOLDOWN_MS = 10L * 60L * 1000L

    private const val PREFS = "accessibility_pause"
    private const val KEY_LAST_SENSITIVE = "lastSensitiveSeenAtMs"
    private const val KEY_LAST_SENSITIVE_PKG = "lastSensitivePackage"
    private const val KEY_MANUAL_UNTIL = "manualPauseUntilMs"
    private const val KEY_PAUSED_BY_US = "pausedByRepLock"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastSensitiveSeenAtMs(context: Context): Long = prefs(context).getLong(KEY_LAST_SENSITIVE, 0L)
    fun lastSensitivePackage(context: Context): String? = prefs(context).getString(KEY_LAST_SENSITIVE_PKG, null)
    fun manualPauseUntilMs(context: Context): Long = prefs(context).getLong(KEY_MANUAL_UNTIL, 0L)
    fun isPausedByRepLock(context: Context): Boolean = prefs(context).getBoolean(KEY_PAUSED_BY_US, false)

    /** True while accessibility must stay OFF (inside the cooldown or a manual pause). */
    fun shouldStayOff(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val lastSeen = lastSensitiveSeenAtMs(context)
        val inCooldown = lastSeen > 0L && now >= lastSeen && now - lastSeen <= COOLDOWN_MS
        return inCooldown || now <= manualPauseUntilMs(context)
    }

    /** When accessibility comes back on (0 if not paused). */
    fun resumesAtMs(context: Context): Long {
        if (!shouldStayOff(context)) return 0L
        return maxOf(lastSensitiveSeenAtMs(context) + COOLDOWN_MS, manualPauseUntilMs(context))
    }

    /**
     * A sensitive app is in the foreground. Writes synchronously (commit) so the state is on
     * disk before the accessibility service unbinds, then removes RepLock's component.
     */
    fun onSensitiveSeen(context: Context, pkg: String?) {
        prefs(context).edit()
            .putLong(KEY_LAST_SENSITIVE, System.currentTimeMillis())
            .apply { if (pkg != null) putString(KEY_LAST_SENSITIVE_PKG, pkg) }
            .putBoolean(KEY_PAUSED_BY_US, true)
            .commit()
        removeComponent(context)
    }

    /** "Pause Accessibility (10 min)" — unlimited uses. False without WRITE_SECURE_SETTINGS. */
    fun startManualPause(context: Context): Boolean {
        if (!AccessibilityWatchdog.canSelfHeal(context)) return false
        prefs(context).edit()
            .putLong(KEY_MANUAL_UNTIL, System.currentTimeMillis() + COOLDOWN_MS)
            .putBoolean(KEY_PAUSED_BY_US, true)
            .commit()
        removeComponent(context)
        GuardService.start(context)
        return true
    }

    /** A blocked app is in the foreground: cancel every cooldown and switch accessibility on now. */
    fun cancelForBlockedApp(context: Context) {
        val p = prefs(context)
        if (p.getLong(KEY_LAST_SENSITIVE, 0L) != 0L || p.getLong(KEY_MANUAL_UNTIL, 0L) != 0L ||
            p.getBoolean(KEY_PAUSED_BY_US, false)
        ) {
            p.edit()
                .putLong(KEY_LAST_SENSITIVE, 0L)
                .putLong(KEY_MANUAL_UNTIL, 0L)
                .putBoolean(KEY_PAUSED_BY_US, false)
                .commit()
            Log.i(TAG, "blocked app in foreground: cooldown cancelled")
        }
        AccessibilityWatchdog.heal(context)
    }

    /** Puts RepLock back once the cooldown and manual pause are both over. */
    fun restoreIfDue(context: Context) {
        if (shouldStayOff(context)) return
        if (isPausedByRepLock(context)) {
            prefs(context).edit().putBoolean(KEY_PAUSED_BY_US, false).commit()
            Log.i(TAG, "cooldown over: restoring accessibility")
        }
        AccessibilityWatchdog.heal(context)
    }

    /** Removes RepLock from ENABLED_ACCESSIBILITY_SERVICES, keeping every other service. */
    fun removeComponent(context: Context): Boolean {
        if (!AccessibilityWatchdog.canSelfHeal(context)) return false
        val resolver = context.contentResolver
        val mine = ComponentName(context, AppBlockerService::class.java)
        val full = mine.flattenToString()
        val short = mine.flattenToShortString()
        return try {
            val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val parts = current.split(':').filter { it.isNotBlank() }
            val others = parts.filterNot { it.equals(full, true) || it.equals(short, true) }
            if (others.size != parts.size) {
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
                Log.i(TAG, "accessibility paused")
            }
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "pause failed", e)
            false
        }
    }
}
