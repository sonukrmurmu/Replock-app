package com.replock.app.service

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Uninstall protection.
 *
 * While RepLock is an active device admin, Android refuses to uninstall it
 * (launcher long-press, Settings, Play Store and `adb uninstall` all fail).
 * The admin must be deactivated first, and the deactivation screen is guarded
 * by [AppBlockerService] outside the daily 2:00–2:30 PM unlock window.
 *
 * No policies are requested — this admin can't lock, wipe or reset anything.
 *
 * Emergency way out: reboot into Safe Mode (third-party accessibility services
 * don't run there), then Settings → Device admin apps → turn off RepLock.
 */
class RepLockDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        fun component(context: Context): ComponentName =
            ComponentName(context, RepLockDeviceAdminReceiver::class.java)

        fun isActive(context: Context): Boolean {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            return dpm?.isAdminActive(component(context)) == true
        }

        fun buildActivationIntent(context: Context): Intent =
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component(context))
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Stops RepLock from being uninstalled on impulse. " +
                        "You can turn this off during the daily 2:00–2:30 PM unlock window."
                )
            }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        "Turning this off removes RepLock's uninstall protection."
}
