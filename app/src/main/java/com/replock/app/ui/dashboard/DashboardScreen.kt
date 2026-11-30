package com.replock.app.ui.dashboard

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.replock.app.data.DailyFitnessStats
import com.replock.app.domain.UnlockCost
import com.replock.app.service.RepLockDeviceAdminReceiver
import com.replock.app.ui.workout.ExerciseType
import com.replock.app.ui.theme.BlockedRed
import com.replock.app.ui.theme.TimeBankGreen
import com.replock.app.ui.theme.TimeBankGreenDark

/**
 * Dashboard screen — the main hub of RepLock.
 *
 * Displays the Time Bank balance, blocked app count, exercise placeholder,
 * and debug controls for Phase 1 testing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onNavigateToAppPicker: () -> Unit,
    onNavigateToWorkout: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val isEmergencyAvailable by viewModel.isEmergencyAvailableToday.collectAsStateWithLifecycle()
    val protection by viewModel.protection.collectAsStateWithLifecycle()
    val fitness by viewModel.fitnessStats.collectAsStateWithLifecycle()
    var showEmergencyDialog by remember { mutableStateOf(false) }
    var showReleaseDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Re-check blocker status every time the screen resumes
    // (e.g., returning from Android Accessibility Settings)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.updateBlockerStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showEmergencyDialog) {
        AlertDialog(
            onDismissRequest = { showEmergencyDialog = false },
            title = { Text("Use Daily Emergency Pass?") },
            text = { Text("This adds 5 minutes to your Time Bank. You can only use this once per day.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.useEmergencyPass()
                        showEmergencyDialog = false
                    }
                ) {
                    Text("Use 5 Min")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEmergencyDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showReleaseDialog) {
        AlertDialog(
            onDismissRequest = { showReleaseDialog = false },
            title = { Text("Release Device Owner?") },
            text = {
                Text(
                    "All blocked apps are unsuspended, RepLock can be uninstalled again and " +
                        "Device Owner mode is removed. Re-activating needs adb (and no accounts on the phone)."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReleaseDialog = false
                        viewModel.releaseDeviceOwner { released ->
                            Toast.makeText(
                                context,
                                if (released) "Device Owner released" else "Finish a workout goal first",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                ) { Text("Release", color = BlockedRed) }
            },
            dismissButton = {
                TextButton(onClick = { showReleaseDialog = false }) { Text("Cancel") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "RepLock",
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // ── Permission Health Check (ColorOS / realme) ──────────────
            val missing = buildList {
                if (!state.isBlockerEnabled) add(HealthItem.ACCESSIBILITY)
                if (!protection.uninstallProtected) add(HealthItem.DEVICE_ADMIN)
                if (!protection.canDrawOverlays) add(HealthItem.OVERLAY)
                if (!protection.batteryUnrestricted) add(HealthItem.BATTERY)
            }
            if (protection.checked && missing.isNotEmpty()) {
                PermissionHealthBanner(
                    missing = missing,
                    onFixNow = {
                        when (missing.first()) {
                            HealthItem.ACCESSIBILITY -> context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            HealthItem.DEVICE_ADMIN -> context.startActivity(
                                RepLockDeviceAdminReceiver.buildActivationIntent(context)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            HealthItem.OVERLAY -> context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            HealthItem.BATTERY -> context.openBatterySettings()
                        }
                    }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // ── Blocker Status Banner ───────────────────────────────────
            BlockerStatusCard(
                isEnabled = state.isBlockerEnabled,
                onEnableClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    )
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // ── Anti-bypass Protection ──────────────────────────────────
            ProtectionCard(
                protection = protection,
                onEnableUninstallProtection = {
                    context.startActivity(
                        RepLockDeviceAdminReceiver.buildActivationIntent(context)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onAllowBackground = { context.openBatterySettings() },
                onUsageAccess = {
                    context.startActivity(
                        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onFixClock = {
                    context.startActivity(
                        Intent(Settings.ACTION_DATE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onUnlockSettings = {
                    viewModel.unlockSettingsTemporarily { granted ->
                        Toast.makeText(
                            context,
                            if (granted) "RepLock settings unlocked for 2 minutes"
                            else "Only available 2:00–2:30 PM",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // ── Device Owner escape hatch ───────────────────────────────
            if (protection.isDeviceOwner) {
                ReleaseDeviceOwnerCard(
                    enabled = protection.canReleaseDeviceOwner,
                    onRelease = { showReleaseDialog = true }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // ── Time Bank Balance ───────────────────────────────────────
            TimeBankCard(state = state)

            Spacer(modifier = Modifier.height(16.dp))

            // ── Blocked Apps Card ───────────────────────────────────────
            BlockedAppsCard(
                blockedCount = state.blockedCount,
                onOpenPicker = onNavigateToAppPicker
            )

            Spacer(modifier = Modifier.height(16.dp))

            // ── Exercise Placeholder Card ───────────────────────────────
            ExercisePlaceholderCard(stats = fitness, onStartWorkout = onNavigateToWorkout)

            Spacer(modifier = Modifier.height(16.dp))

            // ── Emergency Pass Button ───────────────────────────────────
            OutlinedButton(
                onClick = { showEmergencyDialog = true },
                enabled = isEmergencyAvailable,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isEmergencyAvailable) {
                        "Emergency Pass: +5 Min (1/day)"
                    } else if (!protection.clockTrusted) {
                        "Emergency Pass needs automatic date & time"
                    } else {
                        "Emergency Pass Used Today (Resets Midnight)"
                    }
                )
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

// ── Permission Health Banner ────────────────────────────────────────────

private enum class HealthItem(val label: String) {
    ACCESSIBILITY("Accessibility"),
    DEVICE_ADMIN("Device admin / owner"),
    OVERLAY("Display over apps"),
    BATTERY("Unrestricted battery")
}

@Composable
private fun PermissionHealthBanner(
    missing: List<HealthItem>,
    onFixNow: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = BlockedRed.copy(alpha = 0.18f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = BlockedRed,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Protection off",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = BlockedRed
                )
                Text(
                    text = missing.joinToString(" • ") { it.label },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                )
            }
            Button(
                onClick = onFixNow,
                colors = ButtonDefaults.buttonColors(containerColor = BlockedRed)
            ) {
                Text("Fix Now")
            }
        }
    }
}

// ── Protection Card ─────────────────────────────────────────────────────

/** Asks ColorOS/realme not to kill RepLock; falls back to the battery list if blocked. */
@SuppressLint("BatteryLife")
private fun android.content.Context.openBatterySettings() {
    try {
        startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:$packageName"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        startActivity(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

@Composable
private fun ProtectionCard(
    protection: ProtectionState,
    onEnableUninstallProtection: () -> Unit,
    onAllowBackground: () -> Unit,
    onUsageAccess: () -> Unit,
    onFixClock: () -> Unit,
    onUnlockSettings: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = "Protection",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))

            ProtectionRow(
                ok = protection.uninstallProtected,
                okText = if (protection.isDeviceOwner) "Device Owner: uninstall blocked, apps suspended"
                else "Uninstall protection on",
                fixText = "Uninstall protection off",
                actionLabel = "Turn on",
                onAction = onEnableUninstallProtection
            )
            ProtectionRow(
                ok = protection.batteryUnrestricted,
                okText = "Allowed to run in background",
                fixText = "Phone may kill the blocker",
                actionLabel = "Allow",
                onAction = onAllowBackground
            )
            ProtectionRow(
                ok = protection.usageAccess,
                okText = "Power-saving fallback guard ready",
                fixText = "Allow usage access (works in power saving)",
                actionLabel = "Allow",
                onAction = onUsageAccess
            )
            if (protection.selfHealing) {
                ProtectionRow(
                    ok = true,
                    okText = "Accessibility self-heal on",
                    fixText = "",
                    actionLabel = "",
                    onAction = {}
                )
            }
            ProtectionRow(
                ok = protection.clockTrusted,
                okText = "Automatic date & time on",
                fixText = "Turn on automatic date, time & time zone",
                actionLabel = "Fix",
                onAction = onFixClock
            )

            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onUnlockSettings,
                enabled = protection.canUnlockSettings,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (protection.canUnlockSettings) "Unlock RepLock settings (2 min)"
                    else "Settings unlock: 2:00–2:30 PM only"
                )
            }
        }
    }
}

