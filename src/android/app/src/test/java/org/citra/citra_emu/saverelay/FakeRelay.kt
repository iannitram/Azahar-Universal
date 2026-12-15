// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).
//
// A fake of save-relay for the sync hooks' JVM tests: it answers pull, push, checkpoint and
// status with save-relay's envelope and follows save-relay's decision table (`src/plan.rs`,
// `src/sync.rs` there) for one service, kept in memory. Synthetic data only (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The service side: one game's current revision, its older entries (backups) and its mark. */
class FakeService {
    data class Revision(
        val number: Long,
        val device: String,
        val time: Long,
        val files: Map<String, ByteArray>
    )

    var current: Revision? = null
    val backups = mutableListOf<Revision>()

    /** The open-elsewhere mark: the device that has the game open, or null. */
    var mark: String? = null
    var reachable = true

    /** The injectable clock: seconds since the epoch, moved on by the tests. */
    var now = 1_800_000_000L

    fun stamp(t: Long) = "t$t"

    /** Another device's push, as the console app makes one. */
    fun pushFrom(device: String, files: Map<String, ByteArray>) {
        current?.let { backups += it }
        current = Revision((current?.number ?: 0) + 1, device, ++now, files)
    }
}

/**
 * One device's save-relay over a [FakeService]: it keeps what this device last synced (the
 * library's `last` record) and works on the folder it is given, as the real one does.
 */
class FakeRelay(val service: FakeService, val device: String = "tablet") : RelayClient {
    /** What this device last synced: revision and file hashes. */
    var last: Pair<Long, Map<String, String>>? = null

    /** Calls in order, as "<command>[:<resolve>]". */
    val calls = mutableListOf<String>()

    /** When set, the next pull throws after writing this many files (a kill mid-download). */
    var cutPullAfter: Int? = null

    /** When set, every call answers this error code. */
    var failWith: String? = null

    override fun pull(manifestJson: String, savesDir: String, resolve: String?): String =
        sync("pull", manifestJson, savesDir, resolve, launch = true, keepMark = true)

    override fun push(manifestJson: String, savesDir: String, resolve: String?): String =
        sync("push", manifestJson, savesDir, resolve, launch = false, keepMark = false)

    override fun checkpoint(manifestJson: String, savesDir: String, resolve: String?): String =
        sync("checkpoint", manifestJson, savesDir, resolve, launch = false, keepMark = true)

    override fun status(manifestJson: String, savesDir: String): String {
        calls += "status"
        failWith?.let { return error("status", it) }
        val server = if (service.reachable) {
            service.current?.let { side(it.device, it.time, it.number) } ?: "null"
        } else {
            "null"
        }
        return """{"ok":true,"command":"status","data":""" +
            """{"reachable":${service.reachable},"server":$server}}"""
    }

