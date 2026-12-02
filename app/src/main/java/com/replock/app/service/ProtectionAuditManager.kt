package com.replock.app.service

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import androidx.core.content.ContextCompat

enum class AuditStatus { PASS, PAUSED, MISSING }

/** What the "fix" button next to a failed check does. */
enum class AuditAction { GRANT_CAMERA, GRANT_NOTIFICATIONS, USAGE_ACCESS, BATTERY, RESYNC }

data class AuditItem(
    val label: String,
    val status: AuditStatus,
    val detail: String = "",
    val action: AuditAction? = null
)

data class ProtectionAudit(
    val permissions: List<AuditItem> = emptyList(),
    val deviceOwner: List<AuditItem> = emptyList()
) {
    val all: List<AuditItem> get() = permissions + deviceOwner
    /** Healthy = nothing MISSING (a deliberate banking pause still counts as healthy). */
    val healthy: Boolean get() = all.isNotEmpty() && all.none { it.status == AuditStatus.MISSING }
}

/**
 * Read-back check of every permission, OS setting and Device Owner write RepLock relies on.
 * Only reads state; [DeviceOwnerEnforcer.syncAllPolicies] does the writing.
 */
object ProtectionAuditManager {

    fun audit(context: Context, blocked: Set<String>, earnedSeconds: Long): ProtectionAudit =
        ProtectionAudit(permissionChecks(context), deviceOwnerChecks(context, blocked, earnedSeconds))

    private fun pass(label: String, detail: String = "") = AuditItem(label, AuditStatus.PASS, detail)
    private fun missing(label: String, detail: String = "", action: AuditAction? = null) =
        AuditItem(label, AuditStatus.MISSING, detail, action)

    private fun item(ok: Boolean, label: String, failDetail: String = "", action: AuditAction? = null) =
        if (ok) pass(label) else missing(label, failDetail, action)

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun permissionChecks(context: Context): List<AuditItem> = buildList {
        add(item(AccessibilityWatchdog.canSelfHeal(context), "WRITE_SECURE_SETTINGS", "Grant via adb pm grant"))
        add(item(PowerSaveGuard.hasUsageAccess(context), "Usage access", "Needed for the guard loop", AuditAction.USAGE_ACCESS))
        add(item(granted(context, Manifest.permission.CAMERA), "Camera", "Needed for workouts", AuditAction.GRANT_CAMERA))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(
                item(
                    granted(context, Manifest.permission.POST_NOTIFICATIONS),
                    "Notifications", "Guard notification hidden", AuditAction.GRANT_NOTIFICATIONS
                )
            )
        }
        val power = context.getSystemService(PowerManager::class.java)
        add(
            item(
                power?.isIgnoringBatteryOptimizations(context.packageName) == true,
                "Battery unrestricted", "ColorOS may kill RepLock", AuditAction.BATTERY
            )
        )
        add(accessibilityItem(context))
    }

    private fun accessibilityItem(context: Context): AuditItem {
        if (AccessibilityWatchdog.isServiceEnabled(context)) return pass("Accessibility", "Accessibility active")
        if (AccessibilityPause.shouldStayOff(context)) {
            val left = (AccessibilityPause.resumesAtMs(context) - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L
            val last = AccessibilityPause.lastSensitivePackage(context)?.let { appLabel(context, it) } ?: "manual pause"
            return AuditItem(
                "Accessibility", AuditStatus.PAUSED,
                "Paused (last: $last) — auto-resumes in ${left / 60}m ${left % 60}s"
            )
        }
        return missing("Accessibility", "Accessibility off — auto-healing")
    }

    private fun appLabel(context: Context, pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        pkg
    }

    private fun deviceOwnerChecks(context: Context, blocked: Set<String>, earnedSeconds: Long): List<AuditItem> {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val um = context.getSystemService(UserManager::class.java)
        val pkg = context.packageName
        val isOwner = dpm?.isDeviceOwnerApp(pkg) == true
        val admin = RepLockDeviceAdminReceiver.component(context)
        if (dpm == null || !isOwner) {
            return listOf(missing("Device Owner active", "Not Device Owner — other writes unavailable"))
        }
        return buildList {
            add(pass("Device Owner active"))
            add(safeCheck("Uninstall blocked") { dpm.isUninstallBlocked(admin, pkg) })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(safeCheck("Force stop & clear data blocked") { dpm.getUserControlDisabledPackages(admin).contains(pkg) })
            }
            add(safeCheck("Date & time locked") { um?.hasUserRestriction(UserManager.DISALLOW_CONFIG_DATE_TIME) == true })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(safeCheck("Automatic network time forced") { dpm.getAutoTimeEnabled(admin) })
            }
            add(safeCheck("Guest / new users blocked") { um?.hasUserRestriction(UserManager.DISALLOW_ADD_USER) == true })
            add(safeCheck("Safe Mode kept open") { um?.hasUserRestriction(UserManager.DISALLOW_SAFE_BOOT) != true })
            add(suspensionItem(context, blocked, earnedSeconds))
        }
    }

    private inline fun safeCheck(label: String, block: () -> Boolean): AuditItem = try {
        item(block(), label, "Tap Re-Sync", AuditAction.RESYNC)
    } catch (e: Exception) {
        missing(label, e.javaClass.simpleName, AuditAction.RESYNC)
    }

    private fun suspensionItem(context: Context, blocked: Set<String>, earnedSeconds: Long): AuditItem {
        val label = "Blocked apps suspended"
        val targets = DeviceOwnerEnforcer.suspendTargets(context, blocked)
        if (targets.isEmpty()) return pass(label, "No blocked apps")
        if (earnedSeconds > 0L) return pass(label, "Not needed — time in the bank")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return pass(label, "Can't verify on this Android")
        val pm = context.packageManager
        val notSuspended = targets.filterNot { pkg ->
            try { pm.isPackageSuspended(pkg) } catch (_: PackageManager.NameNotFoundException) { true }
        }
        return if (notSuspended.isEmpty()) pass(label, "${targets.size} suspended")
        else missing(label, "${notSuspended.size} not suspended", AuditAction.RESYNC)
    }
}
