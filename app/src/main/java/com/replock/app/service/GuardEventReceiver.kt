package com.replock.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles system events (boot, update, screen, unlock, power-save changes) and RepLock's
 * own guard alarms. Registered statically in the manifest and dynamically by [GuardService]
 * (screen on/off and power-save changes are only delivered to dynamic receivers).
 */
class GuardEventReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_GUARD_TICK = "com.replock.app.action.GUARD_TICK"
        const val ACTION_RESUSPEND = "com.replock.app.action.RESUSPEND"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Runs the full guard pass for [action]. Shared by the static and dynamic receiver. */
        fun handle(context: Context, action: String?, onDone: () -> Unit = {}) {
            val app = context.applicationContext
            if (action == Intent.ACTION_SCREEN_OFF) {
                PowerSaveGuard.cancel(app)
                onDone()
                return
            }
            AccessibilityWatchdog.heal(app)
            when (action) {
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED -> {
                    DeviceOwnerEnforcer.applyBasePolicies(app)
                    GuardService.start(app)
                }
                Intent.ACTION_USER_PRESENT,
                Intent.ACTION_SCREEN_ON,
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> GuardService.start(app)
            }
            scope.launch {
                try {
                    if (action != ACTION_GUARD_TICK) DeviceOwnerEnforcer.syncSuspendedPackages(app)
                    if (action != ACTION_RESUSPEND) PowerSaveGuard.tick(app)
                } finally {
                    onDone()
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        handle(context, intent.action) { pending.finish() }
    }
}
