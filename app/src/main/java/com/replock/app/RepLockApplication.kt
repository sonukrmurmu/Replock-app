package com.replock.app

import android.app.Application
import com.replock.app.data.InstalledAppsProvider
import com.replock.app.data.TimeBankRepository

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

    override fun onCreate() {
        super.onCreate()
        timeBankRepository = TimeBankRepository(this)
        installedAppsProvider = InstalledAppsProvider(this)
    }
}
