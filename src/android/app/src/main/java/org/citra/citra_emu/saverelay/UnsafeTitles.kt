// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: unsafe-title skip list (S1).

package org.citra.citra_emu.saverelay

/**
 * A list of 3DS application title ids whose saves cannot safely move between devices (S1),
 * paired with a plain-word reason shown to the player.
 */
class UnsafeTitleList(entries: Map<String, String>) {
    private val reasons: Map<String, String> = buildMap {
        for ((rawId, reason) in entries) {
            val trimmed = reason.trim()
            if (trimmed.isEmpty()) continue
            val normalized = try {
                AzaharLayout.normalizeTitleId(rawId.trim())
            } catch (_: LayoutException) {
                continue
            }
            put(normalized, trimmed)
        }
    }

    /** Plain-word reason why [titleId] is skipped, or null when the title is safe to sync. */
    fun reasonFor(titleId: String): String? {
        val normalized = try {
            AzaharLayout.normalizeTitleId(titleId.trim())
        } catch (_: LayoutException) {
            return null
        }
        return reasons[normalized]
    }

    /** Plain-word reason why [programId] is skipped, or null when safe or not a 3DS app. */
    fun reasonFor(programId: Long): String? {
        val normalized = try {
            AzaharLayout.titleId(programId)
        } catch (_: LayoutException) {
            return null
        }
        return reasons[normalized]
    }

    fun isSkipped(titleId: String): Boolean = reasonFor(titleId) != null

    fun isSkipped(programId: Long): Boolean = reasonFor(programId) != null

    val size: Int get() = reasons.size
}

/**
 * Default skip list of 3DS titles whose saves are tied to online servers or cannot safely move
 * across devices (S1). Public 3DS title ids only; no game data, saves, or keys (M8/M14).
 */
object UnsafeTitles {
    private const val ONLINE_ONLY_REASON =
        "This game stores progress online, so its save stays on this device instead of syncing."

    private val defaultList = UnsafeTitleList(
        mapOf(
            // Pokemon Bank (worldwide)
            "00040000000c9b00" to ONLINE_ONLY_REASON,
            // Poke Transporter (worldwide)
            "00040000000c9c00" to ONLINE_ONLY_REASON,
            // Nintendo Badge Arcade (JPN / USA / EUR)
            "0004000000136b00" to ONLINE_ONLY_REASON,
            "0004000000136c00" to ONLINE_ONLY_REASON,
            "0004000000136d00" to ONLINE_ONLY_REASON,
            // Pokemon Shuffle (worldwide)
            "0004000000141000" to ONLINE_ONLY_REASON,
            // Steel Diver: Sub Wars (JPN / USA / EUR)
            "00040000000d7d00" to ONLINE_ONLY_REASON,
            "00040000000d7e00" to ONLINE_ONLY_REASON,
            "00040000000d7f00" to ONLINE_ONLY_REASON
        )
    )

    fun reasonFor(titleId: String): String? = defaultList.reasonFor(titleId)

    fun reasonFor(programId: Long): String? = defaultList.reasonFor(programId)

    fun isSkipped(titleId: String): Boolean = defaultList.isSkipped(titleId)

    fun isSkipped(programId: Long): Boolean = defaultList.isSkipped(programId)
}
