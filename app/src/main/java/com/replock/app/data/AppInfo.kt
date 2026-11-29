package com.replock.app.data

import android.graphics.drawable.Drawable

/**
 * Represents an installed app's metadata for display in the App Picker.
 *
 * @property appName The user-visible name of the application.
 * @property packageName The unique package identifier (e.g., "com.instagram.android").
 * @property icon The app's launcher icon, loaded asynchronously on IO dispatcher.
 */
data class AppInfo(
    val appName: String,
    val packageName: String,
    val icon: Drawable
)
