package com.replock.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.rememberNavController
import com.replock.app.data.DailyReset
import com.replock.app.service.AccessibilityWatchdog
import com.replock.app.service.DeviceOwnerEnforcer
import com.replock.app.service.GuardService
import com.replock.app.ui.dashboard.DashboardViewModel
import com.replock.app.ui.navigation.RepLockNavGraph
import com.replock.app.ui.picker.AppPickerViewModel
import com.replock.app.ui.theme.RepLockTheme
import kotlinx.coroutines.launch

/**
 * Single-activity entry point for RepLock.
 * Uses Jetpack Compose for all UI rendering.
 */
class MainActivity : ComponentActivity() {

    override fun onResume() {
        super.onResume()
        // Foreground start is always allowed; keeps the guard alive after a ColorOS kill.
        GuardService.start(this)
        AccessibilityWatchdog.heal(this)
        lifecycleScope.launch {
            DailyReset.ensureDailyResetIfNeeded(this@MainActivity)
            DeviceOwnerEnforcer.syncAllPolicies(this@MainActivity)
        }
        DailyReset.scheduleNextMidnight(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Retrieve shared dependencies from Application
        val app = application as RepLockApplication

        // Create ViewModels with custom factory (manual DI for Phase 1)
        val factory = viewModelFactory {
            initializer {
                DashboardViewModel(app.timeBankRepository, app.applicationContext)
            }
            initializer {
                AppPickerViewModel(app.timeBankRepository, app.installedAppsProvider)
            }
        }

        val dashboardViewModel = ViewModelProvider(this, factory)[DashboardViewModel::class.java]
        val appPickerViewModel = ViewModelProvider(this, factory)[AppPickerViewModel::class.java]

        setContent {
            RepLockTheme {
                val navController = rememberNavController()
                RepLockNavGraph(
                    navController = navController,
                    dashboardViewModel = dashboardViewModel,
                    appPickerViewModel = appPickerViewModel
                )
            }
        }
    }
}
