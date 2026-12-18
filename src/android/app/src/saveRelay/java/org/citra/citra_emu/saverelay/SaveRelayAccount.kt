// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.citra.citra_emu.BuildConfig
import org.saverelay.LoopbackSignIn
import org.saverelay.SaveRelay

/**
 * The sign-in screen's calls into save-relay (#27, #28, #29, save-relay#732), answered as
 * save-relay's JSON envelope. Compiled only when the build links save-relay (`docs/save-relay.md`);
 * the screen finds it by name ([SaveSync.accountRelay]), so builds without save-relay have no
 * sign-in at all.
 *
 * Dropbox and Google Drive sign-in go through save-relay's `LoopbackSignIn` (`docs/android.md`,
 * "Browser OAuth"; Google's installed-app client accepts any `http://127.0.0.1:<port>`, so it
 * shares Dropbox's registered loopback redirect): the page opens in a Custom Tab, the browser comes
 * back through [SignInReturnActivity], and the helper finishes the sign-in once the settings screen
 * is in front again ([setForeground]). Two-cloud mirror sign-in uses the same loopback flow over
 * `SaveRelay.mirrorSignInStart` / `SaveRelay.mirrorSignInFinish`. Nextcloud signs in through
 * `SaveRelay.setup` with a server address, user name, and app password. Nothing here logs an
 * address, password, code, state or token.
 */
class SaveRelayAccount(context: Context) : AccountRelay {
    private val relay = SaveRelayLink.shared(context)

    init {
        check(relay.isReady) { "SaveRelay not ready" }
    }

    private val returnLink =
        "intent://signed-in#Intent;scheme=${SignInReturnActivity.SCHEME};" +
            "package=${BuildConfig.APPLICATION_ID};end"

    private val signIn = LoopbackSignIn(
        relay,
        returnLink = returnLink,
        words = LoopbackSignIn.Words(appName = "Azahar")
    )

    private val mirrorSignIn = MirrorLoopbackSignIn(
        relay = relay,
        returnLink = returnLink,
        words = LoopbackSignIn.Words(appName = "Azahar")
    )

    /** The number of the sign-in started last, for [signInFinish] and [signInCancel]. */
    @Volatile
    private var gen = 0

    /** The latest mirror sign-in generation, for [mirrorSignInFinish] and [mirrorSignInCancel]. */
    @Volatile
    private var mirrorGen = 0

    private inline fun safeRelay(code: String, block: () -> String): String =
        try {
            block()
        } catch (_: Exception) {
            envelope(code, null)
        }

    override fun accountStatus(): String = safeRelay("status_failed") { relay.accountStatus() }

    override fun signInStart(service: String, openPage: (String) -> Unit): String = try {
        mirrorSignIn.cancelActive()
        gen = signIn.start(service, device = DEVICE) { url -> openPage(url) }
        OK
    } catch (e: LoopbackSignIn.StartException) {
        startExceptionEnvelope(e)
    } catch (e: Exception) {
        envelope("start_failed", null)
    }

    override fun signInFinish(): String = finishEnvelope(signIn.await(gen))

    override fun signInCancel() = signIn.cancel(gen)

    override fun setupNextcloud(server: String, user: String, password: String): String =
        safeRelay("setup_failed") { relay.setup(server, user, password, device = DEVICE) }

    override fun signOut(): String = safeRelay("sign_out_failed") { relay.signOut() }

    override fun mirrorSignInStart(service: String, openPage: (String) -> Unit): String = try {
        signIn.cancel(gen)
        mirrorGen = mirrorSignIn.start(service, device = DEVICE) { url -> openPage(url) }
        OK
    } catch (e: LoopbackSignIn.StartException) {
        startExceptionEnvelope(e)
    } catch (e: Exception) {
        envelope("start_failed", null)
    }

    override fun mirrorSignInFinish(): String = finishEnvelope(mirrorSignIn.await(mirrorGen))

