package com.replock.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.replock.app.data.DailyReset
import com.replock.app.data.InstalledAppsProvider
import com.replock.app.data.TimeBankRepository
import com.replock.app.service.AccessibilityWatchdog
import com.replock.app.service.DeviceOwnerEnforcer
import com.replock.app.service.SensitiveAppDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Application-level singleton provider for shared dependencies.
 *
 * Provides [TimeBankRepository] and [InstalledAppsProvider] instances
 * that survive activity recreation. In a larger app these would come
 * from a DI framework; for Phase 1 simplicity, manual construction is used.
 */
class RepLockApplication : Application() {

    /** Single instance of the Time Bank repository backed by DataStore. */
    lateinit var timeBankRepository: TimeBankRepository
        private set

    /** Provider for querying installed apps from PackageManager. */
    lateinit var installedAppsProvider: InstalledAppsProvider
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        timeBankRepository = TimeBankRepository(this)
        installedAppsProvider = InstalledAppsProvider(this)

        AccessibilityWatchdog.heal(this)
        DeviceOwnerEnforcer.applyBasePolicies(this)
        DailyReset.scheduleNextMidnight(this)

        // DataStore is in credential-encrypted storage: wait for the first unlock after boot.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != false) {
            startSuspensionSync()
        } else {
            ContextCompat.registerReceiver(
                this,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        unregisterReceiver(this)
                        startSuspensionSync()
                    }
                },
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    /**
     * Device Owner only (each call is a no-op otherwise): keep OS-level suspension in step
     * with blocklist changes and with the Time Bank emptying / being refilled.
     */
    private fun startSuspensionSync() {
        // Blocked apps are never treated as sensitive (no accessibility pause for them).
        appScope.launch {
            timeBankRepository.blockedPackages.collect {
                SensitiveAppDetector.onBlockedPackagesChanged(this@RepLockApplication, it)
            }
        }
        appScope.launch {
            DailyReset.ensureDailyResetIfNeeded(this@RepLockApplication)
            combine(timeBankRepository.blockedPackages, timeBankRepository.earnedSeconds) { blocked, earned ->
                blocked to earned
            }
                .distinctUntilChangedBy { (blocked, earned) -> blocked to (earned > 0L) }
                .collect { (blocked, earned) ->
                    DeviceOwnerEnforcer.applySuspension(this@RepLockApplication, blocked, earned)
                }
        }
    }
}
