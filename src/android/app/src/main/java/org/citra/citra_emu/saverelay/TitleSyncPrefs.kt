// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Simple boolean key-value store for save-sync settings, kept free of Android types so JVM tests
 * can run against an in-memory or file-backed store while the app uses `SharedPreferences`.
 */
interface SyncPreferenceStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

/** In-memory [SyncPreferenceStore] for unit tests. */
class InMemorySyncPreferenceStore : SyncPreferenceStore {
    private val values = ConcurrentHashMap<String, Boolean>()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        values[key] ?: defaultValue

    override fun putBoolean(key: String, value: Boolean) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

/**
 * File-backed [SyncPreferenceStore] (Java [Properties]) for verifying persistence across restarts
 * in pure-JVM tests.
 */
class FileSyncPreferenceStore(private val file: File) : SyncPreferenceStore {
    private val lock = Any()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(lock) {
        val props = loadLocked()
        val raw = props.getProperty(key) ?: return defaultValue
        raw.toBooleanStrictOrNull() ?: defaultValue
    }

    override fun putBoolean(key: String, value: Boolean) = synchronized(lock) {
        val props = loadLocked()
        props.setProperty(key, value.toString())
        saveLocked(props)
    }

    override fun remove(key: String) = synchronized(lock) {
        val props = loadLocked()
        if (props.remove(key) != null) {
            saveLocked(props)
        }
    }

    private fun loadLocked(): Properties {
        val props = Properties()
        if (file.isFile) {
            try {
                file.inputStream().use { props.load(it) }
            } catch (_: IllegalArgumentException) {
                props.clear()
            }
        }
        return props
    }

    private fun saveLocked(props: Properties) {
        val parent = file.parentFile
        parent?.mkdirs()
        val tmp = File(parent ?: File("."), "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                props.store(out, null)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}

/**
 * Per-game save sync switch (#17): every game syncs by default once signed in (Owner ruling
 * 2026-12-05). Opt-outs are stored per 16-hex-character title ID in the app's own settings (never
 * in the user folder) so they survive app restarts.
 */
class TitleSyncPrefs(private val store: SyncPreferenceStore) {
    /** True when [titleId] should sync (default: true). */
    fun isSyncEnabled(titleId: String): Boolean =
        store.getBoolean(keyFor(titleId), true)

    /** True when the 3DS title with [titleId] should sync (default: true). */
    fun isSyncEnabled(titleId: Long): Boolean =
        isSyncEnabled(AzaharLayout.titleId(titleId))

    /** Turns sync off (`false`) or back on (`true`) for [titleId]. */
    fun setSyncEnabled(titleId: String, enabled: Boolean) {
        val key = keyFor(titleId)
        if (enabled) {
            store.remove(key)
        } else {
            store.putBoolean(key, false)
        }
    }

    /** Turns sync off (`false`) or back on (`true`) for the 3DS title with [titleId]. */
    fun setSyncEnabled(titleId: Long, enabled: Boolean) =
        setSyncEnabled(AzaharLayout.titleId(titleId), enabled)

    private fun keyFor(titleId: String): String =
        "$KEY_PREFIX${titleId.trim().lowercase(Locale.ROOT)}"

    companion object {
        private const val KEY_PREFIX = "sync_enabled_"
    }
}

/**
 * Tracks whether the signed-in save-sync service currently needs a fresh sign-in (#36).
 */
interface NeedsSignInStore {
    fun isNeeded(): Boolean
    fun setNeeded(needed: Boolean)

    /** In-memory default for tests and callers that do not persist the flag. */
    class Memory(initial: Boolean = false) : NeedsSignInStore {
        @Volatile
        private var flag = initial

        override fun isNeeded(): Boolean = flag

        override fun setNeeded(needed: Boolean) {
            flag = needed
        }
    }
}

/** [NeedsSignInStore] backed by a [SyncPreferenceStore]. */
class PreferenceNeedsSignInStore(private val store: SyncPreferenceStore) : NeedsSignInStore {
    override fun isNeeded(): Boolean = store.getBoolean(KEY_NEEDS_SIGN_IN, false)

    override fun setNeeded(needed: Boolean) {
        if (needed) {
            store.putBoolean(KEY_NEEDS_SIGN_IN, true)
        } else {
            store.remove(KEY_NEEDS_SIGN_IN)
        }
    }

    companion object {
        const val KEY_NEEDS_SIGN_IN = "needs_sign_in"
    }
}