@Composable
private fun ProtectionRow(
    ok: Boolean,
    okText: String,
    fixText: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (ok) Icons.Default.Shield else Icons.Default.Warning,
            contentDescription = null,
            tint = if (ok) TimeBankGreen else BlockedRed,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = if (ok) okText else fixText,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        if (!ok) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

// ── Release Device Owner ────────────────────────────────────────────────

@Composable
private fun ReleaseDeviceOwnerCard(enabled: Boolean, onRelease: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = "Device Owner mode",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (enabled) "Workout done — you can release Device Owner for the next 15 minutes."
                else "To release Device Owner, finish one full workout goal first.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onRelease,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Release Device Owner") }
        }
    }
}

// ── Blocker Status Card ─────────────────────────────────────────────────

@Composable
private fun BlockerStatusCard(
    isEnabled: Boolean,
    onEnableClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (!isEnabled) Modifier.clickable { onEnableClick() } else Modifier),
        colors = CardDefaults.cardColors(
            containerColor = if (isEnabled) {
                TimeBankGreenDark.copy(alpha = 0.25f)
            } else {
                BlockedRed.copy(alpha = 0.15f)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isEnabled) Icons.Default.Shield else Icons.Default.Warning,
                contentDescription = null,
                tint = if (isEnabled) TimeBankGreen else BlockedRed,
                modifier = Modifier.size(24.dp)
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isEnabled) "Blocker Active" else "Blocker Disabled",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isEnabled) TimeBankGreen else BlockedRed
                )
                Text(
                    text = if (isEnabled) {
                        "Blocked apps are being monitored"
                    } else {
                        "Tap to enable in Accessibility Settings"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
    }
}

