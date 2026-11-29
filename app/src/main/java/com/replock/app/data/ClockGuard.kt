package com.replock.app.data

import android.content.Context
import android.provider.Settings

/**
 * Guards against the "change the phone clock" bypass.
 *
 * The unblock window (2:00–2:30 PM) and the daily emergency pass both depend on
 * the wall clock. If the user can set the time or time zone by hand, they can
 * jump straight into the window or get a new emergency pass every few seconds.
 *
 * Time-based privileges are therefore only granted while BOTH "Set time
 * automatically" and "Set time zone automatically" are switched on, so the
 * clock comes from the network and can't be moved manually.
 */
object ClockGuard {

    fun isClockTrusted(context: Context): Boolean {
        val resolver = context.contentResolver
        val autoTime = Settings.Global.getInt(resolver, Settings.Global.AUTO_TIME, 0) == 1
        val autoZone = Settings.Global.getInt(resolver, Settings.Global.AUTO_TIME_ZONE, 0) == 1
        return autoTime && autoZone
    }
}
