// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The Custom Tabs provider choice (#45) on package names only. Synthetic lists, no devices (M14).
 */
class TabProviderTest {
    private val chrome = "com.android.chrome"
    private val firefox = "org.mozilla.firefox"
    private val fenix = "org.mozilla.fenix"
    private val samsung = "com.sec.android.app.sbrowser"

    @Test
    fun chromeWinsOverFirefoxAsSystemDefault() {
        assertEquals(chrome, TabProvider.choose(listOf(firefox, chrome), firefox))
    }

    @Test
    fun chromeWinsWhenItIsNotTheDefault() {
        assertEquals(chrome, TabProvider.choose(listOf(samsung, chrome), samsung))
    }

    @Test
    fun chromeStableBeatsBetaDevCanary() {
        val installed = listOf("com.chrome.canary", "com.chrome.dev", "com.chrome.beta", chrome)
        assertEquals(chrome, TabProvider.choose(installed, firefox))
    }

    @Test
    fun onlyFirefoxInstalledGivesNull() {
        assertNull(TabProvider.choose(listOf(firefox), firefox))
    }

    @Test
    fun samsungInternetAsDefaultWithoutChromeIsChosen() {
        assertEquals(samsung, TabProvider.choose(listOf(samsung), samsung))
    }

    @Test
    fun nonFirefoxProviderIsChosenWhenDefaultIsFirefoxAndNoChrome() {
        assertEquals(samsung, TabProvider.choose(listOf(firefox, samsung), firefox))
    }

    @Test
    fun nothingInstalledAndNoDefaultGivesNull() {
        assertNull(TabProvider.choose(emptyList(), null))
    }

    @Test
    fun firefoxVariantsAreNeverChosen() {
        assertNull(TabProvider.choose(listOf(firefox, fenix), fenix))
        assertNull(TabProvider.choose(listOf(firefox, fenix), firefox))
        assertNull(TabProvider.choose(emptyList(), fenix))
    }

    private class NotFound : RuntimeException()

    @Test
    fun aMissingTabActivityFallsBackToView() {
        val calls = mutableListOf<String>()
        TabProvider.openWithFallback(
            useTab = true,
            openTab = {
                calls.add("tab")
                throw NotFound()
            },
            openView = { calls.add("view") },
            notFound = { it is NotFound }
        )
        assertEquals(listOf("tab", "view"), calls)
    }

    @Test
    fun aWorkingTabDoesNotOpenView() {
        val calls = mutableListOf<String>()
        TabProvider.openWithFallback(
            useTab = true,
            openTab = { calls.add("tab") },
            openView = { calls.add("view") },
            notFound = { it is NotFound }
        )
        assertEquals(listOf("tab"), calls)
    }

    @Test
    fun noProviderOpensViewOnly() {
        val calls = mutableListOf<String>()
        TabProvider.openWithFallback(
            useTab = false,
            openTab = { calls.add("tab") },
            openView = { calls.add("view") },
            notFound = { it is NotFound }
        )
        assertEquals(listOf("view"), calls)
    }

    @Test
    fun anotherFailureOfTheTabIsNotHidden() {
        val calls = mutableListOf<String>()
        try {
            TabProvider.openWithFallback(
                useTab = true,
                openTab = { throw IllegalStateException("boom") },
                openView = { calls.add("view") },
                notFound = { it is NotFound }
            )
            org.junit.Assert.fail("expected the IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        assertEquals(emptyList<String>(), calls)
    }

    @Test(expected = NotFound::class)
    fun aFailingViewAfterTheFallbackReachesTheCaller() {
        TabProvider.openWithFallback(
            useTab = true,
            openTab = { throw NotFound() },
            openView = { throw NotFound() },
            notFound = { it is NotFound }
        )
    }
}
