package com.replock.app.service

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.replock.app.MainActivity
import com.replock.app.RepLockApplication
import kotlinx.coroutines.flow.first

/**
 * Extra enforcement that only works when RepLock is the **Device Owner**.
 *
 * Every public entry point returns immediately unless
 * `dpm.isDeviceOwnerApp(packageName)` is true, so the app behaves exactly as before
 * until the user activates Device Owner by hand with:
 *
 *   adb shell dpm set-device-owner com.sonukrmurmu.app/com.replock.app.service.RepLockDeviceAdminReceiver
 *
 * When active:
 *  - RepLock itself can't be uninstalled (per-package block; other apps uninstall normally).
 *  - Blocked apps are suspended (greyed out) at OS level while the Time Bank is empty,
 *    which keeps working even in Super Power Saving mode where accessibility may stop.
 *  - CAMERA and POST_NOTIFICATIONS are granted automatically.
 *
 * Way out: [releaseDeviceOwner] (Dashboard → "Release Device Owner", gated behind a workout).
 * Safe Mode does NOT remove a Device Owner.
 */
object DeviceOwnerEnforcer {

    private const val TAG = "RepLockOwner"
    private const val PREFS = "device_owner_enforcer"
    private const val KEY_SUSPENDED = "suspended_packages"
    private const val RESUSPEND_REQUEST_CODE = 4101

    /** Never suspended, even if the user put them on the blocklist. */
    private val criticalPackages = setOf(
        "com.android.settings",
        "com.android.dialer",
        "com.android.mms",
        "com.android.phone",
        "com.android.systemui",
        "com.android.contacts",
        "com.google.android.dialer",
        "com.google.android.apps.messaging",
        "com.android.emergency",
        "com.android.server.telecom"
    )

    private fun dpm(context: Context): DevicePolicyManager? =
        context.getSystemService(DevicePolicyManager::class.java)

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context)?.isDeviceOwnerApp(context.packageName) == true

    /** Uninstall block + runtime permission grants. Safe to call any time. */
    fun applyBasePolicies(context: Context) {
        val dpm = dpm(context) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = RepLockDeviceAdminReceiver.component(context)
        try {
            // Only RepLock — no global DISALLOW_UNINSTALL_APPS restriction.
            dpm.setUninstallBlocked(admin, context.packageName, true)

            val grants = buildList {
                add(Manifest.permission.CAMERA)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            for (permission in grants) {
                dpm.setPermissionGrantState(
                    admin,
                    context.packageName,
                    permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "applyBasePolicies failed", e)
        }
    }

    /**
     * Suspends the blocklist while the Time Bank is empty and lifts the suspension
     * while there is earned time. Packages removed from the blocklist are unsuspended.
     */
    suspend fun syncSuspendedPackages(context: Context) {
        val dpm = dpm(context) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val repo = (context.applicationContext as RepLockApplication).timeBankRepository
        val blocked = repo.blockedPackages.first()
        val earnedSeconds = repo.earnedSeconds.first()
        applySuspension(context, blocked, earnedSeconds)
    }

    /** Same as [syncSuspendedPackages] with values the caller already has. */
    fun applySuspension(context: Context, blocked: Set<String>, earnedSeconds: Long) {
        val dpm = dpm(context) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = RepLockDeviceAdminReceiver.component(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val targets = blocked
            .filterNot { it in criticalPackages || it == context.packageName }
            .filterNot { it in AppBlockerService.powerSavingPackages }
            .toSet()
        val previouslySuspended = prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty()
        val locked = earnedSeconds <= 0L

        try {
            // Anything no longer on the blocklist gets released.
            val released = previouslySuspended - targets
            if (released.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, released.toTypedArray(), false)
            }

            if (targets.isNotEmpty()) {
                val failed = dpm.setPackagesSuspended(admin, targets.toTypedArray(), locked)
                if (failed.isNotEmpty()) Log.w(TAG, "could not (un)suspend: ${failed.joinToString()}")
            }
            prefs.edit()
                .putStringSet(KEY_SUSPENDED, if (locked) targets else emptySet())
                .apply()
        } catch (e: SecurityException) {
            Log.w(TAG, "setPackagesSuspended failed", e)
        }

        if (locked) cancelResuspendAlarm(context) else scheduleResuspendAlarm(context, earnedSeconds)
    }

    /**
     * The Time Bank only drains while a blocked app is open, so the earliest possible
     * expiry is now + earnedSeconds. At that point the alarm re-syncs (and reschedules
     * itself if time is left).
     */
    private fun scheduleResuspendAlarm(context: Context, earnedSeconds: Long) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarm.canScheduleExactAlarms()) return
        val triggerAt = System.currentTimeMillis() + earnedSeconds.coerceAtLeast(5L) * 1000L
        try {
            alarm.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAt, showIntent(context)),
                resuspendIntent(context)
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "re-suspend alarm not allowed", e)
        }
    }

    private fun cancelResuspendAlarm(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(resuspendIntent(context))
    }

    private fun resuspendIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            RESUSPEND_REQUEST_CODE,
            Intent(context, GuardEventReceiver::class.java).setAction(GuardEventReceiver.ACTION_RESUSPEND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    internal fun showIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * Escape hatch: unsuspends everything, allows uninstalling RepLock again and gives up
     * Device Owner. Returns true if RepLock is no longer Device Owner afterwards.
     */
    fun releaseDeviceOwner(context: Context): Boolean {
        val dpm = dpm(context) ?: return false
        if (!dpm.isDeviceOwnerApp(context.packageName)) return true
        val admin = RepLockDeviceAdminReceiver.component(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return try {
            val suspended = prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty()
            if (suspended.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, suspended.toTypedArray(), false)
            }
            prefs.edit().remove(KEY_SUSPENDED).apply()
            cancelResuspendAlarm(context)
            dpm.setUninstallBlocked(admin, context.packageName, false)
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(context.packageName)
            !dpm.isDeviceOwnerApp(context.packageName)
        } catch (e: SecurityException) {
            Log.w(TAG, "releaseDeviceOwner failed", e)
            false
        }
    }
}
