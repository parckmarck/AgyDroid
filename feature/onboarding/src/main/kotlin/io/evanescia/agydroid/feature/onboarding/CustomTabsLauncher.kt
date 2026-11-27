package io.evanescia.agydroid.feature.onboarding

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Launches Google OAuth URLs in Chrome Custom Tabs when a Custom Tabs provider is installed,
 * gracefully degrading to `Intent.ACTION_VIEW` when unavailable.
 */
object CustomTabsLauncher {
    enum class LaunchMode {
        CUSTOM_TABS,
        EXTERNAL_BROWSER_FALLBACK,
        NO_BROWSER_AVAILABLE,
    }

    fun openAuthUrl(context: Context, authUrl: String): LaunchMode {
        val uri = runCatching { Uri.parse(authUrl.trim()) }.getOrNull()
            ?: return LaunchMode.NO_BROWSER_AVAILABLE

        val providerPkg = runCatching {
            CustomTabsClient.getPackageName(context, null)
        }.getOrNull()

        if (!providerPkg.isNullOrBlank()) {
            val launchedCustomTab = runCatching {
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                customTabsIntent.intent.`package` = providerPkg
                if (context !is Activity) {
                    customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                customTabsIntent.launchUrl(context, uri)
                true
            }.getOrDefault(false)
            if (launchedCustomTab) {
                return LaunchMode.CUSTOM_TABS
            }
        }

        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            val resolved = context.packageManager.resolveActivity(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolved == null) {
                LaunchMode.NO_BROWSER_AVAILABLE
            } else {
                context.startActivity(viewIntent)
                LaunchMode.EXTERNAL_BROWSER_FALLBACK
            }
        } catch (_: ActivityNotFoundException) {
            LaunchMode.NO_BROWSER_AVAILABLE
        }
    }
}
