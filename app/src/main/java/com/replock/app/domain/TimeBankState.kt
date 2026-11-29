package com.replock.app.domain

/**
 * Immutable snapshot of the Time Bank state for the UI layer.
 *
 * @property earnedSeconds Total available seconds in the bank.
 * @property blockedCount Number of apps currently on the blocklist.
 * @property dailyEarned Seconds earned today (resets daily).
 */
data class TimeBankState(
    val earnedSeconds: Long = 0L,
    val blockedCount: Int = 0,
    val dailyEarned: Long = 0L
)