// ── Time Bank Balance Card ──────────────────────────────────────────────

@Composable
private fun TimeBankCard(state: DashboardUiState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Timer,
                    contentDescription = "Time Bank",
                    tint = TimeBankGreen,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Time Bank",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Large MM:SS display
            Text(
                text = state.formattedTime,
                fontSize = 64.sp,
                fontWeight = FontWeight.Bold,
                color = TimeBankGreen,
                textAlign = TextAlign.Center,
                letterSpacing = 4.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Earned today: ${state.formattedDailyEarned}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
    }
}

// ── Blocked Apps Card ───────────────────────────────────────────────────

@Composable
private fun BlockedAppsCard(
    blockedCount: Int,
    onOpenPicker: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Apps,
                contentDescription = "Blocked Apps",
                tint = if (blockedCount > 0) BlockedRed else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                modifier = Modifier.size(32.dp)
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Blocked Apps",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = if (blockedCount > 0) {
                        "$blockedCount app${if (blockedCount != 1) "s" else ""} selected"
                    } else {
                        "No apps blocked yet"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }

            Button(onClick = onOpenPicker) {
                Text("Select")
            }
        }
    }
}

// ── Exercise Placeholder Card ───────────────────────────────────────────

@Composable
private fun ExercisePlaceholderCard(
    stats: DailyFitnessStats,
    onStartWorkout: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.FitnessCenter,
                    contentDescription = "Exercise",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "Earn Screen Time",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Today's log + streak
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                FitnessStat(value = "${stats.todayTotalReps}", label = "reps today")
                FitnessStat(value = "${stats.todayPlankSeconds}s", label = "plank today")
                FitnessStat(value = "${stats.currentStreakDays}\uD83D\uDD25", label = "day streak")
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "Next unlock (+${UnlockCost.UNLOCK_REWARD_SECONDS / 60} min) — pick any one:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )

            // Escalating cost: +5 reps / +10 s for every unlock already earned today
            val exercises = listOf(
                ExerciseType.PUSHUP to "\uD83D\uDCAA Push-up",
                ExerciseType.SQUAT to "\uD83C\uDFCB\uFE0F Squat",
                ExerciseType.PULLUP to "\uD83E\uDD38 Pull-up",
                ExerciseType.PLANK to "\uD83E\uDDD8 Plank"
            ).map { (type, name) ->
                name to UnlockCost.formatTarget(type, UnlockCost.effectiveTarget(type, stats.unlocksToday))
            }

            exercises.forEach { (name, rate) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = rate,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TimeBankGreen
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = onStartWorkout,
                modifier = Modifier.fillMaxWidth(),
                enabled = true
            ) {
                Text("Start Workout")
            }
        }
    }
}

@Composable
private fun FitnessStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = TimeBankGreen
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        )
    }
}