    private fun scan(dir: File): Map<String, ByteArray> = dir.walkTopDown()
        .filter { it.isFile }
        .associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }
        .filterKeys { it.startsWith("savedata/") || it.startsWith("extdata/") }

    private fun hashes(files: Map<String, ByteArray>) =
        files.mapValues { SaveMap.sha256(it.value.inputStream()) }

    private fun same(a: Map<String, ByteArray>, b: Map<String, String>) = hashes(a) == b

    private fun side(device: String, time: Long, revision: Long?) =
        """{"device":"$device","time":"${service.stamp(time)}","revision":${revision ?: "null"}}"""

    private fun error(command: String, code: String) =
        """{"ok":false,"command":"$command","error":{"code":"$code","message":"fake $code","class":"fatal"}}"""

    private fun sync(
        command: String,
        manifestJson: String,
        savesDir: String,
        resolve: String?,
        launch: Boolean,
        keepMark: Boolean
    ): String {
        calls += if (resolve == null) command else "$command:$resolve"
        failWith?.let { return error(command, it) }
        val game = Json.parseToJsonElement(manifestJson).jsonObject["id"]!!.jsonPrimitive.content
        require(game.startsWith("3ds-"))
        val cmd = if (command == "checkpoint") "push" else command
        if (!service.reachable) {
            return answer(cmd, if (launch) "offline" else "deferred")
        }
        val markOther = service.mark?.takeIf { it != device }
        if (launch && markOther != null) {
            return """{"ok":true,"command":"pull","data":{"action":"held",""" +
                """"held":{"device":"$markOther","since":"x"}}}"""
        }
        val dir = File(savesDir)
        val local = scan(dir)
        val server = service.current
        val last = this.last
        var decision = when {
            server == null -> if (local.isEmpty()) "noop" else "push"

            last == null -> when {
                same(local, hashes(server.files)) -> "adopt"
                local.isEmpty() -> "pull"
                else -> "conflict"
            }

            local.isEmpty() && server.files.isNotEmpty() -> "pull"

            else -> {
                val localChanged = !same(local, last.second)
                val serverChanged = server.number != last.first
                when {
                    !localChanged && !serverChanged -> "noop"
                    localChanged && !serverChanged -> "push"
                    !localChanged -> if (launch) "pull" else "noop"
                    same(local, hashes(server.files)) -> "adopt"
                    else -> "conflict"
                }
            }
        }
        if (decision == "conflict") {
            when (resolve) {
                SyncEngine.KEEP_SERVER -> {
                    service.backups += FakeService.Revision(0, device, ++service.now, local)
                    decision = "pull"
                }

                SyncEngine.KEEP_LOCAL -> {
                    server?.let { service.backups += it }
                    decision = "push"
                }

                else -> return conflict(cmd, server!!, local)
            }
        }
        when (decision) {
            "pull" -> {
                dir.deleteRecursively()
                dir.mkdirs()
                var written = 0
                for ((path, bytes) in server!!.files) {
                    cutPullAfter?.let {
                        if (written >= it) {
                            cutPullAfter = null
                            throw IllegalStateException("killed mid-download")
                        }
                    }
                    File(dir, path).also { it.parentFile!!.mkdirs() }.writeBytes(bytes)
                    written++
                }
                this.last = server.number to hashes(server.files)
            }

            "adopt" -> this.last = server!!.number to hashes(server.files)

            "push" -> {
                service.pushFrom(device, local)
                this.last = service.current!!.number to hashes(local)
            }
        }
        if (launch) {
            service.mark = device
        } else if (keepMark) {
            if (service.mark == null) service.mark = device
        } else if (service.mark == device) {
            service.mark = null
        }
        val action = when (decision) {
            "pull" -> "pulled"
            "adopt" -> "adopted"
            "push" -> "pushed"
            else -> decision
        }
        return answer(cmd, action)
    }

    private fun answer(command: String, action: String): String {
        val s = service.current?.let { side(it.device, it.time, it.number) } ?: "null"
        return """{"ok":true,"command":"$command","data":{"game":"g","action":"$action",""" +
            """"server":$s,"message":"fake $action","held":null}}"""
    }

    private fun conflict(
        command: String,
        server: FakeService.Revision,
        local: Map<String, ByteArray>
    ): String {
        val l = side(device, service.now, last?.first)
        val s = side(server.device, server.time, server.number)
        check(local.isNotEmpty())
        return """{"ok":true,"command":"$command","data":{"action":"conflict",""" +
            """"server":$s,"local":$l,"held":null}}"""
    }
}

/** Answers the engine's questions from a script and records what the person saw. */
class FakePrompter(
    var held: MutableList<HeldChoice> = mutableListOf(),
    var conflict: MutableList<ConflictChoice> = mutableListOf()
) : SyncPrompter {
    val notices = mutableListOf<String>()
    val progressLines = mutableListOf<String>()
    var heldAsked = 0
    var conflictAsked = 0

    /** Set to simulate the person stopping the game during the sync. */
    var cancelled = false

    override val isCancelled: Boolean get() = cancelled

    /** Run when the held question is asked, before it is answered (another device quitting). */
    var onHeld: () -> Unit = {}

    override fun progress(text: String) {
        progressLines += text
    }

    override fun notice(text: String) {
        notices += text
    }

    override fun askHeld(gameName: String, device: String, since: String): HeldChoice {
        heldAsked++
        onHeld()
        return held.removeAt(0)
    }

    override fun askConflict(
        gameName: String,
        server: RelaySide?,
        local: RelaySide?
    ): ConflictChoice {
        conflictAsked++
        return conflict.removeAt(0)
    }
}
