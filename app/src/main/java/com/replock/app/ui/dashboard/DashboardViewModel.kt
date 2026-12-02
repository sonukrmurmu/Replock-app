package com.replock.app.ui.dashboard

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.replock.app.data.ClockGuard
import com.replock.app.data.DailyReset
import com.replock.app.data.DailyFitnessStats
import com.replock.app.data.TimeBankRepository
import com.replock.app.service.AccessibilityPause
import com.replock.app.service.AccessibilityWatchdog
import com.replock.app.service.AppBlockerService
import com.replock.app.service.DeviceOwnerEnforcer
import com.replock.app.service.PowerSaveGuard
import com.replock.app.service.ProtectionAudit
import com.replock.app.service.ProtectionAuditManager
import com.replock.app.service.RepLockDeviceAdminReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * UI state for the Dashboard screen.
 *
 * @property earnedSeconds Total available seconds in the Time Bank.
 * @property blockedCount Number of apps on the blocklist.
 * @property dailyEarned Seconds earned today.
 * @property formattedTime Time Bank balance formatted as "MM:SS".
 */
data class DashboardUiState(
    val earnedSeconds: Long = 0L,
    val blockedCount: Int = 0,
    val dailyEarned: Long = 0L,
    val isBlockerEnabled: Boolean = false
) {
    val formattedTime: String
        get() {
            val minutes = earnedSeconds / 60
            val seconds = earnedSeconds % 60
            return "%02d:%02d".format(minutes, seconds)
        }

    val formattedDailyEarned: String
        get() {
            val minutes = dailyEarned / 60
            val seconds = dailyEarned % 60
            return "%02d:%02d".format(minutes, seconds)
        }
}

/**
 * Status of each anti-bypass protection, refreshed every time the dashboard resumes.
 *
 * @property uninstallProtected RepLock is an active device admin (can't be uninstalled).
 * @property batteryUnrestricted ColorOS won't kill RepLock in the background.
 * @property clockTrusted Automatic date/time and time zone are on (no clock-change bypass).
 * @property canUnlockSettings The daily window is open, or nothing is blocked yet (first-time setup).
 */
data class ProtectionState(
    val uninstallProtected: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val clockTrusted: Boolean = false,
    val canUnlockSettings: Boolean = false,
    val canDrawOverlays: Boolean = false,
    /** RepLock is the Device Owner (OS-level suspension + uninstall block). */
    val isDeviceOwner: Boolean = false,
    /** When the banking / manual accessibility pause ends (0 = not paused). */
    val accessibilityResumesAtMs: Long = 0L,
    /** Usage access granted, so the power-save fallback guard can see the foreground app. */
    val usageAccess: Boolean = false,
    /** WRITE_SECURE_SETTINGS granted over adb, so accessibility re-enables itself. */
    val selfHealing: Boolean = false,
    /** False until the first ON_RESUME check finishes (avoids a false alarm on launch). */
    val checked: Boolean = false
)

/**
 * ViewModel for the Dashboard screen.
 * Combines all Time Bank flows into a single [DashboardUiState].
 */
