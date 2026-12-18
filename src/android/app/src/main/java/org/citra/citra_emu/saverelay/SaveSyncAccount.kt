// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

// The sign-in screen's state and steps (#27, #28, #29, #36, save-relay#732), plain Kotlin so the
// JVM tests can run it on a fake. The screen only reads and changes who this tablet is signed in
// to; it never touches a save (the [AccountRelay] has no save call, so sign-out leaves every save
// where it is).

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
    /** save-relay's `status` with no game (`configured`, `service`, `account`, `mirror`). */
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

    /** Starts the second cloud's browser sign-in (`SaveRelay.mirrorSignInStart`). */
    fun mirrorSignInStart(service: String, openPage: (String) -> Unit): String

    /** Waits for the second cloud's browser sign-in to end (`SaveRelay.mirrorSignInFinish`). */
    fun mirrorSignInFinish(): String

    /** Stops a second-cloud sign-in waiting for the browser. */
    fun mirrorSignInCancel()

    /** Turns the second cloud off (`SaveRelay.mirrorOff`); primary and saves stay. */
    fun mirrorOff(): String

    /** Reads two-cloud status (`SaveRelay.mirrorStatus`). Blocks on two clouds. */
    fun mirrorStatus(): String

    /** Catches up a second cloud that is behind (`SaveRelay.mirrorSync`). Blocks on two clouds. */
    fun mirrorSync(): String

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

/** The configured second cloud (mirror), as reported by `accountStatus`'s `data.mirror`. */
data class MirrorAccount(
    val service: SyncService,
    val account: String,
    val signedIn: Boolean = true
)

/** Parsed two-cloud status from `SaveRelay.mirrorStatus()`. */
sealed class MirrorStatus {
    /** No second cloud is configured (`usage` error). */
    data object None : MirrorStatus()

    /** Both clouds are in sync. */
    data class InSync(
        val primary: SyncService,
        val secondary: SyncService
    ) : MirrorStatus()

    /** The second cloud is behind on [behindCount] games, or could not be reached. */
    data class Behind(
        val primary: SyncService,
        val secondary: SyncService,
        val behindCount: Int,
        val secondaryUnreachable: Boolean = false
    ) : MirrorStatus()

    /** Mirror status could not be checked. */
    data class Error(val message: String) : MirrorStatus()
}

/** Outcome of an explicit "Sync now" (`SaveRelay.mirrorSync()`). */
data class MirrorSyncOutcome(
    val started: Boolean,
    val ok: Boolean,
    val syncedCount: Int = 0,
    val pendingCount: Int = 0,
    val note: String? = null
)

/** What the screen shows: signed-in account, last-step note, and optional second cloud. */
data class AccountScreen(
    val signedIn: SignedIn?,
    val note: String? = null,
    val mirror: MirrorAccount? = null
)

