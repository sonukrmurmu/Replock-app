package com.replock.app.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.replock.app.RepLockApplication
import com.replock.app.service.DailyResetReceiver
import java.time.LocalDate
import java.time.ZoneId

/**
 * Entry points for the midnight reset of the progressive exercise levels
 * (see [TimeBankRepository.ensureDailyResetIfNeeded]) and its 00:00 alarm.
 */
object DailyReset {

    private const val TAG = "RepLockDailyReset"
    private const val MIDNIGHT_REQUEST_CODE = 4103

    /** Resets today's unlock count / stats if the local date has changed. */
    suspend fun ensureDailyResetIfNeeded(context: Context) {
        // DataStore lives in credential-encrypted storage: unavailable before first unlock.
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        try {
            (context.applicationContext as RepLockApplication).timeBankRepository.ensureDailyResetIfNeeded()
        } catch (e: Exception) {
            Log.w(TAG, "daily reset failed", e)
        }
    }

    /** Arms an exact alarm a few seconds after the next local midnight. */
    fun scheduleNextMidnight(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
            .toInstant().toEpochMilli() + 5_000L
        val pending = PendingIntent.getBroadcast(
            context,
            MIDNIGHT_REQUEST_CODE,
            Intent(context, DailyResetReceiver::class.java).setAction(DailyResetReceiver.ACTION_MIDNIGHT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarm.canScheduleExactAlarms()) {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "midnight alarm not allowed", e)
        }
    }
}
