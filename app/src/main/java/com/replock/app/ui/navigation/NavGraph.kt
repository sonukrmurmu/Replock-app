package com.replock.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.replock.app.ui.dashboard.DashboardScreen
import com.replock.app.ui.dashboard.DashboardViewModel
import com.replock.app.ui.picker.AppPickerScreen
import com.replock.app.ui.picker.AppPickerViewModel
import com.replock.app.ui.workout.WorkoutScreen

/** Navigation route constants. */
object Routes {
    const val DASHBOARD = "dashboard"
    const val APP_PICKER = "app_picker"
    const val WORKOUT = "workout"
}

/**
 * Top-level navigation graph for RepLock.
 * Phase 1 has two destinations: Dashboard and App Picker.
 * Phase 3 adds Workout destination.
 */
@Composable
fun RepLockNavGraph(
    navController: NavHostController,
    dashboardViewModel: DashboardViewModel,
    appPickerViewModel: AppPickerViewModel
) {
    NavHost(
        navController = navController,
        startDestination = Routes.DASHBOARD
    ) {
        composable(Routes.DASHBOARD) {
            DashboardScreen(
                viewModel = dashboardViewModel,
                onNavigateToAppPicker = {
                    navController.navigate(Routes.APP_PICKER)
                },
                onNavigateToWorkout = {
                    navController.navigate(Routes.WORKOUT)
                }
            )
        }

        composable(Routes.APP_PICKER) {
            AppPickerScreen(
                viewModel = appPickerViewModel,
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(Routes.WORKOUT) {
            WorkoutScreen(
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }
    }
}
