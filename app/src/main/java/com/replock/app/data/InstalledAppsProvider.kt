package com.replock.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Queries the device for all user-installed, launchable applications.
 *
 * Safety filters ensure that the user can never accidentally block:
 * - This app itself (RepLock)
 * - Android Settings
 * - The default home launcher
 */
class InstalledAppsProvider(private val context: Context) {

    /**
     * Package names that must never appear in the app picker.
     * Includes our own app, Settings, and the active home launcher.
     */
    private fun buildExcludedPackages(): Set<String> {
        val excluded = mutableSetOf(
            context.packageName,          // RepLock itself
            "com.android.settings",       // System Settings
            "com.android.providers.settings"
        )

        // Detect and exclude the default home launcher
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }
        val homeResolve = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        homeResolve?.activityInfo?.packageName?.let { excluded.add(it) }

        return excluded
    }

    /**
     * Loads all launchable user-installed apps, sorted alphabetically by name.
     * Runs entirely on [Dispatchers.IO] to keep the UI thread free.
     *
     * @return Sorted list of [AppInfo] with icons loaded.
     */
    suspend fun getInstalledApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val excluded = buildExcludedPackages()

        // Query all activities with a launcher intent
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolvedApps: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                mainIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        resolvedApps
            .asSequence()
            .map { it.activityInfo }
            .filter { it.packageName !in excluded }
            .distinctBy { it.packageName }  // Deduplicate multi-activity apps
            .map { activityInfo ->
                AppInfo(
                    appName = activityInfo.loadLabel(pm).toString(),
                    packageName = activityInfo.packageName,
                    icon = activityInfo.loadIcon(pm)
                )
            }
            .sortedBy { it.appName.lowercase() }
            .toList()
    }
}
