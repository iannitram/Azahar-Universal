// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// The sign-in screen's state and steps (#27, #28, #29, #36), plain Kotlin so the JVM tests can
// run it on a fake. The screen only reads and changes who this tablet is signed in to; it never
// touches a save (the [AccountRelay] has no save call, so sign-out leaves every save where it is).

/** A service on the Save sync list. [key] is save-relay's name for it. */
enum class SyncService(val key: String, val title: String, val enabled: Boolean) {
    DROPBOX("dropbox", "Dropbox", true),
    GOOGLE_DRIVE("gdrive", "Google Drive", true),
    NEXTCLOUD("nextcloud", "Nextcloud", true);

    companion object {
        fun fromKey(key: String?): SyncService? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The save-relay calls the sign-in screen makes, each answered as save-relay's JSON envelope
 * (`RelayAnswer` reads it). `signInStart` opens the page through [openPage] and `signInFinish`
 * waits for the browser's return: in the app that is `LoopbackSignIn` (`SaveRelayAccount`); tests
 * use a fake. [setupNextcloud] signs in to Nextcloud through `SaveRelay.setup`. [setForeground]
 * tells the helper whether the settings screen is in front.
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

    /** save-relay's `setup` for Nextcloud: verifies credentials and stores the app password. */
    fun setupNextcloud(server: String, user: String, password: String): String

    /** save-relay's `sign-out`: the credentials and the setup go; saves stay. */
    fun signOut(): String

    fun setForeground(active: Boolean)
}

/**
 * Who this tablet is signed in to: the service, the account save-relay keeps for it, and whether
 * the service currently needs a fresh sign-in (#36).
 */
data class SignedIn(
    val service: SyncService,
    val account: String,
    val needsSignIn: Boolean = false
)

/** What the screen shows: who is signed in (null: nobody) and the note of the last step. */
data class AccountScreen(val signedIn: SignedIn?, val note: String? = null)

class SaveSyncAccount(
    private val relay: AccountRelay,
    private val needsSignInStore: NeedsSignInStore = NeedsSignInStore.Memory()
) {
    /** The state as save-relay has it, merged with any recorded `needsSignIn` state (#36). */
    fun current(): AccountScreen {
        val status = readSignedIn()
        if (status == null) {
            needsSignInStore.setNeeded(false)
            return AccountScreen(null)
        }
        val needs = status.needsSignIn || needsSignInStore.isNeeded()
        return AccountScreen(status.copy(needsSignIn = needs))
    }

    /**
     * Whether tapping [service] on the Save sync screen should start sign-in directly (#36):
     * true when nobody is signed in, or when [service] is the signed-in service (including when
     * it is in the `needsSignIn` state — no sign-out required first).
     */
    fun canStartSignIn(current: SignedIn?, service: SyncService): Boolean =
        current == null || current.service == service

    /**
     * Which service the "Sign in again" action should start sign-in for (#36), or null if nobody
     * is signed in.
     */
    fun signInAgainService(current: SignedIn? = current().signedIn): SyncService? =
        current?.service

    /**
     * Signs in to [service] (Dropbox or Google Drive) through the browser. Blocks until the
     * browser comes back or the sign-in stops: call it off the main thread. A cancelled or failed
     * sign-in leaves the state as it was before and says why. Succeeding clears `needsSignIn`
     * without requiring sign-out first (#36).
     */
    fun signIn(service: SyncService, openPage: (String) -> Unit): AccountScreen {
        val before = current().signedIn
        if (!service.enabled) {
            return AccountScreen(before, Words.notAvailable(service))
        }
        val start = RelayAnswer.parse(relay.signInStart(service.key, openPage))
        if (!start.ok) {
            return AccountScreen(
                before,
                Words.signInFailed(service, start.errorCode, start.errorClass, start.errorMessage)
            )
        }
        val finish = RelayAnswer.parse(relay.signInFinish())
        if (!finish.ok) {
            return AccountScreen(
                before,
                Words.signInFailed(
                    service,
                    finish.errorCode,
                    finish.errorClass,
                    finish.errorMessage
                )
            )
        }
        needsSignInStore.setNeeded(false)
        val after = readSignedIn()?.copy(needsSignIn = false)
        return AccountScreen(after ?: before?.copy(needsSignIn = false))
    }

    /**
     * Signs in to Nextcloud with [server], [user], and an app [password] through save-relay's
     * `setup`. Blocks on the network: call it off the main thread. Invalid inputs or a failed
     * setup leave the previous state intact with a plain notice. Succeeding clears `needsSignIn`
     * without requiring sign-out first (#36).
     */
    fun signInNextcloud(server: String, user: String, password: String): AccountScreen {
        val before = current().signedIn
        val problem = validateNextcloud(server, user, password)
        if (problem != null) return AccountScreen(before, problem)
        val answer = RelayAnswer.parse(
            relay.setupNextcloud(server.trim(), user.trim(), password)
        )
        if (!answer.ok) {
            return AccountScreen(
                before,
                Words.signInFailed(
                    SyncService.NEXTCLOUD,
                    answer.errorCode,
                    answer.errorClass,
                    answer.errorMessage
                )
            )
        }
        needsSignInStore.setNeeded(false)
        val after = readSignedIn()?.copy(needsSignIn = false)
        return AccountScreen(after ?: before?.copy(needsSignIn = false))
    }

    /** Stops a sign-in that is waiting for the browser. */
    fun cancelSignIn() = relay.signInCancel()

    /** Signs this tablet out. The saves on the tablet are not touched. */
    fun signOut(): AccountScreen {
        val answer = RelayAnswer.parse(relay.signOut())
        return if (answer.ok) {
            needsSignInStore.setNeeded(false)
            AccountScreen(null)
        } else {
            AccountScreen(current().signedIn, Words.SIGN_OUT_FAILED)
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
            val needsSignIn = text(data, "needs_sign_in") == "true" ||
                text(data, "reauth_needed") == "true"
            return SignedIn(service, text(data, "account").orEmpty(), needsSignIn)
        }

        /**
         * Checks the Nextcloud sign-in fields. Returns a plain-worded notice when invalid, or
         * null when valid. Only `https://` URLs are allowed, except plain `http://` is accepted
         * for `localhost` and `127.0.0.1` (for the local test container).
         */
        fun validateNextcloud(server: String, user: String, password: String): String? {
            val trimmedServer = server.trim()
            if (trimmedServer.isEmpty()) return Words.NEXTCLOUD_SERVER_EMPTY
            if (user.trim().isEmpty()) return Words.NEXTCLOUD_USER_EMPTY
            if (password.isBlank()) return Words.NEXTCLOUD_PASSWORD_EMPTY
            if (password.contains('\n') || password.contains('\r')) {
                return Words.NEXTCLOUD_PASSWORD_MULTILINE
            }
            val uri = try {
                URI(trimmedServer)
            } catch (e: URISyntaxException) {
                return Words.NEXTCLOUD_SERVER_INVALID
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if (host.isNullOrEmpty()) return Words.NEXTCLOUD_SERVER_INVALID
            return when (scheme) {
                "https" -> null

                "http" -> if (host == "localhost" || host == "127.0.0.1") {
                    null
                } else {
                    Words.NEXTCLOUD_HTTPS_REQUIRED
                }

                else -> Words.NEXTCLOUD_HTTPS_REQUIRED
            }
        }

        private fun text(o: JsonObject, key: String): String? =
            (o[key] as? JsonPrimitive)?.contentOrNull
    }

    /** The notes the screen shows, in plain words (no technical terms). */
    object Words {
        const val SIGN_OUT_FAILED = "Couldn't sign out. Try again. Your saves are untouched."
        const val NEXTCLOUD_SERVER_EMPTY = "Enter your Nextcloud server address."
        const val NEXTCLOUD_USER_EMPTY = "Enter your Nextcloud user name."
        const val NEXTCLOUD_PASSWORD_EMPTY = "Enter your Nextcloud app password."
        const val NEXTCLOUD_PASSWORD_MULTILINE = "The app password must be a single line."
        const val NEXTCLOUD_SERVER_INVALID = "Enter a valid Nextcloud server address."
        const val NEXTCLOUD_HTTPS_REQUIRED =
            "The server address must start with https:// (http:// is only allowed for localhost)."

        fun notAvailable(service: SyncService) = "${service.title} is not available yet."

        fun notAvailableInBuild(service: SyncService) =
            "${service.title} is not available in this build."

        fun signInAgain(service: SyncService) =
            "Sign in again to ${service.title}. Nothing changed."

        fun signInFailed(
            service: SyncService,
            code: String?,
            errorClass: String? = null,
            errorMessage: String? = null
        ): String {
            val notRegisteredMessage =
                errorMessage?.contains("not registered", ignoreCase = true) == true
            if (code == "not_registered" ||
                ((code == "usage" || code == "start_failed") && notRegisteredMessage)
            ) {
                return notAvailableInBuild(service)
            }
            if (code == "reauth_needed" || errorClass == "reauth_needed") {
                return signInAgain(service)
            }
            return when (code) {
                "cancelled" -> "The sign-in was cancelled. Nothing changed."

                "superseded" -> "Another sign-in started, so this one stopped. Nothing changed."

                "interrupted" -> "The sign-in was interrupted. Nothing changed."

                "auth_failed", "credentials" ->
                    "${service.title} did not accept the sign-in. Try again. Nothing changed."

                else -> "The sign-in did not finish. Try again. Nothing changed."
            }
        }
    }
}
