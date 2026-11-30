package com.replock.app.service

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

/**
 * Small foreground service that keeps RepLock's process alive on ColorOS and listens for
 * screen on/off, unlock and power-save changes (these broadcasts only reach receivers
 * registered at runtime).
 */
class GuardService : Service() {

    companion object {
        private const val TAG = "RepLockGuardService"
        private const val CHANNEL_ID = "replock_guard"
        private const val NOTIFICATION_ID = 4100

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GuardService::class.java))
            } catch (e: Exception) {
                // Android 12+ refuses background FGS starts outside the allowed cases.
                Log.w(TAG, "could not start guard service", e)
            }
        }
    }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            GuardEventReceiver.handle(context, intent.action)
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
        return START_STICKY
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
        try {
            unregisterReceiver(eventReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }
}
