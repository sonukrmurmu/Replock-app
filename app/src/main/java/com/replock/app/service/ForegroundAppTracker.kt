package com.replock.app.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * State-accurate foreground tracking from UsageStats.
 *
 * Replays usage events in order to keep [activeResumedPackages]:
 *  - ACTIVITY_RESUMED adds a package (new open, resume from Recents, split-screen / floating window),
 *  - ACTIVITY_PAUSED / ACTIVITY_STOPPED removes it (Home, Recents, close).
 *
 * The first read looks back 60 s, or 1 h when the last minute had no events, so a long session
 * in one app is still seen. Later reads continue from where the last one ended.
 */
class ForegroundAppTracker {

    private val active = linkedSetOf<String>()
    private var lastQueryEnd = 0L

    @Synchronized
    fun activeResumedPackages(context: Context): Set<String> {
        val usage = context.getSystemService(UsageStatsManager::class.java) ?: return active.toSet()
        val now = System.currentTimeMillis()
        if (lastQueryEnd == 0L || now - lastQueryEnd > 3_600_000L) {
            active.clear()
            if (!replay(context, usage, now - 60_000L, now)) replay(context, usage, now - 3_600_000L, now)
        } else {
            replay(context, usage, lastQueryEnd, now)
        }
        lastQueryEnd = now
        return active.toSet()
    }

    @Synchronized
    fun reset() {
        active.clear()
        lastQueryEnd = 0L
    }

    /** Applies events in [begin, end); returns true if any relevant event was seen. */
    private fun replay(context: Context, usage: UsageStatsManager, begin: Long, end: Long): Boolean {
        val events = usage.queryEvents(begin, end) ?: return false
        val ignored = ignoredPackages(context)
        val event = UsageEvents.Event()
        var any = false
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            if (pkg in ignored) continue
            when {
                isResumed(event.eventType) -> { active.add(pkg); any = true }
                isPausedOrStopped(event.eventType) -> { active.remove(pkg); any = true }
            }
        }
        return any
    }

    private fun isResumed(type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            type == UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            type == UsageEvents.Event.MOVE_TO_FOREGROUND
        }

    private fun isPausedOrStopped(type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            type == UsageEvents.Event.ACTIVITY_PAUSED || type == UsageEvents.Event.ACTIVITY_STOPPED
        } else {
            @Suppress("DEPRECATION")
            type == UsageEvents.Event.MOVE_TO_BACKGROUND
        }

    /** "android", System UI and the current keyboard never count as the foreground app. */
    private fun ignoredPackages(context: Context): Set<String> {
        val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
        return setOfNotNull("android", "com.android.systemui", ime)
    }
}
