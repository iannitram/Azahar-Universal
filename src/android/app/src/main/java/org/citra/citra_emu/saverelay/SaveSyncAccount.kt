// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// The sign-in screen's state and steps (#27), plain Kotlin so the JVM tests can run it on a fake.
// The screen only reads and changes who this tablet is signed in to; it never touches a save
// (the [AccountRelay] has no save call, so sign-out leaves every save where it is).

/** A service on the Save sync list. [key] is save-relay's name for it. */
enum class SyncService(val key: String, val title: String, val enabled: Boolean) {
    DROPBOX("dropbox", "Dropbox", true),
    GOOGLE_DRIVE("gdrive", "Google Drive", false),
    NEXTCLOUD("nextcloud", "Nextcloud", false);

    companion object {
        fun fromKey(key: String?): SyncService? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The save-relay calls the sign-in screen makes, each answered as save-relay's JSON envelope
 * (`RelayAnswer` reads it). `signInStart` opens the page through [openPage] and `signInFinish`
 * waits for the browser's return: in the app that is `LoopbackSignIn` (`SaveRelayAccount`); tests
 * use a fake. [setForeground] tells the helper whether the settings screen is in front.
 */
interface AccountRelay {
    /** save-relay's `status` with no game: `data.configured`, `data.service`, `data.account`. */
    fun accountStatus(): String

    /** Starts a sign-in to the service with this key. [openPage] gets the page to open. */
    fun signInStart(service: String, openPage: (String) -> Unit): String

    /** Waits for the sign-in [signInStart] started to end. Blocks: call it off the main thread. */
    fun signInFinish(): String

    /** Stops a sign-in that waits for the browser; its [signInFinish] then answers `cancelled`. */
    fun signInCancel()

    /** save-relay's `sign-out`: the credentials and the setup go; saves stay. */
    fun signOut(): String

    fun setForeground(active: Boolean)
}

/** Who this tablet is signed in to: the service and the account save-relay keeps for it. */
data class SignedIn(val service: SyncService, val account: String)

/** What the screen shows: who is signed in (null: nobody) and the note of the last step. */
data class AccountScreen(val signedIn: SignedIn?, val note: String? = null)

class SaveSyncAccount(private val relay: AccountRelay) {
    /** The state as save-relay has it. Reads local config only. */
    fun current(): AccountScreen = AccountScreen(readSignedIn())

    /**
     * Signs in to [service] through the browser. Blocks until the browser comes back or the
     * sign-in stops: call it off the main thread. A cancelled or failed sign-in leaves the state
     * as it was before and says why.
     */
    fun signIn(service: SyncService, openPage: (String) -> Unit): AccountScreen {
        val before = readSignedIn()
        if (!service.enabled) {
            return AccountScreen(before, Words.notAvailable(service))
        }
        val start = RelayAnswer.parse(relay.signInStart(service.key, openPage))
        if (!start.ok) return AccountScreen(before, Words.signInFailed(service, start.errorCode))
        val finish = RelayAnswer.parse(relay.signInFinish())
        if (!finish.ok) return AccountScreen(before, Words.signInFailed(service, finish.errorCode))
        return AccountScreen(readSignedIn() ?: before)
    }

    /** Stops a sign-in that is waiting for the browser. */
    fun cancelSignIn() = relay.signInCancel()

    /** Signs this tablet out. The saves on the tablet are not touched. */
    fun signOut(): AccountScreen {
        val answer = RelayAnswer.parse(relay.signOut())
        return if (answer.ok) {
            AccountScreen(null)
        } else {
            AccountScreen(readSignedIn(), Words.SIGN_OUT_FAILED)
        }
    }

    fun setForeground(active: Boolean) = relay.setForeground(active)

    private fun readSignedIn(): SignedIn? = parseStatus(relay.accountStatus())

    companion object {
        /** The signed-in state in save-relay's `status` answer, or null when not set up. */
        internal fun parseStatus(line: String): SignedIn? {
            val root = try {
                Json.parseToJsonElement(line) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return null
            if (text(root, "ok") != "true") return null
            val data = root["data"] as? JsonObject ?: return null
            if (text(data, "configured") != "true") return null
            val service = SyncService.fromKey(text(data, "service")) ?: return null
            return SignedIn(service, text(data, "account").orEmpty())
        }

        private fun text(o: JsonObject, key: String): String? =
            (o[key] as? JsonPrimitive)?.contentOrNull
    }

    /** The notes the screen shows, in plain words (no technical terms). */
    object Words {
        const val SIGN_OUT_FAILED = "Couldn't sign out. Try again. Your saves are untouched."

        fun notAvailable(service: SyncService) = "${service.title} is not available yet."

        fun signInFailed(service: SyncService, code: String?): String = when (code) {
            "cancelled" -> "The sign-in was cancelled. Nothing changed."

            "superseded" -> "Another sign-in started, so this one stopped. Nothing changed."

            "interrupted" -> "The sign-in was interrupted. Nothing changed."

            "auth_failed", "credentials", "reauth_needed" ->
                "${service.title} did not accept the sign-in. Try again. Nothing changed."

            else -> "The sign-in did not finish. Try again. Nothing changed."
        }
    }
}
