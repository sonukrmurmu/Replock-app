package com.replock.app.service

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.replock.app.MainActivity
import com.replock.app.RepLockApplication
import kotlinx.coroutines.flow.first

/**
 * Fallback blocker for when the accessibility service isn't running (killed by ColorOS)
 * or the phone is in power-save / Super Power Saving mode.
 *
 * Reads the foreground app from UsageStats (needs "Usage access"), sends the user back
 * to RepLock if a blocked app is open with an empty Time Bank, and drains the Time Bank
 * while the accessibility service is down. Re-arms itself every 3.5 s with
 * `setAlarmClock` while the screen is on and protection is degraded.
 */
object PowerSaveGuard {

    private const val TAG = "RepLockPowerGuard"
    private const val INTERVAL_MS = 3_500L
    private const val LOOKBACK_MS = 10_000L
    private const val TICK_REQUEST_CODE = 4102

    @Volatile
    private var lastTickElapsedMs = 0L

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** True when the accessibility blocker can't be relied on. */
    fun isDegraded(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        return !AppBlockerService.isConnected || power?.isPowerSaveMode == true
    }

    /** One guard pass; then re-arms the alarm if still needed. */
    suspend fun tick(context: Context) {
        val power = context.getSystemService(PowerManager::class.java)
        val degraded = isDegraded(context)
        if (degraded && hasUsageAccess(context)) {
            try {
                enforce(context)
            } catch (e: Exception) {
                Log.w(TAG, "guard pass failed", e)
            }
        } else {
            lastTickElapsedMs = 0L
        }

        if (degraded && power?.isInteractive == true) schedule(context) else cancel(context)
    }

    private suspend fun enforce(context: Context) {
        val repo = (context.applicationContext as RepLockApplication).timeBankRepository
        val blocked = repo.blockedPackages.first()
        if (blocked.isEmpty()) return

        val foreground = currentForegroundPackage(context) ?: return
        if (foreground == context.packageName || foreground !in blocked) {
            lastTickElapsedMs = 0L
            return
        }

        val now = SystemClock.elapsedRealtime()
        var remaining = repo.earnedSeconds.first()
        // The accessibility service normally drains the bank; do it here while it is down.
        if (!AppBlockerService.isConnected && remaining > 0L) {
            val elapsedSec = if (lastTickElapsedMs == 0L) 0L
            else ((now - lastTickElapsedMs) / 1000L).coerceIn(0L, 10L)
            if (elapsedSec > 0L) remaining = repo.consumeSeconds(elapsedSec)
        }
        lastTickElapsedMs = now

        if (remaining <= 0L) {
            Log.i(TAG, "blocked app $foreground in foreground with empty bank")
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        }
    }

    private fun currentForegroundPackage(context: Context): String? {
        val usage = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val end = System.currentTimeMillis()
        val events = usage.queryEvents(end - LOOKBACK_MS, end) ?: return null
        val event = UsageEvents.Event()
        var lastPkg: String? = null
        val resumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == resumed) lastPkg = event.packageName
        }
        return lastPkg
    }

    fun schedule(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarm.canScheduleExactAlarms()) return
        try {
            alarm.setAlarmClock(
                AlarmManager.AlarmClockInfo(
                    System.currentTimeMillis() + INTERVAL_MS,
                    DeviceOwnerEnforcer.showIntent(context)
                ),
                tickIntent(context)
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "exact alarm not allowed", e)
        }
    }

    fun cancel(context: Context) {
        lastTickElapsedMs = 0L
        context.getSystemService(AlarmManager::class.java)?.cancel(tickIntent(context))
    }

    private fun tickIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            TICK_REQUEST_CODE,
            Intent(context, GuardEventReceiver::class.java).setAction(GuardEventReceiver.ACTION_GUARD_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
