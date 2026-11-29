package com.replock.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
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
}