    override fun mirrorSignInCancel() = mirrorSignIn.cancelActive()

    override fun mirrorOff(): String = safeRelay("mirror_off_failed") { relay.mirrorOff() }

    override fun mirrorStatus(): String =
        safeRelay("mirror_status_failed") { relay.mirrorStatus() }

    override fun mirrorSync(): String = safeRelay("mirror_sync_failed") { relay.mirrorSync() }

    override fun setForeground(active: Boolean) {
        signIn.setForeground(active)
        mirrorSignIn.setForeground(active)
    }

    private fun startExceptionEnvelope(e: LoopbackSignIn.StartException): String {
        val code = if (e.message?.contains("not registered", ignoreCase = true) == true) {
            "not_registered"
        } else {
            "start_failed"
        }
        return envelope(code, e.message)
    }

    private fun finishEnvelope(failure: String?): String {
        if (failure == null) return OK
        return when {
            failure == "cancelled" -> envelope("cancelled", null)

            failure == "another sign-in started" -> envelope("superseded", null)

            failure == "interrupted" -> envelope("interrupted", null)

            failure.contains("reauth", ignoreCase = true) ||
                failure.contains("sign in again", ignoreCase = true) ->
                envelope("reauth_needed", null)

            failure.contains("access_denied", ignoreCase = true) -> envelope("auth_failed", null)

            else -> envelope("sign_in_failed", null)
        }
    }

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

/**
 * Runs `SaveRelay.mirrorSignInStart` / `SaveRelay.mirrorSignInFinish` through the same Custom Tab
 * loopback server + Android 15+ foreground-wait flow as [LoopbackSignIn]. Logs nothing.
 */
private class MirrorLoopbackSignIn(
    private val relay: SaveRelay,
    private val returnLink: String,
    private val words: LoopbackSignIn.Words = LoopbackSignIn.Words(),
    private val redirectUri: String = LoopbackSignIn.DROPBOX_REDIRECT
) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = java.lang.Object()
    private var generation = 0
    private var finished = 0
    private var failed: String? = null
    private var foreground = false
    private var cancelled = false
    private var waiting: ServerSocket? = null

    private val port: Int = URI(redirectUri).port.also {
        require(it in 1..65535) { "redirectUri must name a loopback port" }
    }

    fun setForeground(active: Boolean) {
        synchronized(lock) {
            foreground = active
            if (active) lock.notifyAll()
        }
    }