class SaveSyncAccount(
    private val relay: AccountRelay,
    private val needsSignInStore: NeedsSignInStore = NeedsSignInStore.Memory()
) {
    private val mirrorSyncInFlight = AtomicBoolean(false)

    /** True while [syncMirror] is running, so concurrent taps do not double-fire. */
    val mirrorSyncBusy: Boolean get() = mirrorSyncInFlight.get()

    /** The state as save-relay has it, merged with any recorded `needsSignIn` state (#36). */
    fun current(): AccountScreen {
        val parsed = parseAccountStatus(relay.accountStatus())
        val status = parsed.signedIn
        if (status == null) {
            needsSignInStore.setNeeded(false)
            return AccountScreen(null)
        }
        val needs = status.needsSignIn || needsSignInStore.isNeeded()
        return AccountScreen(status.copy(needsSignIn = needs), mirror = parsed.mirror)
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
     * The second cloud service that can be added for [current] (`save-relay#732`), or null when
     * not signed in or when the primary is Nextcloud (two-cloud mirror is Dropbox / Google Drive).
     */
    fun mirrorCandidate(current: SignedIn?): SyncService? = when (current?.service) {
        SyncService.DROPBOX -> SyncService.GOOGLE_DRIVE
        SyncService.GOOGLE_DRIVE -> SyncService.DROPBOX
        SyncService.NEXTCLOUD, null -> null
    }

    /**
     * Signs in to [service] (Dropbox or Google Drive) through the browser. Blocks until the
     * browser comes back or the sign-in stops: call it off the main thread. A cancelled or failed
     * sign-in leaves the state as it was before and says why. Succeeding clears `needsSignIn`
     * without requiring sign-out first (#36).
     */
    fun signIn(service: SyncService, openPage: (String) -> Unit): AccountScreen {
        val beforeScreen = current()
        val before = beforeScreen.signedIn
        if (!service.enabled) {
            return AccountScreen(before, Words.notAvailable(service), beforeScreen.mirror)
        }
        val start = RelayAnswer.parse(relay.signInStart(service.key, openPage))
        if (!start.ok) {
            return AccountScreen(
                before,
                Words.signInFailed(service, start.errorCode, start.errorClass, start.errorMessage),
                beforeScreen.mirror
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
                ),
                beforeScreen.mirror
            )
        }
        needsSignInStore.setNeeded(false)
        val after = parseAccountStatus(relay.accountStatus())
        val afterSignedIn = after.signedIn?.copy(needsSignIn = false)
            ?: before?.copy(needsSignIn = false)
        return AccountScreen(afterSignedIn, mirror = after.mirror)
    }

    /**
     * Signs in to Nextcloud with [server], [user], and an app [password] through save-relay's
     * `setup`. Blocks on the network: call it off the main thread. Invalid inputs or a failed
     * setup leave the previous state intact with a plain notice. Succeeding clears `needsSignIn`
     * without requiring sign-out first (#36).
     */
    fun signInNextcloud(server: String, user: String, password: String): AccountScreen {
        val beforeScreen = current()
        val before = beforeScreen.signedIn
        val problem = validateNextcloud(server, user, password)
        if (problem != null) return AccountScreen(before, problem, beforeScreen.mirror)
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
                ),
                beforeScreen.mirror
            )
        }
        needsSignInStore.setNeeded(false)
        val after = parseAccountStatus(relay.accountStatus())
        val afterSignedIn = after.signedIn?.copy(needsSignIn = false)
            ?: before?.copy(needsSignIn = false)
        return AccountScreen(afterSignedIn, mirror = after.mirror)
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
            val currentScreen = current()
            AccountScreen(currentScreen.signedIn, Words.SIGN_OUT_FAILED, currentScreen.mirror)
        }
    }

    /**
     * Adds [service] as the second cloud through the browser loopback sign-in flow. Blocks until
     * the browser comes back or the sign-in stops: call it off the main thread. A cancelled or
     * failed sign-in leaves the primary and previous mirror state untouched.
     */
    fun signInMirror(service: SyncService, openPage: (String) -> Unit): AccountScreen {
        val before = current()
        if (!service.enabled) {
            return before.copy(note = Words.notAvailable(service))
        }
        val start = RelayAnswer.parse(relay.mirrorSignInStart(service.key, openPage))
        if (!start.ok) {
            return before.copy(
                note = Words.signInFailed(
                    service,
                    start.errorCode,
                    start.errorClass,
                    start.errorMessage
                )
            )
        }
        val finish = RelayAnswer.parse(relay.mirrorSignInFinish())
        if (!finish.ok) {
            return before.copy(
                note = Words.signInFailed(
                    service,
                    finish.errorCode,
                    finish.errorClass,
                    finish.errorMessage
                )
            )
        }
        return current().copy(note = null)
    }

    /** Stops a second-cloud sign-in that is waiting for the browser. */
    fun cancelMirrorSignIn() = relay.mirrorSignInCancel()

    /** Removes the second cloud (`SaveRelay.mirrorOff`). Primary cloud and saves stay untouched. */
    fun removeMirror(): AccountScreen {
        val answer = RelayAnswer.parse(relay.mirrorOff())
        return if (answer.ok) {
            current().copy(note = null)
        } else {
            current().copy(note = Words.MIRROR_REMOVE_FAILED)
        }
    }

    /** Reads two-cloud status off the main thread (`SaveRelay.mirrorStatus`). */
    fun mirrorStatus(): MirrorStatus = parseMirrorStatus(relay.mirrorStatus())

    /**
     * Catches up the second cloud (`SaveRelay.mirrorSync`) off the main thread, tracking
     * [mirrorSyncBusy] so concurrent taps do not double-fire.
     */
    fun syncMirror(): MirrorSyncOutcome {
        if (!mirrorSyncInFlight.compareAndSet(false, true)) {
            return MirrorSyncOutcome(started = false, ok = false)
        }
        return try {
            parseMirrorSync(relay.mirrorSync())
        } finally {
            mirrorSyncInFlight.set(false)
        }
    }

    fun setForeground(active: Boolean) = relay.setForeground(active)

    companion object {
        private data class ParsedAccountStatus(
            val signedIn: SignedIn?,
            val mirror: MirrorAccount?
        )

        /** The signed-in state in save-relay's `status` answer, or null when not set up. */
        internal fun parseStatus(line: String): SignedIn? = parseAccountStatus(line).signedIn

        private fun parseAccountStatus(line: String): ParsedAccountStatus {
            val root = parseObject(line) ?: return ParsedAccountStatus(null, null)
            if (text(root, "ok") != "true") return ParsedAccountStatus(null, null)
            val data = root["data"] as? JsonObject ?: return ParsedAccountStatus(null, null)
            if (text(data, "configured") != "true") return ParsedAccountStatus(null, null)
            val service = SyncService.fromKey(text(data, "service"))
                ?: return ParsedAccountStatus(null, null)
            val needsSignIn = text(data, "needs_sign_in") == "true" ||
                text(data, "reauth_needed") == "true"
            val signedIn = SignedIn(service, text(data, "account").orEmpty(), needsSignIn)
            val mirrorObj = data["mirror"] as? JsonObject
            val mirrorService = mirrorObj?.let { SyncService.fromKey(text(it, "service")) }
            val mirror = if (mirrorObj != null && mirrorService != null) {
                val mirrorAccount = text(mirrorObj, "user") ?: text(mirrorObj, "account") ?: ""
                val mirrorSignedIn = bool(mirrorObj, "signed_in") != false
                MirrorAccount(mirrorService, mirrorAccount, mirrorSignedIn)
            } else {
                null
            }
            return ParsedAccountStatus(signedIn, mirror)
        }

        /** Parses `SaveRelay.mirrorStatus()` JSON into a [MirrorStatus]. */
        fun parseMirrorStatus(line: String): MirrorStatus {
            val root = parseObject(line)
                ?: return MirrorStatus.Error(Words.MIRROR_STATUS_UNAVAILABLE)
            val ok = bool(root, "ok")
                ?: return MirrorStatus.Error(Words.MIRROR_STATUS_UNAVAILABLE)
            if (!ok) {
                val error = root["error"] as? JsonObject
                val code = error?.let { text(it, "code") }
                val errorClass = error?.let { text(it, "class") }
                if (code == "usage" || code == "not_set_up") {
                    return MirrorStatus.None
                }
                return MirrorStatus.Error(Words.mirrorStatusError(code, errorClass))
            }
            val data = root["data"] as? JsonObject
                ?: return MirrorStatus.Error(Words.MIRROR_STATUS_UNAVAILABLE)
            val primary = SyncService.fromKey(text(data, "primary"))
                ?: return MirrorStatus.Error(Words.MIRROR_STATUS_UNAVAILABLE)
            val secondary = SyncService.fromKey(text(data, "secondary"))
                ?: return MirrorStatus.Error(Words.MIRROR_STATUS_UNAVAILABLE)
            val pendingGames = stringArray(data["pending"]).toSet()
            val behindFromVerdicts = (data["games"] as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .filter { obj ->
                    val verdict = text(obj, "verdict")
                    verdict != null && verdict != "in_sync" && verdict != "empty"
                }
                .mapNotNull { text(it, "game") }
                .toSet()
            val behindCount = (pendingGames + behindFromVerdicts).size
            val secondaryUnreachable = bool(data, "secondary_unreachable") == true
            return if (behindCount > 0 || secondaryUnreachable) {
                MirrorStatus.Behind(primary, secondary, behindCount, secondaryUnreachable)
            } else {
                MirrorStatus.InSync(primary, secondary)
            }
        }

        private fun parseMirrorSync(line: String): MirrorSyncOutcome {
            val root = parseObject(line)
                ?: return MirrorSyncOutcome(
                    started = true,
                    ok = false,
                    note = Words.MIRROR_SYNC_FAILED
                )
            val ok = bool(root, "ok")
                ?: return MirrorSyncOutcome(
                    started = true,
                    ok = false,
                    note = Words.MIRROR_SYNC_FAILED
                )
            if (!ok) {
                val error = root["error"] as? JsonObject
                val code = error?.let { text(it, "code") }
                val errorClass = error?.let { text(it, "class") }
                return MirrorSyncOutcome(
                    started = true,
                    ok = false,
                    note = Words.mirrorSyncFailed(code, errorClass)
                )
            }
            val data = root["data"] as? JsonObject ?: JsonObject(emptyMap())
            val syncedCount = stringArray(data["synced"]).size
            val pendingCount = stringArray(data["pending"]).size
            return MirrorSyncOutcome(
                started = true,
                ok = true,
                syncedCount = syncedCount,
                pendingCount = pendingCount,
                note = Words.mirrorSyncDone(syncedCount, pendingCount)
            )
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
            if (user.contains('\n') || user.contains('\r')) return Words.NEXTCLOUD_USER_EMPTY
            if (user.contains(':')) return Words.NEXTCLOUD_USER_INVALID
            if (password.isBlank()) return Words.NEXTCLOUD_PASSWORD_EMPTY
            if (password.contains('\n') || password.contains('\r')) {
                return Words.NEXTCLOUD_PASSWORD_MULTILINE
            }
            val uri = try {
                URI(trimmedServer)
            } catch (e: URISyntaxException) {
                return Words.NEXTCLOUD_SERVER_INVALID
            }
            if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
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

        private fun parseObject(line: String): JsonObject? = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (e: Exception) {
            null
        }

        private fun text(o: JsonObject, key: String): String? =
            (o[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

        private fun bool(o: JsonObject, key: String): Boolean? =
            (o[key] as? JsonPrimitive)?.booleanOrNull

        private fun stringArray(element: JsonElement?): List<String> =
            (element as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.contentOrNull
            }
    }

    /** The notes the screen shows, in plain words (no technical terms). */
    object Words {
        const val SIGN_OUT_FAILED = "Couldn't sign out. Try again. Your saves are untouched."
        const val MIRROR_REMOVE_FAILED =
            "Couldn't remove the second cloud. Try again. Your saves are untouched."
        const val MIRROR_STATUS_UNAVAILABLE = "Couldn't check second cloud status."
        const val MIRROR_SYNC_FAILED = "Couldn't sync second cloud. Try again."
        const val MIRROR_REAUTH_NEEDED = "Sign in again to your second cloud."
        const val NEXTCLOUD_SERVER_EMPTY = "Enter your Nextcloud server address."
        const val NEXTCLOUD_USER_EMPTY = "Enter your Nextcloud user name."
        const val NEXTCLOUD_USER_INVALID = "Enter a valid Nextcloud user name."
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

        fun mirrorStatusLine(status: MirrorStatus): String? = when (status) {
            MirrorStatus.None -> null

            is MirrorStatus.InSync ->
                "${status.primary.title} and ${status.secondary.title} are in sync"

            is MirrorStatus.Behind -> when {
                status.behindCount == 1 -> "${status.secondary.title} is behind: 1 game"

                status.behindCount > 1 ->
                    "${status.secondary.title} is behind: ${status.behindCount} games"

                else -> "Couldn't reach ${status.secondary.title}"
            }

            is MirrorStatus.Error -> status.message
        }

        fun mirrorStatusError(code: String?, errorClass: String? = null): String =
            if (code == "reauth_needed" || code == "auth_failed" || errorClass == "reauth_needed") {
                MIRROR_REAUTH_NEEDED
            } else {
                MIRROR_STATUS_UNAVAILABLE
            }

        fun mirrorSyncFailed(code: String?, errorClass: String? = null): String =
            if (code == "reauth_needed" || code == "auth_failed" || errorClass == "reauth_needed") {
                MIRROR_REAUTH_NEEDED
            } else {
                MIRROR_SYNC_FAILED
            }

        fun mirrorSyncDone(syncedCount: Int, pendingCount: Int): String = when {
            pendingCount == 1 -> "Second cloud is still behind: 1 game."
            pendingCount > 1 -> "Second cloud is still behind: $pendingCount games."
            syncedCount > 0 -> "Second cloud is now in sync."
            else -> "Both clouds are already in sync."
        }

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
