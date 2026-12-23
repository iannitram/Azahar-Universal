// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).

package org.citra.citra_emu.saverelay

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

/**
 * The conflict rule of #6 is save-relay's (`resolveConflict`, save-relay#673): the newer copy
 * wins, the service's copy on a tie and on a title's first sync, and save-relay keeps the copy
 * that loses as a history entry. This app has no rule of its own; it only reads the answer.
 */
object Conflict {
    /**
     * The resolve in [line], a `resolveConflict` answer: [SyncEngine.KEEP_SERVER] or
     * [SyncEngine.KEEP_LOCAL]. Null, which means ask the player, when the rule says so and when
     * the answer is an error or cannot be read.
     */
    fun choice(line: String): String? {
        val root = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val data = (root["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return data?.takeIf { it == SyncEngine.KEEP_SERVER || it == SyncEngine.KEEP_LOCAL }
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
