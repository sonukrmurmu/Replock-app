package com.replock.app.service

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log

/**
 * Re-enables RepLock's accessibility service when ColorOS (or Super Power Saving)
 * switches it off.
 *
 * Needs WRITE_SECURE_SETTINGS, which can only be granted over adb:
 *
 *   adb shell pm grant com.sonukrmurmu.app android.permission.WRITE_SECURE_SETTINGS
 *
 * Without it every call is a no-op.
 */
object AccessibilityWatchdog {

    private const val TAG = "RepLockWatchdog"

    fun serviceComponent(context: Context): String =
        ComponentName(context, AppBlockerService::class.java).flattenToString()

    fun canSelfHeal(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun isServiceEnabled(context: Context): Boolean {
        val resolver = context.contentResolver
        val enabled = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        val services = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val mine = serviceComponent(context)
        val shortForm = ComponentName(context, AppBlockerService::class.java).flattenToShortString()
        val listed = services.split(':').any { it.equals(mine, true) || it.equals(shortForm, true) }
        return enabled && listed
    }

    /**
     * Puts RepLock back into ENABLED_ACCESSIBILITY_SERVICES (keeping every other service)
     * and turns accessibility on. Returns true if a repair was written.
     */
    fun heal(context: Context): Boolean {
        if (isServiceEnabled(context)) return false
        if (!canSelfHeal(context)) return false
        // Paused for a banking app / manual pause: AccessibilityPause restores it later.
        if (AccessibilityPause.shouldStayOff(context)) return false
        val resolver = context.contentResolver
        return try {
            val mine = serviceComponent(context)
            val shortForm = ComponentName(context, AppBlockerService::class.java).flattenToShortString()
            val existing = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty()
                .split(':')
                .filter { it.isNotBlank() && !it.equals(mine, true) && !it.equals(shortForm, true) }
            val updated = (existing + mine).joinToString(":")
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "accessibility service re-enabled")
            GuardService.start(context)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "self-heal failed", e)
            false
        }
    }
}
