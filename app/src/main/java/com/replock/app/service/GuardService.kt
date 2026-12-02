package com.replock.app.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.replock.app.R
import com.replock.app.RepLockApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps RepLock alive on ColorOS and runs the 1.5 s guard loop while
 * the phone is unlocked (zero work while the screen is off or the keyguard is showing):
 *
 *  1. Blocked app in the foreground → cancel any accessibility cooldown, switch accessibility
 *     back on, drain the Time Bank while accessibility is still down, suspend at 0.
 *  2. Sensitive (banking / UPI) app in the foreground → refresh the cooldown, keep it off.
 *  3. Anything else → stop draining; switch accessibility back on once the 10-minute cooldown
 *     and any manual pause are over.
 */
class GuardService : Service() {

    companion object {
        private const val TAG = "RepLockGuardService"
        private const val CHANNEL_ID = "replock_guard"
        private const val NOTIFICATION_ID = 4100
        private const val TICK_MS = 1_500L

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GuardService::class.java))
            } catch (e: Exception) {
                // Android 12+ refuses background FGS starts outside the allowed cases.
                Log.w(TAG, "could not start guard service", e)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private val tracker = ForegroundAppTracker()

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            GuardEventReceiver.handle(context, intent.action)
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> stopLoop()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> startLoopIfUnlocked()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(this, eventReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        GuardEventReceiver.handle(this, GuardEventReceiver.ACTION_GUARD_TICK)
        startLoopIfUnlocked()
        return START_STICKY
    }

    private fun isUnlockedAndOn(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        return power?.isInteractive != false && keyguard?.isKeyguardLocked != true
    }

    private fun startLoopIfUnlocked() {
        if (!isUnlockedAndOn() || loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive && isUnlockedAndOn()) {
                try {
                    tick()
                } catch (e: Exception) {
                    Log.w(TAG, "guard tick failed", e)
                }
                delay(TICK_MS)
            }
            FallbackDrain.tick(this@GuardService, blockedAppActive = false)
        }
    }

    private fun stopLoop() {
        loopJob?.cancel()
        loopJob = null
        tracker.reset()
        scope.launch { FallbackDrain.tick(this@GuardService, blockedAppActive = false) }
    }

    private suspend fun tick() {
        val ctx = this
        if (!PowerSaveGuard.hasUsageAccess(ctx)) {
            // Can't see the foreground app: only the time-based restore works.
            AccessibilityPause.restoreIfDue(ctx)
            return
        }
        val active = tracker.activeResumedPackages(ctx)
        val repo = (application as RepLockApplication).timeBankRepository
        val blocked = repo.blockedPackages.first()

        // Case 1 — blocked app visible (full screen, split screen or floating window).
        if (active.any { it in blocked }) {
            AccessibilityPause.cancelForBlockedApp(ctx)
            val remaining = FallbackDrain.tick(ctx, blockedAppActive = true)
            if (remaining <= 0L) DeviceOwnerEnforcer.applySuspension(ctx, blocked, 0L)
            return
        }
        FallbackDrain.tick(ctx, blockedAppActive = false)

        // Case 2 — banking / UPI app visible: keep accessibility off, refresh the cooldown.
        val sensitive = SensitiveAppDetector.getSensitivePackages(ctx)
        val sensitiveActive = active.firstOrNull { it in sensitive }
        if (sensitiveActive != null) {
            AccessibilityPause.onSensitiveSeen(ctx, sensitiveActive)
            return
        }

        // Case 3 — Home, Recents, closed, or a normal app.
        AccessibilityPause.restoreIfDue(ctx)
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Blocker guard", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Keeps RepLock's blocker running"
                setShowBadge(false)
            }
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("RepLock guard active")
            .setContentText("Blocked apps stay blocked, even in power saving mode")
            .setContentIntent(DeviceOwnerEnforcer.showIntent(this))
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        try {
            unregisterReceiver(eventReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }
}
