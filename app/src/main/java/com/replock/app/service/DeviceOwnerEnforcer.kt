package com.replock.app.service

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.telecom.TelecomManager
import android.util.Log
import com.replock.app.MainActivity
import com.replock.app.RepLockApplication
import kotlinx.coroutines.flow.first

/**
 * Extra enforcement that only works when RepLock is the **Device Owner**.
 *
 * Every entry point returns immediately unless `dpm.isDeviceOwnerApp(packageName)`
 * is true, so the app behaves exactly as before until Device Owner is activated with:
 *
 *   adb shell dpm set-device-owner com.sonukrmurmu.app/com.replock.app.service.RepLockDeviceAdminReceiver
 *
 * PERMANENT: RepLock never gives up Device Owner. The only way out is a factory reset.
 * Safe Mode, Developer Options and USB debugging are deliberately left untouched.
 */
object DeviceOwnerEnforcer {

    private const val TAG = "RepLockOwner"
    private const val PREFS = "device_owner_enforcer"
    private const val KEY_SUSPENDED = "suspended_packages"
    private const val RESUSPEND_REQUEST_CODE = 4101

    /** Hard-coded packages that may NEVER be suspended, even if blocklisted. */
    private val criticalPackages = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.android.dialer",
        "com.android.mms",
        "com.android.phone",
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

    /** Runs one DPM call; a failure (e.g. a ColorOS quirk) is logged and never aborts the rest. */
    private inline fun safely(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
        }
    }

    /** Applies every Device Owner policy, then re-syncs package suspension. */
    suspend fun syncAllPolicies(context: Context) {
        applyBasePolicies(context)
        syncSuspendedPackages(context)
    }

    /** Uninstall/force-stop lock, user + clock restrictions, permission grants. */
    fun applyBasePolicies(context: Context) {
        val dpm = dpm(context) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = RepLockDeviceAdminReceiver.component(context)
        val pkg = context.packageName

        safely("setUninstallBlocked") { dpm.setUninstallBlocked(admin, pkg, true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Greys out Force stop and Clear storage/data for RepLock in Settings.
            safely("setUserControlDisabledPackages") { dpm.setUserControlDisabledPackages(admin, listOf(pkg)) }
        }
        safely("DISALLOW_ADD_USER") { dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER) }

        // Clock control: automatic network time + time zone, manual changes locked.
        safely("DISALLOW_CONFIG_DATE_TIME") { dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            safely("setAutoTimeEnabled") { dpm.setAutoTimeEnabled(admin, true) }
            safely("setAutoTimeZoneEnabled") { dpm.setAutoTimeZoneEnabled(admin, true) }
        }

        // Anti-brick: Safe Mode must always stay reachable.
        safely("clear DISALLOW_SAFE_BOOT") { dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT) }

        safely("setLockTaskPackages") { dpm.setLockTaskPackages(admin, arrayOf(pkg)) }
        safely("setOrganizationName") { dpm.setOrganizationName(admin, "RepLock") }

        // Non-sensor runtime permissions only; CAMERA keeps its normal prompt.
        val declared = declaredPermissions(context)
        val grants = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACTIVITY_RECOGNITION)
        }.filter { it in declared }
        for (permission in grants) {
            safely("grant $permission") {
                dpm.setPermissionGrantState(admin, pkg, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
        }
    }

    private fun declaredPermissions(context: Context): Set<String> = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
        info.requestedPermissions?.toSet().orEmpty()
    } catch (_: Exception) {
        emptySet()
    }

    /** Default launcher + default dialer: never suspended. */
    private fun dynamicSafePackages(context: Context): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.resolveActivity(
                    home, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved?.activityInfo?.packageName?.let { result.add(it) }
        } catch (_: Exception) {
        }
        try {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.let { result.add(it) }
        } catch (_: Exception) {
        }
        return result
    }

    /** Blocked apps that may be suspended (anti-brick safety set removed). */
    fun suspendTargets(context: Context, blocked: Set<String>): Set<String> {
        val neverSuspend = criticalPackages + dynamicSafePackages(context) +
            AppBlockerService.powerSavingPackages + context.packageName
        return blocked.filterNot { it in neverSuspend }.toSet()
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

        val targets = suspendTargets(context, blocked)
        val previouslySuspended = prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty()
        val locked = earnedSeconds <= 0L

        // Anything no longer on the blocklist (or now on the safe list) gets released.
        val released = previouslySuspended - targets
        if (released.isNotEmpty()) {
            safely("unsuspend released") { dpm.setPackagesSuspended(admin, released.toTypedArray(), false) }
        }
        if (targets.isNotEmpty()) {
            safely("setPackagesSuspended($locked)") {
                val failed = dpm.setPackagesSuspended(admin, targets.toTypedArray(), locked)
                if (failed.isNotEmpty()) Log.w(TAG, "could not (un)suspend: ${failed.joinToString()}")
            }
        }
        prefs.edit().putStringSet(KEY_SUSPENDED, if (locked) targets else emptySet()).apply()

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
        // Exact backup alarm: at the earliest possible expiry it re-checks the balance and
        // suspends the blocklist directly if the Time Bank is empty.
        safely("re-suspend alarm") {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, resuspendIntent(context))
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
}
