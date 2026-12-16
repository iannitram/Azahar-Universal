// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

/**
 * The Android side of the Save sync screen (#27): runs [SaveSyncAccount]'s steps off the main
 * thread and opens the sign-in page in a Custom Tab. The settings screen calls these; without
 * save-relay in the build [account] is null and the screen has no Save sync entry.
 */
object SaveSyncScreen {
    /** The account steps, or null when this build has no save-relay. */
    fun account(context: Context): SaveSyncAccount? =
        SaveSync.accountRelay(context)?.let { SaveSyncAccount(it) }

    /** The settings screen is in front (true) or not (false): a sign-in waits for this. */
    fun setForeground(active: Boolean) = SaveSync.accountForeground(active)

    /**
     * Runs [step] on a thread of its own and hands its answer to [done] on the activity's thread.
     * The steps block while the browser is open, so they never run on the main thread.
     */
    fun <T> run(activity: Activity, step: () -> T, done: (T) -> Unit) {
        Thread({
            val result = step()
            activity.runOnUiThread { done(result) }
        }, "save-relay sign-in screen").start()
    }

    /**
     * Opens [url] in a Custom Tab, Chrome first (#45): the default browser's Custom Tabs service
     * can be Firefox, which 404s Dropbox's Allow. The default browser only when no Custom Tab
     * provider fits [TabProvider.choose].
     */
    fun openPage(activity: Activity, url: String) {
        val uri = Uri.parse(url)
        val installed = activity.packageManager
            .queryIntentServices(Intent("android.support.customtabs.action.CustomTabsService"), 0)
            .map { it.serviceInfo.packageName }
            .distinct()
        val systemDefault = CustomTabsClient.getPackageName(activity, null)
        val pkg = TabProvider.choose(installed, systemDefault)
        try {
            // A Custom Tab launch that finds no activity falls back to a plain ACTION_VIEW.
            TabProvider.openWithFallback(
                useTab = pkg != null,
                openTab = {
                    val tab = CustomTabsIntent.Builder().build()
                    tab.intent.setPackage(pkg)
                    tab.launchUrl(activity, uri)
                },
                openView = { activity.startActivity(Intent(Intent.ACTION_VIEW, uri)) },
                notFound = { it is ActivityNotFoundException }
            )
        } catch (e: ActivityNotFoundException) {
            // No browser at all: the sign-in waits until it times out or is cancelled.
        }
    }
}
