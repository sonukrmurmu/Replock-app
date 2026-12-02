package com.replock.app.service

import android.content.Context
import android.os.SystemClock
import com.replock.app.RepLockApplication

/**
 * Drains the Time Bank while a blocked app is open and the accessibility service (which
 * normally drains it) isn't connected. Shared by [GuardService] and [PowerSaveGuard] with one
 * monotonic clock, so two callers never double-count the same time.
 */
object FallbackDrain {

    private const val MAX_STEP_MS = 5_000L

    private var lastElapsedMs = 0L
    private var carryMs = 0L

    /** Call on every guard tick. Returns the remaining balance in seconds. */
    suspend fun tick(context: Context, blockedAppActive: Boolean): Long {
        val repo = (context.applicationContext as RepLockApplication).timeBankRepository
        val now = SystemClock.elapsedRealtime()
        val seconds: Long
        synchronized(this) {
            if (!blockedAppActive || AppBlockerService.isConnected) {
                lastElapsedMs = 0L
                carryMs = 0L
                seconds = 0L
            } else {
                val delta = if (lastElapsedMs == 0L) 0L else (now - lastElapsedMs).coerceIn(0L, MAX_STEP_MS)
                lastElapsedMs = now
                carryMs += delta
                seconds = carryMs / 1000L
                carryMs %= 1000L
            }
        }
        return if (seconds > 0L) repo.consumeSeconds(seconds) else repo.currentEarnedSeconds()
    }
}
