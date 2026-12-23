// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The save-relay calls the sync hooks make, as save-relay's C interface has them
 * (`include/save_relay.h`): each takes the relay game's manifest and a folder on this device's
 * own file system and answers one line of JSON ([RelayAnswer]). `resolve` is null,
 * `"keep-server"` or `"keep-local"`.
 *
 * The app's implementation is `SaveRelayLink` (compiled only when the build links save-relay,
 * `docs/save-relay.md`); tests use a fake.
 */
interface RelayClient {
    fun pull(manifestJson: String, savesDir: String, resolve: String?): String
    fun push(manifestJson: String, savesDir: String, resolve: String?): String

    /** A push that keeps this device's open-elsewhere mark (the background checkpoint, #12). */
    fun checkpoint(manifestJson: String, savesDir: String, resolve: String?): String
    fun status(manifestJson: String, savesDir: String): String

    /**
     * save-relay's `resolveConflict` (save-relay#673): which copy the shared 3DS rule keeps for
     * [reportJson], the `data` object of a `conflict` answer. The envelope's `data` is
     * `"keep-server"`, `"keep-local"` or null (ask the player). No network.
     */
    fun resolveConflict(reportJson: String?): String

    /**
     * save-relay's `remark`: writes back the open-elsewhere mark of the relay game [game] when a
     * checkpoint could not. With no mark waiting it touches no service.
     */
    fun remark(game: String): String

    /** save-relay's `history` for the relay game [game]: its entries, newest first (#6). */
    fun history(game: String): String

    /**
     * save-relay's `restore`: history entry [entry] becomes the newest save and is written into
     * [savesDir]; save-relay keeps the replaced save as a backup (#6).
     */
    fun restore(manifestJson: String, savesDir: String, entry: String): String
}

/** One side of a sync as save-relay reports it: who, when (RFC 3339), and the revision. */
data class RelaySide(val device: String, val time: String, val revision: Long?)

/**
 * save-relay's answer envelope (`docs/code-map.md`, "API shape", there): `{"ok":true,
 * "command":..., "data":{...}}` or `{"ok":false, ..., "error":{"code","message","class"}}`. Only
 * the fields the sync hooks read are kept. An answer that does not parse is an error with code
 * `unreadable`.
 */
data class RelayAnswer(
    val ok: Boolean,
    val action: String? = null,
    val message: String? = null,
    val server: RelaySide? = null,
    val local: RelaySide? = null,
    val backup: String? = null,
    val heldDevice: String? = null,
    val heldSince: String? = null,
    val mirrorPending: Boolean = false,
    /** The answer's `data` object as it came, for [RelayClient.resolveConflict]. */
    val report: String? = null,
    /** What `remark` did with a waiting mark: its `data.outcome`. */
    val outcome: String? = null,
    val errorCode: String? = null,
    val errorClass: String? = null,
    val errorMessage: String? = null
) {
    /** A sync that left this device and the service in step (noop, adopted, pulled, pushed). */
    val synced: Boolean get() = ok && action in SYNCED

    /** save-relay is not set up on this device: no sign-in, so sync stays out of the way. */
    val notSetUp: Boolean get() = !ok && errorCode == "not_set_up"

    /** The service wants the person to sign in again. */
    val needsSignIn: Boolean
        get() = !ok && (errorClass == "reauth_needed" || errorCode in SIGN_IN_CODES)

    companion object {
        private val SYNCED = setOf("noop", "adopted", "pulled", "pushed")
        private val SIGN_IN_CODES = setOf("auth_failed", "credentials", "reauth_needed")

        fun parse(line: String): RelayAnswer {
            val root = try {
                Json.parseToJsonElement(line) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return unreadable(line)
            val ok = root.bool("ok") ?: return unreadable(line)
            if (!ok) {
                val error = root["error"] as? JsonObject
                return RelayAnswer(
                    ok = false,
                    errorCode = error?.text("code") ?: "unknown",
                    errorClass = error?.text("class"),
                    errorMessage = error?.text("message")
                )
            }
            val data = root["data"] as? JsonObject ?: JsonObject(emptyMap())
            val held = data["held"] as? JsonObject
            val mirror = data["mirror"] as? JsonObject
            return RelayAnswer(
                ok = true,
                action = data.text("action"),
                message = data.text("message"),
                server = side(data["server"]),
                local = side(data["local"]),
                backup = data.text("backup"),
                heldDevice = held?.text("device"),
                heldSince = held?.text("since"),
                mirrorPending = mirror?.bool("pending") == true,
                report = (root["data"] as? JsonObject)?.toString(),
                outcome = data.text("outcome")
            )
        }

        private fun unreadable(line: String) = RelayAnswer(
            ok = false,
            errorCode = "unreadable",
            errorMessage = if (line.isEmpty()) {
                "save-relay gave no answer"
            } else {
                "save-relay's answer did not parse"
            }
        )

        private fun side(element: JsonElement?): RelaySide? {
            val o = element as? JsonObject ?: return null
            return RelaySide(o.text("device") ?: "", o.text("time") ?: "", o.long("revision"))
        }

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

        private fun JsonObject.bool(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
    }
}
