package com.replock.app.ui.picker

import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.replock.app.data.AppInfo
import com.replock.app.data.InstalledAppsProvider
import com.replock.app.data.TimeBankRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Represents a single app row in the picker, enriched with its blocked status.
 */
data class PickerAppItem(
    val appName: String,
    val packageName: String,
    val icon: Drawable,
    val isBlocked: Boolean
)

/**
 * UI state for the App Picker screen.
 */
data class AppPickerUiState(
    val isLoading: Boolean = true,
    val apps: List<PickerAppItem> = emptyList(),
    val searchQuery: String = "",
    val showBlockedOnly: Boolean = false
)

/**
 * ViewModel for the App Picker screen.
 * Loads installed apps, combines with the blocked set from DataStore,
 * and supports search filtering and "blocked only" toggle.
 */
class AppPickerViewModel(
    private val repository: TimeBankRepository,
    private val appsProvider: InstalledAppsProvider
) : ViewModel() {

    /** Raw list of installed apps, loaded once. */
    private val installedApps = MutableStateFlow<List<AppInfo>>(emptyList())

    /** Current search query. */
    private val searchQuery = MutableStateFlow("")

    /** Whether to show only blocked apps. */
    private val showBlockedOnly = MutableStateFlow(false)

    /** Whether apps are still loading. */
    private val isLoading = MutableStateFlow(true)

    val uiState: StateFlow<AppPickerUiState> = combine(
        installedApps,
        repository.blockedPackages,
        searchQuery,
        showBlockedOnly,
        isLoading
    ) { apps, blocked, query, blockedOnly, loading ->
        // Enrich each app with its blocked status
        val enriched = apps.map { app ->
            PickerAppItem(
                appName = app.appName,
                packageName = app.packageName,
                icon = app.icon,
                isBlocked = app.packageName in blocked
            )
        }

        // Apply search filter
        val filtered = if (query.isBlank()) enriched else {
            enriched.filter {
                it.appName.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
            }
        }

        // Apply "blocked only" filter
        val finalList = if (blockedOnly) {
            filtered.filter { it.isBlocked }
        } else {
            // Pin blocked apps at the top, then sort the rest alphabetically
            val blockedApps = filtered.filter { it.isBlocked }
            val unblockedApps = filtered.filter { !it.isBlocked }
            blockedApps + unblockedApps
        }

        AppPickerUiState(
            isLoading = loading,
            apps = finalList,
            searchQuery = query,
            showBlockedOnly = blockedOnly
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppPickerUiState()
    )

    init {
        loadApps()
    }

    /** Loads installed apps from the system on first creation. */
    private fun loadApps() {
        viewModelScope.launch {
            val apps = appsProvider.getInstalledApps()
            installedApps.value = apps
            isLoading.value = false
        }
    }

    /** Updates the search query for filtering. */
    fun onSearchQueryChanged(query: String) {
        searchQuery.value = query
    }

    /** Toggles the "show blocked only" filter. */
    fun onToggleBlockedOnly() {
        showBlockedOnly.value = !showBlockedOnly.value
    }

    /** Adds or removes an app from the blocklist. */
    fun onToggleBlocked(packageName: String, isBlocked: Boolean) {
        viewModelScope.launch {
            repository.toggleBlockedApp(packageName, isBlocked)
        }
    }
}
