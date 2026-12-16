// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

/**
 * Picks the Custom Tabs provider for the Save sync sign-in page. Chrome comes first because the
 * default browser's Custom Tabs service can be Firefox, and Firefox answers Dropbox's Allow with
 * a 404 page (#45; ACNH-Universal #673, #737). Firefox is never chosen.
 */
internal object TabProvider {
    private val chromeFirst = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    )
    private const val FIREFOX_PREFIX = "org.mozilla."

    /**
     * The package to open the Custom Tab in, or null when none fits (the caller then uses a plain
     * ACTION_VIEW, the default browser). Order: Chrome in [installed]; else [systemDefault] when
     * it is not Firefox; else the first non-Firefox entry of [installed].
     */
    fun choose(installed: List<String>, systemDefault: String?): String? {
        chromeFirst.firstOrNull { it in installed }?.let { return it }
        if (systemDefault != null && !systemDefault.startsWith(FIREFOX_PREFIX)) return systemDefault
        return installed.firstOrNull { !it.startsWith(FIREFOX_PREFIX) }
    }
}
