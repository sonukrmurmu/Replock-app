package com.replock.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * DataStore-backed repository for the Time Bank.
 *
 * This is the single source of truth for earned screen time and the app blocklist.
 * Designed to be safely readable/writable from both the UI layer and (in Phase 2)
 * a background AccessibilityService.
 *
 * Uses Jetpack DataStore Preferences for atomic, coroutine-friendly persistence.
 */

/**
 * Today's workout log and streak, shown on the home screen.
 *
 * @property unlocksToday Goal unlocks completed today (drives the escalating cost).
 * @property todayTotalReps Reps of any exercise completed today.
 * @property todayPlankSeconds Seconds of valid plank hold today.
 * @property currentStreakDays Consecutive days with at least one unlock (0 if broken).
 */
data class DailyFitnessStats(
    val unlocksToday: Int = 0,
    val todayTotalReps: Int = 0,
    val todayPlankSeconds: Int = 0,
    val currentStreakDays: Int = 0
)

// Top-level extension property — creates a single DataStore instance per process
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "time_bank")

class TimeBankRepository(private val context: Context) {

    companion object {
        /**
         * Apps can be added to the blocklist anytime, but can ONLY be removed
         * during the daily 2:00 PM – 2:30 PM local time window.
         *
         * The window never opens while the clock can be changed by hand
         * (see [ClockGuard]) — otherwise setting the time to 2:00 PM is a bypass.
         */
        fun isUnblockWindowOpen(context: Context): Boolean {
            if (!ClockGuard.isClockTrusted(context)) return false
            val now = LocalTime.now()
            val start = LocalTime.of(14, 0)
            val end = LocalTime.of(14, 30)
            return !now.isBefore(start) && now.isBefore(end)
        }
    }

    // ── Preference Keys ────────────────────────────────────────────────
    private object Keys {
        val EARNED_SECONDS = longPreferencesKey("earned_seconds")
        val BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
        val DAILY_EARNED_SECONDS = longPreferencesKey("daily_earned_seconds")
        val DAILY_EARNED_DATE = stringPreferencesKey("daily_earned_date")
        val LAST_EMERGENCY_DATE = stringPreferencesKey("last_emergency_date")

        // Fitness log (all reset together when the stats date changes)
        val STATS_DATE = stringPreferencesKey("stats_date")
        val UNLOCKS_TODAY = intPreferencesKey("unlocks_today")
        val TODAY_TOTAL_REPS = intPreferencesKey("today_total_reps")
        val TODAY_PLANK_SECONDS = intPreferencesKey("today_plank_seconds")
        val STREAK_DAYS = intPreferencesKey("current_streak_days")
        val LAST_STREAK_DATE = stringPreferencesKey("last_streak_date")
    }

    private val dateFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    // ── Exposed Flows ──────────────────────────────────────────────────

    val isEmergencyAvailableToday: Flow<Boolean> = context.dataStore.data.map { prefs ->
        val lastDate = prefs[Keys.LAST_EMERGENCY_DATE]
        lastDate != LocalDate.now().toString() && ClockGuard.isClockTrusted(context)
    }

    /** Total earned seconds available in the Time Bank. Never goes below 0. */
    val earnedSeconds: Flow<Long> = context.dataStore.data.map { prefs ->
        (prefs[Keys.EARNED_SECONDS] ?: 0L).coerceAtLeast(0L)
    }

