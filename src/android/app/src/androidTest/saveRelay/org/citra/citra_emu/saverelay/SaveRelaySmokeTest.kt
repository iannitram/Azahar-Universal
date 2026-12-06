// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.citra.citra_emu.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.saverelay.SaveRelay
import org.saverelay.SaveRelayHost

/**
 * Smoke test of the linked save-relay (docs/save-relay.md): libsave_relay.so loads, its wrapper
 * answers, and its licence files are in the APK. No network, no account, no game data: the host
 * below has no credentials and refuses every request.
 */
@RunWith(AndroidJUnit4::class)
class SaveRelaySmokeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private object OfflineHost : SaveRelayHost {
        override fun credentialGet(account: String): ByteArray? = null
        override fun credentialSet(account: String, secret: String): Boolean = false
        override fun credentialDelete(account: String): Boolean = false
        override fun http(
            method: String,
            url: String,
            headers: String?,
            body: ByteArray,
            maxResponseBytes: Long
        ): ByteArray? = null
    }

    @Test
    fun versionIsKnown() {
        assertTrue("save-relay version", BuildConfig.SAVE_RELAY_VERSION.isNotEmpty())
    }

    @Test
    fun libraryLoadsAndAnswers() {
        val dir = File(context.cacheDir, "save-relay-smoke").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            SaveRelay(
                home = dir.path,
                data = File(dir, "data").path,
                config = File(dir, "config").path,
                host = OfflineHost
            ).use { relay ->
                assertTrue(relay.initialized, relay.isReady)
                assertEquals(SaveRelay.GAME_FILES_VERSION, relay.gameFilesVersion())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun licenceAndNoticeAreShipped() {
        val files = context.assets.list("licenses/save-relay").orEmpty().toSet()
        assertTrue(files.toString(), files.containsAll(listOf("LICENSE", "NOTICE")))
        val licence = context.assets.open("licenses/save-relay/LICENSE").bufferedReader().readText()
        assertTrue(licence.startsWith("MIT License"))
    }
}