    fun start(
        service: String,
        device: String? = null,
        root: String? = null,
        open: (String) -> Unit
    ): Int {
        val gen: Int
        synchronized(lock) {
            closeWaiting()
            failed = null
            cancelled = false
            gen = ++generation
            lock.notifyAll()
        }
        val started = relay.mirrorSignInStart(service, redirectUri, device, root)
        val rootObj = parseJson(started)
        if (rootObj?.bool("ok") != true) {
            throw LoopbackSignIn.StartException(errorMessage(rootObj))
        }
        val dataObj = rootObj["data"] as? JsonObject
        val url = dataObj?.text("url")
            ?: throw LoopbackSignIn.StartException("save-relay's answer has no sign-in page")
        val query = try {
            URI(url).rawQuery ?: ""
        } catch (e: URISyntaxException) {
            throw LoopbackSignIn.StartException("save-relay's sign-in page is not a valid address")
        }
        val state = queryParam(query, "state")
            ?: throw LoopbackSignIn.StartException("save-relay's sign-in page has no state")
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4)
                soTimeout = SIGN_IN_TIMEOUT_MS
            }
        } catch (e: Exception) {
            throw LoopbackSignIn.StartException(
                "the sign-in's loopback port $port could not be opened (${e.javaClass.simpleName})"
            )
        }
        synchronized(lock) {
            if (gen != generation || cancelled) {
                try {
                    server.close()
                } catch (_: Exception) {
                }
                if (gen == generation) {
                    failed = "cancelled"
                    finished = gen
                    lock.notifyAll()
                }
                return gen
            }
            waiting = server
        }
        try {
            Thread({ listen(server, state, gen) }, "save-relay mirror sign-in").start()
        } catch (t: Throwable) {
            cancel(gen)
            throw t
        }
        try {
            open(url)
        } catch (t: Throwable) {
            cancel(gen)
            throw t
        }
        return gen
    }

    fun await(gen: Int): String? {
        if (gen <= 0) return "cancelled"
        synchronized(lock) {
            while (finished < gen && generation == gen) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return "interrupted"
                }
            }
            return if (generation != gen) "another sign-in started" else failed
        }
    }

    fun cancel(gen: Int) {
        synchronized(lock) {
            if (gen != generation) return
            cancelled = true
            closeWaiting()
            lock.notifyAll()
        }
    }

    fun cancelActive() {
        synchronized(lock) {
            cancelled = true
            closeWaiting()
            lock.notifyAll()
        }
    }

    private fun closeWaiting() {
        try {
            waiting?.close()
        } catch (_: Exception) {
        }
        waiting = null
    }

    private fun listen(server: ServerSocket, state: String, gen: Int) {
        var error: String? = try {
            serve(server, state, gen)
        } catch (e: Exception) {
            if (synchronized(lock) { cancelled }) {
                "cancelled"
            } else {
                "the sign-in stopped (${e.javaClass.simpleName})"
            }
        } finally {
            try {
                server.close()
            } catch (_: Exception) {
            }
            synchronized(lock) { if (waiting === server) waiting = null }
        }
        synchronized(lock) {
            if (gen == generation) {
                if (cancelled && error == null) error = "cancelled"
                failed = error
                finished = gen
                lock.notifyAll()
            }
        }
    }

    private fun serve(server: ServerSocket, state: String, gen: Int): String? {
        val deadline = System.nanoTime() + SIGN_IN_TIMEOUT_MS * 1_000_000L
        while (true) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw SocketTimeoutException("sign-in timed out")
            server.soTimeout = remainingMs
            val socket: Socket = try {
                server.accept()
            } catch (e: SocketException) {
                if (server.isClosed) return "cancelled"
                throw e
            }
            try {
                socket.soTimeout = REQUEST_TIMEOUT_MS
                val input = socket.getInputStream()
                val line = readLine(input)
                var headerCount = 0
                while (headerCount++ < MAX_HEADERS && readLine(input).isNotEmpty()) {
                }
                val space = line.lastIndexOf(' ')
                val target = if (line.startsWith("GET ") && space > 4) {
                    line.substring(4, space)
                } else {
                    ""
                }
                val query = target.substringAfter('?', "")
                val code = queryParam(query, "code")
                val err = queryParam(query, "error")
                if ((code == null && err == null) || queryParam(query, "state") != state) {
                    reply(socket.getOutputStream(), 404, page(words.notThis))
                    continue
                }
                if (err != null) {
                    reply(socket.getOutputStream(), 200, page(words.cancelled))
                    val desc = queryParam(query, "error_description")?.takeIf { it.isNotEmpty() }
                    return if (err.equals("access_denied", ignoreCase = true)) {
                        err
                    } else {
                        desc ?: err.ifEmpty { "cancelled" }
                    }
                }
                reply(socket.getOutputStream(), 200, returnPage())
                closeQuietly(socket)
                try {
                    server.close()
                } catch (_: Exception) {
                }
                if (!waitForNetwork(gen)) return "cancelled"
                return finish(redirectBase() + target, gen)
            } catch (_: SocketTimeoutException) {
                // Wait for the next connection.
            } catch (e: SocketException) {
                if (synchronized(lock) { cancelled }) return "cancelled"
            } finally {
                closeQuietly(socket)
            }
        }
    }

    private fun finish(redirectUrl: String, gen: Int): String? {
        var error: String? = null
        for (attempt in 1..LoopbackSignIn.FINISH_TRIES) {
            if (synchronized(lock) { generation != gen || cancelled }) return "cancelled"
            val answer = relay.mirrorSignInFinish(redirectUrl)
            val rootObj = parseJson(answer)
            if (rootObj?.bool("ok") == true) return null
            error = errorMessage(rootObj)
            val errObj = rootObj?.get("error") as? JsonObject
            val code = errObj?.text("code")
            if (code != "server_unreachable" && code != "server_error") break
            if (attempt < LoopbackSignIn.FINISH_TRIES) {
                val deadline = System.currentTimeMillis() + LoopbackSignIn.FINISH_RETRY_MS
                synchronized(lock) {
                    while (generation == gen && !cancelled) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0L) break
                        try {
                            lock.wait(remaining)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return error
                        }
                    }
                    if (generation != gen || cancelled) return "cancelled"
                }
            }
        }
        return error
    }

    private fun waitForNetwork(gen: Int): Boolean {
        val deadline = System.nanoTime() + FOREGROUND_TIMEOUT_MS * 1_000_000L
        synchronized(lock) {
            while (!foreground && generation == gen && !cancelled) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) return false
                try {
                    lock.wait(minOf(FOREGROUND_POLL_MS, remainingMs))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return generation == gen && !cancelled
        }
    }

    private fun redirectBase(): String {
        val uri = URI(redirectUri)
        return "${uri.scheme}://${uri.rawAuthority}"
    }

    private fun returnPage(): String {
        val href = html(returnLink)
        return head() + "<h2>" + html(words.returning) + "</h2><p>" + html(words.goBack) + "</p>" +
            "<p><a href=\"" + href + "\" style=\"display:inline-block;padding:16px 28px;" +
            "border-radius:26px;background:#1a73e8;color:#fff;font-size:20px;" +
            "text-decoration:none\">" +
            html(words.button) + "</a></p>" +
            "<script>location.replace(" + jsString(returnLink) + ")</script>"
    }

    private fun page(text: String): String =
        head() + "<h2>" + html(words.appName) + "</h2><p>" + html(text) + "</p>"

    private fun head(): String =
        "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\">" +
            "<title>" + html(words.appName) + "</title>" +
            "<body style=\"font-family:sans-serif;padding:2em;text-align:center\">"

    private companion object {
        const val SIGN_IN_TIMEOUT_MS = 15 * 60 * 1000
        const val REQUEST_TIMEOUT_MS = 5000
        const val FOREGROUND_POLL_MS = 500L
        const val FOREGROUND_TIMEOUT_MS = 2 * 60 * 1000L
        const val MAX_LINE = 8192
        const val MAX_HEADERS = 64

        fun closeQuietly(socket: Socket) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }

        fun readLine(input: InputStream): String {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < MAX_LINE) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                bytes.write(c)
            }
            return String(bytes.toByteArray(), StandardCharsets.UTF_8).trim()
        }

        fun reply(out: OutputStream, status: Int, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val reason = if (status == 200) "OK" else "Not Found"
            val headers = "HTTP/1.1 $status $reason\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }

        fun queryParam(query: String, name: String): String? {
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == name) {
                    return try {
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                }
            }
            return null
        }

        fun html(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

        fun jsString(text: String): String {
            val out = StringBuilder("\"")
            for (c in text) {
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)

                    c < ' ' || c == '<' || c == '>' || c == '&' || c == '\'' ->
                        out.append(String.format("\\u%04x", c.code))

                    else -> out.append(c)
                }
            }
            return out.append('"').toString()
        }

        fun parseJson(line: String): JsonObject? = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (_: Exception) {
            null
        }

        fun errorMessage(root: JsonObject?): String {
            val errObj = root?.get("error") as? JsonObject
            return errObj?.text("message")?.takeIf { it.isNotEmpty() }
                ?: "save-relay could not sign in"
        }

        fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        fun JsonObject.bool(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