class DashboardViewModel(
    private val repository: TimeBankRepository,
    private val appContext: Context
) : ViewModel() {

    /** Tracks whether the AccessibilityService is currently enabled. */
    private val blockerEnabled = MutableStateFlow(false)

    val uiState: StateFlow<DashboardUiState> = combine(
        repository.earnedSeconds,
        repository.blockedPackages,
        repository.dailyEarnedLog,
        blockerEnabled
    ) { earned, blocked, daily, enabled ->
        DashboardUiState(
            earnedSeconds = earned,
            blockedCount = blocked.size,
            dailyEarned = daily,
            isBlockerEnabled = enabled
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DashboardUiState()
    )

    init {
        viewModelScope.launch { DailyReset.ensureDailyResetIfNeeded(appContext) }
    }

    private val _audit = MutableStateFlow(ProtectionAudit())
    /** "System & Device Owner Health" read-back audit. */
    val audit: StateFlow<ProtectionAudit> = _audit.asStateFlow()

    /** Re-reads every permission / Device Owner write (cheap; safe to call every second). */
    fun refreshAudit() {
        viewModelScope.launch {
            _audit.value = ProtectionAuditManager.audit(
                appContext,
                repository.blockedPackages.first(),
                repository.earnedSeconds.first()
            )
        }
    }

    /** "Re-Sync All Device Owner Writes". */
    fun resyncDeviceOwner() {
        viewModelScope.launch {
            DeviceOwnerEnforcer.syncAllPolicies(appContext)
            refreshProtection()
        }
    }

    private val _protection = MutableStateFlow(ProtectionState())
    val protection: StateFlow<ProtectionState> = _protection.asStateFlow()

    /** Today's reps / plank / unlocks and the current streak. */
    val fitnessStats: StateFlow<DailyFitnessStats> = repository.fitnessStats
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DailyFitnessStats()
        )

    val isEmergencyAvailableToday: StateFlow<Boolean> = repository.isEmergencyAvailableToday
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    fun useEmergencyPass() {
        viewModelScope.launch {
            repository.useEmergencyPass()
        }
    }

    /**
     * Re-checks whether AppBlockerService is listed in
     * Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES.
     * Call this from ON_RESUME so returning from Android Settings updates immediately.
     */
    fun updateBlockerStatus() {
        val enabledServices = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        val serviceName = "${appContext.packageName}/${AppBlockerService::class.java.canonicalName}"
        blockerEnabled.value = enabledServices.contains(serviceName, ignoreCase = true)
        refreshProtection()
    }

    private fun refreshProtection() {
        viewModelScope.launch {
            val nothingBlockedYet = repository.blockedPackages.first().isEmpty()
            val power = appContext.getSystemService(PowerManager::class.java)
            val isOwner = DeviceOwnerEnforcer.isDeviceOwner(appContext)
            _protection.value = ProtectionState(
                uninstallProtected = RepLockDeviceAdminReceiver.isActive(appContext) || isOwner,
                isDeviceOwner = isOwner,
                accessibilityResumesAtMs = if (AccessibilityPause.isPausedByRepLock(appContext)) {
                    AccessibilityPause.resumesAtMs(appContext)
                } else 0L,
                usageAccess = PowerSaveGuard.hasUsageAccess(appContext),
                selfHealing = AccessibilityWatchdog.canSelfHeal(appContext),
                batteryUnrestricted = power?.isIgnoringBatteryOptimizations(appContext.packageName) == true,
                clockTrusted = ClockGuard.isClockTrusted(appContext),
                canUnlockSettings = TimeBankRepository.isUnblockWindowOpen(appContext) || nothingBlockedYet,
                canDrawOverlays = Settings.canDrawOverlays(appContext),
                checked = true
            )
            _audit.value = ProtectionAuditManager.audit(
                appContext,
                repository.blockedPackages.first(),
                repository.earnedSeconds.first()
            )
        }
    }

    /** "Pause Accessibility (10 min)" — unlimited uses. [onResult] gets false without WRITE_SECURE_SETTINGS. */
    fun pauseAccessibility(onResult: (Boolean) -> Unit) {
        val ok = AccessibilityPause.startManualPause(appContext)
        updateBlockerStatus()
        onResult(ok)
    }

    /**
     * Opens RepLock's own Settings screens (App info, accessibility toggle, device admin)
     * for 2 minutes. Only allowed during the daily window, or before anything is blocked.
     * [onResult] receives true if the unlock was granted.
     */
    fun unlockSettingsTemporarily(onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            // Read the real blocklist (not the UI's initial empty state)
            val nothingBlockedYet = repository.blockedPackages.first().isEmpty()
            val allowed = TimeBankRepository.isUnblockWindowOpen(appContext) || nothingBlockedYet
            if (allowed) AppBlockerService.unlockSettings()
            refreshProtection()
            onResult(allowed)
        }
    }
}
