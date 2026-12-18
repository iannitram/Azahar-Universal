// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).

package org.citra.citra_emu.saverelay

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Which copy a conflict keeps: [ASK] asks the person, [NEWEST_WINS] keeps the newer copy (#6). */
enum class ConflictRule { ASK, NEWEST_WINS }

/**
 * The newest-wins rule of #6. save-relay reports both sides' times (RFC 3339) on a conflict and
 * keeps the copy that loses as a history entry: `keep-server` backs up this device's save,
 * `keep-local` the service's. This only picks the resolve. A tie, or a time that does not parse,
 * keeps the service's copy, as save-relay's own tie rule does (`docs/3ds.md`).
 */
object Conflict {
    fun resolve(server: RelaySide?, local: RelaySide?): String {
        val serverTime = instant(server?.time)
        val localTime = instant(local?.time)
        return if (serverTime != null && localTime != null && localTime.isAfter(serverTime)) {
            SyncEngine.KEEP_LOCAL
        } else {
            SyncEngine.KEEP_SERVER
        }
    }

    /** True when both sides have the same instant or either timestamp is missing/unparseable. */
    fun isTieOrUnparseable(server: RelaySide?, local: RelaySide?): Boolean {
        val serverTime = instant(server?.time)
        val localTime = instant(local?.time)
        return serverTime == null || localTime == null || serverTime == localTime
    }

    private fun instant(text: String?): Instant? = text?.let {
        try {
            OffsetDateTime.parse(it.trim()).toInstant()
        } catch (e: DateTimeParseException) {
            null
        }
    }
}

/** A backup of a title: a history entry that is not the service's current save (M4). */
data class Backup(val entry: String, val device: String, val time: String)

private val BACKUP_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).withZone(ZoneOffset.UTC)

/** What the backups menu shows for a backup, e.g. "tablet, 2026-12-14 18:30:00 UTC". */
fun Backup.label(): String {
    val formattedTime = time.trim().takeIf { it.isNotEmpty() }?.let { raw ->
        try {
            BACKUP_TIME_FORMAT.format(OffsetDateTime.parse(raw).toInstant())
        } catch (e: DateTimeParseException) {
            raw
        }
    }
    val parts = listOfNotNull(device.trim().takeIf { it.isNotEmpty() }, formattedTime)
    return if (parts.isNotEmpty()) parts.joinToString(", ") else entry
}

object BackupList {
    /** Maximum backups shown per game (SPEC M12). */
    const val MAX_BACKUPS = 10

    /**
     * The backups in save-relay's `history` answer, newest first (the current save left out),
     * capped at [MAX_BACKUPS]. Null when the answer is an error or does not parse.
     */
    fun parse(line: String): List<Backup>? {
        val root = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val entries = (root["data"] as? JsonObject)?.get("entries") as? JsonArray ?: return null
        return entries.mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            if ((row["current"] as? JsonPrimitive)?.booleanOrNull != false) return@mapNotNull null
            Backup(
                entry = row.text("entry")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                device = row.text("device") ?: "",
                time = row.text("time") ?: ""
            )
        }.take(MAX_BACKUPS)
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