    /** Set of package names the user has chosen to block. */
    val blockedPackages: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.BLOCKED_PACKAGES] ?: emptySet()
    }

    /**
     * Total seconds earned today. Automatically resets when the local calendar
     * date changes (compared against the stored date stamp).
     */
    val dailyEarnedLog: Flow<Long> = context.dataStore.data.map { prefs ->
        val storedDate = prefs[Keys.DAILY_EARNED_DATE] ?: ""
        val today = LocalDate.now().format(dateFormatter)
        if (storedDate == today) {
            prefs[Keys.DAILY_EARNED_SECONDS] ?: 0L
        } else {
            0L // Date changed — the counter has logically reset
        }
    }

    // ── Mutation Functions ──────────────────────────────────────────────

    /**
     * Adds the given number of seconds to the Time Bank balance and updates
     * the daily earned log. If the date has rolled over, the daily counter
     * resets before adding.
     */
    suspend fun addEarnedSeconds(seconds: Long) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.EARNED_SECONDS] ?: 0L
            prefs[Keys.EARNED_SECONDS] = (current + seconds).coerceAtLeast(0L)

            // Update daily log with date-change detection
            val today = LocalDate.now().format(dateFormatter)
            val storedDate = prefs[Keys.DAILY_EARNED_DATE] ?: ""
            val currentDaily = if (storedDate == today) {
                prefs[Keys.DAILY_EARNED_SECONDS] ?: 0L
            } else {
                0L
            }
            prefs[Keys.DAILY_EARNED_SECONDS] = currentDaily + seconds
            prefs[Keys.DAILY_EARNED_DATE] = today
        }
    }

    /** Current Time Bank balance in seconds (one-shot read). */
    suspend fun currentEarnedSeconds(): Long = earnedSeconds.first()

    /**
     * Decrements the Time Bank by 1 second, clamped to 0.
     * Called by the blocker service (Phase 2) once per second during allowed usage.
     */
    suspend fun consumeSecond() {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.EARNED_SECONDS] ?: 0L
            prefs[Keys.EARNED_SECONDS] = (current - 1).coerceAtLeast(0L)
        }
    }

    /**
     * Decrements the Time Bank by [seconds] atomically, clamped to 0.
     * Returns the new remaining balance in seconds.
     */
    suspend fun consumeSeconds(seconds: Long): Long {
        if (seconds <= 0L) return 0L
        var remaining = 0L
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.EARNED_SECONDS] ?: 0L
            remaining = (current - seconds).coerceAtLeast(0L)
            prefs[Keys.EARNED_SECONDS] = remaining
        }
        return remaining
    }

    /**
     * Adds or removes a package from the blocklist.
     *
     * @param packageName The app's package name (e.g., "com.instagram.android").
     * @param isBlocked True to add to blocklist, false to remove.
     */
    suspend fun toggleBlockedApp(packageName: String, isBlocked: Boolean) {
        if (!isBlocked && !isUnblockWindowOpen(context)) {
            return // Unblocking is locked outside 2:00 PM – 2:30 PM
        }
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.BLOCKED_PACKAGES] ?: emptySet()
            prefs[Keys.BLOCKED_PACKAGES] = if (isBlocked) {
                current + packageName
            } else {
                current - packageName
            }
        }
    }

    /**
     * Grants a one-time 5-minute (300s) emergency pass per calendar day.
     * Returns true if granted, false if already used today.
     */
    suspend fun useEmergencyPass(): Boolean {
        // Changing the date by hand would otherwise give unlimited passes.
        if (!ClockGuard.isClockTrusted(context)) return false
        val today = LocalDate.now().toString()
        var granted = false
        context.dataStore.edit { prefs ->
            val lastDate = prefs[Keys.LAST_EMERGENCY_DATE]
            if (lastDate != today) {
                prefs[Keys.LAST_EMERGENCY_DATE] = today
                val current = prefs[Keys.EARNED_SECONDS] ?: 0L
                prefs[Keys.EARNED_SECONDS] = current + 300L
                granted = true
            }
        }
        return granted
    }

    // ── Fitness Log & Escalating Unlock Cost ────────────────────────────

    /**
     * True if the stored daily counters belong to an earlier day and should reset.
     *
     * Only resets when the clock is trusted (automatic date & time on, see [ClockGuard])
     * and the date moved FORWARD; otherwise moving the date by hand would reset the
     * escalating unlock cost.
     */
    private fun isNewStatsDay(prefs: Preferences, today: LocalDate): Boolean {
        val stored = prefs[Keys.STATS_DATE]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: return true
        return today.isAfter(stored) && ClockGuard.isClockTrusted(context)
    }

    val fitnessStats: Flow<DailyFitnessStats> = context.dataStore.data.map { prefs ->
        val today = LocalDate.now()
        val newDay = isNewStatsDay(prefs, today)
        val lastStreak = prefs[Keys.LAST_STREAK_DATE]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val streakAlive = lastStreak != null && !lastStreak.isBefore(today.minusDays(1))
        DailyFitnessStats(
            unlocksToday = if (newDay) 0 else prefs[Keys.UNLOCKS_TODAY] ?: 0,
            todayTotalReps = if (newDay) 0 else prefs[Keys.TODAY_TOTAL_REPS] ?: 0,
            todayPlankSeconds = if (newDay) 0 else prefs[Keys.TODAY_PLANK_SECONDS] ?: 0,
            currentStreakDays = if (streakAlive) prefs[Keys.STREAK_DAYS] ?: 0 else 0
        )
    }

    /** Resets the daily counters inside an edit block when the day has rolled over. */
    private fun rollStatsDay(prefs: MutablePreferences) {
        val today = LocalDate.now()
        if (isNewStatsDay(prefs, today)) {
            prefs[Keys.STATS_DATE] = today.format(dateFormatter)
            prefs[Keys.UNLOCKS_TODAY] = 0
            prefs[Keys.TODAY_TOTAL_REPS] = 0
            prefs[Keys.TODAY_PLANK_SECONDS] = 0
        }
    }

    /**
     * Midnight reset for the progressive exercise levels.
     *
     * STATS_DATE is the `lastResetDate` (YYYY-MM-DD) and UNLOCKS_TODAY the 0-indexed
     * `dailyUnlockCount`. When the local date has moved past it, the unlock count goes back
     * to 0 (next goal is the base level again), today's reps / plank / earned-today reset,
     * and today's date is stored. The emergency pass is per-date already, so it resets too.
     * Earned Time Bank minutes are kept. Uses the same [ClockGuard] check as before.
     */
    suspend fun ensureDailyResetIfNeeded() {
        val today = LocalDate.now()
        val stored = context.dataStore.data.first()
        if (!isNewStatsDay(stored, today)) return
        context.dataStore.edit { prefs ->
            rollStatsDay(prefs)
            val todayStr = today.format(dateFormatter)
            if (prefs[Keys.DAILY_EARNED_DATE] != todayStr) {
                prefs[Keys.DAILY_EARNED_SECONDS] = 0L
                prefs[Keys.DAILY_EARNED_DATE] = todayStr
            }
        }
    }

    suspend fun recordReps(count: Int) {
        if (count <= 0) return
        context.dataStore.edit { prefs ->
            rollStatsDay(prefs)
            prefs[Keys.TODAY_TOTAL_REPS] = (prefs[Keys.TODAY_TOTAL_REPS] ?: 0) + count
        }
    }

    suspend fun recordPlankSeconds(seconds: Int) {
        if (seconds <= 0) return
        context.dataStore.edit { prefs ->
            rollStatsDay(prefs)
            prefs[Keys.TODAY_PLANK_SECONDS] = (prefs[Keys.TODAY_PLANK_SECONDS] ?: 0) + seconds
        }
    }

    /**
     * Records one completed goal: adds [rewardSeconds] to the Time Bank (and daily earned
     * log), increments unlocksToday and updates the streak, all in one atomic edit.
     * Returns the new unlocksToday.
     */
    suspend fun completeUnlock(rewardSeconds: Long): Int {
        var unlocks = 0
        context.dataStore.edit { prefs ->
            rollStatsDay(prefs)
            val today = LocalDate.now()

            val current = prefs[Keys.EARNED_SECONDS] ?: 0L
            prefs[Keys.EARNED_SECONDS] = (current + rewardSeconds).coerceAtLeast(0L)
            val todayStr = today.format(dateFormatter)
            val dailyEarned = if (prefs[Keys.DAILY_EARNED_DATE] == todayStr) {
                prefs[Keys.DAILY_EARNED_SECONDS] ?: 0L
            } else 0L
            prefs[Keys.DAILY_EARNED_SECONDS] = dailyEarned + rewardSeconds
            prefs[Keys.DAILY_EARNED_DATE] = todayStr

            unlocks = (prefs[Keys.UNLOCKS_TODAY] ?: 0) + 1
            prefs[Keys.UNLOCKS_TODAY] = unlocks

            val lastStreak = prefs[Keys.LAST_STREAK_DATE]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            when {
                lastStreak == today -> Unit // already counted today
                lastStreak == today.minusDays(1) ->
                    prefs[Keys.STREAK_DAYS] = (prefs[Keys.STREAK_DAYS] ?: 0) + 1
                else -> prefs[Keys.STREAK_DAYS] = 1
            }
            prefs[Keys.LAST_STREAK_DATE] = todayStr
        }
        return unlocks
    }
}
