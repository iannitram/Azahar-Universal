// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.content.Context
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.citra.citra_emu.BuildConfig
import org.saverelay.LoopbackSignIn

/**
 * The sign-in screen's calls into save-relay (#27), answered as save-relay's JSON envelope.
 * Compiled only when the build links save-relay (`docs/save-relay.md`); the screen finds it by name
 * ([SaveSync.accountRelay]), so builds without save-relay have no sign-in at all.
 *
 * Dropbox sign-in goes through save-relay's `LoopbackSignIn` (`docs/android.md`, "Browser OAuth"):
 * the page opens in a Custom Tab, the browser comes back through [SignInReturnActivity], and the
 * helper finishes the sign-in once the settings screen is in front again ([setForeground]).
 * Nothing here logs an address, a code, a state or a token.
 */
class SaveRelayAccount(context: Context) : AccountRelay {
    private val relay = SaveRelayLink.shared(context)

    private val signIn = LoopbackSignIn(
        relay,
        returnLink = "intent://signed-in#Intent;scheme=${SignInReturnActivity.SCHEME};" +
            "package=${BuildConfig.APPLICATION_ID};end",
        words = LoopbackSignIn.Words(appName = "Azahar")
    )

    /** The number of the sign-in started last, for [signInFinish] and [signInCancel]. */
    @Volatile
    private var gen = 0

    override fun accountStatus(): String = relay.accountStatus()

    override fun signInStart(service: String, openPage: (String) -> Unit): String =
        try {
            gen = signIn.start(service, device = DEVICE) { url -> openPage(url) }
            OK
        } catch (e: LoopbackSignIn.StartException) {
            envelope("start_failed", e.message)
        } catch (e: Exception) {
            envelope("start_failed", null)
        }

    override fun signInFinish(): String {
        val failure = signIn.await(gen) ?: return OK
        return when (failure) {
            "cancelled" -> envelope("cancelled", null)
            "another sign-in started" -> envelope("superseded", null)
            "interrupted" -> envelope("interrupted", null)
            else -> envelope("sign_in_failed", null)
        }
    }

    override fun signInCancel() = signIn.cancel(gen)

    override fun signOut(): String = relay.signOut()

    override fun setForeground(active: Boolean) = signIn.setForeground(active)

    private fun envelope(code: String, message: String?): String = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put(
            "error",
            buildJsonObject {
                put("code", JsonPrimitive(code))
                message?.let { put("message", JsonPrimitive(it)) }
            }
        )
    }.toString()

    private companion object {
        const val OK = """{"ok":true}"""
        const val DEVICE = "Android"
    }
}
