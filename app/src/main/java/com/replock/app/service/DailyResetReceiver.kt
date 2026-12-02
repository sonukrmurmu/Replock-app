package com.replock.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import com.replock.app.data.DailyReset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Midnight / date change / boot / app update: resets the daily exercise levels,
 * re-applies every Device Owner policy (so a signed update takes effect on install)
 * and re-arms the midnight alarm.
 */
class DailyResetReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_MIDNIGHT = "com.replock.app.action.MIDNIGHT_RESET"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                val unlocked = app.getSystemService(UserManager::class.java)?.isUserUnlocked != false
                if (unlocked) {
                    DailyReset.ensureDailyResetIfNeeded(app)
                    DeviceOwnerEnforcer.syncAllPolicies(app)
                } else {
                    // LOCKED_BOOT_COMPLETED: storage is still encrypted, only re-apply DPM policies.
                    DeviceOwnerEnforcer.applyBasePolicies(app)
                }
                DailyReset.scheduleNextMidnight(app)
            } finally {
                pending.finish()
            }
        }
    }
}
