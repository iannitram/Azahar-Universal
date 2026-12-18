// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay's HTTP for any method, WebDAV included (#30).

package org.citra.citra_emu.saverelay

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSource

/** One HTTP answer, as save-relay's host hands it back: status, header lines, body. */
class RelayHttpAnswer(val status: Int, val headers: String, val body: ByteArray)

/**
 * The network for save-relay's host, on OkHttp, so that every method save-relay asks for goes
 * out: GET, PUT, POST, DELETE and HEAD for Dropbox and Google Drive, and PROPFIND, MKCOL, MOVE
 * and COPY for Nextcloud and other WebDAV servers. Android's `HttpURLConnection` refuses the
 * WebDAV methods (save-relay's `docs/android.md`, "Methods"), which is why the app brings this.
 *
 * It keeps the rules of save-relay's own `HttpUrlConnectionHost`:
 * - redirects are not followed, so save-relay's core sees every answer;
 * - no transparent gzip: `Accept-Encoding: identity` unless save-relay asks otherwise, so the bytes
 *   and lengths stay the server's;
 * - a POST without a type is sent as `application/octet-stream`;
 * - an empty body is sent as none, unless the method needs one (an empty PUT);
 * - when [send]'s `maxResponseBytes` is not 0, at most `maxResponseBytes + 1` body bytes are read
 *   and handed back, so save-relay can refuse a longer answer as too large;
 * - a transport failure (DNS, TLS, connection, timeout, a request OkHttp refuses) is `null`, and
 *   the one logged line names the exception's class, the method and the server's scheme and host
 *   only: never a path, a query, a header, a body or a credential.
 *
 * @param connectTimeoutMs the connect timeout of each request.
 * @param readTimeoutMs the read timeout of each request (between two reads, not the whole body).
 * @param log where a failure's one line goes, or null.
 * @param callTimeoutMs the overall call timeout of each request.
 */
private const val HIDDEN_RETRY_AFTER = "X-Relay-Hidden-Retry-After"

private val hideRetryAfter = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val value = response.header("Retry-After")
    val hasHidden = response.header(HIDDEN_RETRY_AFTER) != null
    if (value != null && (response.code == 408 || response.code == 503)) {
        response.newBuilder()
            .removeHeader(HIDDEN_RETRY_AFTER)
            .removeHeader("Retry-After")
            .header(HIDDEN_RETRY_AFTER, value)
            .build()
    } else if (hasHidden) {
        response.newBuilder().removeHeader(HIDDEN_RETRY_AFTER).build()
    } else {
        response
    }
}

private val restoreRetryAfter = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val value = response.header(HIDDEN_RETRY_AFTER)
    if (value == null || (response.code != 408 && response.code != 503)) {
        response
    } else {
        response.newBuilder()
            .removeHeader(HIDDEN_RETRY_AFTER)
            .header("Retry-After", value)
            .build()
    }
}

class RelayHttp(
    connectTimeoutMs: Long = 20_000,
    readTimeoutMs: Long = 60_000,
    private val log: ((String) -> Unit)? = null,
    callTimeoutMs: Long = 0L
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .apply {
            if (callTimeoutMs > 0L) callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        }
        .followRedirects(false)
        .followSslRedirects(false)
        // Off: OkHttp's retry-on-failure flag also re-sends after HTTP 408 (no delaying
        // Retry-After), so save-relay would see the second answer and a MOVE/PUT could hit
        // the server twice. Every answer goes back unchanged, one request each.
        .retryOnConnectionFailure(false)
        // No reuse of a pooled connection, which may have gone stale: OkHttp would fail a
        // MOVE or MKCOL it cannot safely resend. Every request opens its own connection.
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        // OkHttp re-sends after a 503 with `Retry-After: 0` whatever the flag says. The network
        // interceptor hides that header from it, the application one puts it back for the caller.
        .addNetworkInterceptor(hideRetryAfter)
        .addInterceptor(restoreRetryAfter)
        .build()

    /**
     * The latest transport failure, for an error message on screen: the exception's class, the
     * method and the server, as in "UnknownHostException (PROPFIND https://cloud.example.org)".
     * Null after a request that got an answer.
     */
    @Volatile
    var lastFailure: String? = null
        private set

    /** Sends one request; null on a transport failure. [headers] are `Name: value` lines. */
    fun send(
        method: String,
        url: String,
        headers: String?,
        body: ByteArray,
        maxResponseBytes: Long
    ): RelayHttpAnswer? {
        try {
            val normalizedMethod = method.uppercase(Locale.ROOT)
            val lines = Headers.Builder()
            var contentType = false
            var encoding = false
            headers?.split('\n')?.forEach { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) return@forEach
                val name = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                // OkHttp writes these from the body and the URL.
                if (name.equals("Content-Length", true) || name.equals("Host", true)) return@forEach
                if (name.equals("Content-Type", true)) contentType = true
                if (name.equals("Accept-Encoding", true)) encoding = true
                lines.add(name, value)
            }
            if (normalizedMethod == "POST" && !contentType) {
                lines.add("Content-Type", "application/octet-stream")
            }
            if (!encoding) lines.add("Accept-Encoding", "identity")
            // The type travels in the header above; the body carries none of its own.
            val requestBody = if (body.isNotEmpty() || normalizedMethod in NEEDS_BODY) {
                body.toRequestBody(null)
            } else {
                null
            }
            val request = Request.Builder()
                .url(url)
                .headers(lines.build())
                .method(normalizedMethod, requestBody)
                .build()
            client.newCall(request).execute().use { response ->
                val status = response.code
                if (status !in 100..599) throw IOException("no HTTP status")
                val text = StringBuilder()
                for ((name, value) in response.headers) {
                    text.append(name).append(": ").append(value).append('\n')
                }
                val answer = response.body?.source()?.let { read(it, maxResponseBytes) }
                    ?: ByteArray(0)
                lastFailure = null
                return RelayHttpAnswer(status, text.toString(), answer)
            }
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            val why = "${e.javaClass.simpleName} ($method ${server(url)})"
            lastFailure = why
            log?.invoke("save-relay http failed: $why")
            return null
        }
    }

    private companion object {
        // Methods OkHttp sends only with a body; an empty one is sent as zero bytes.
        val NEEDS_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")

        // The whole body, or at most `max + 1` bytes of it when `max` is not 0.
        fun read(source: BufferedSource, max: Long): ByteArray {
            require(max >= 0) { "maxResponseBytes must be non-negative" }
            val ceiling = Int.MAX_VALUE.toLong()
            val limit = if (max > 0 && max < ceiling) max + 1 else ceiling
            val out = Buffer()
            var total = 0L
            while (total < limit) {
                val n = source.read(out, minOf(16L * 1024, limit - total))
                if (n < 0) break
                total += n
            }
            return out.readByteArray()
        }

        // scheme://host[:port] only: a path can hold an account name.
        fun server(url: String): String = try {
            val u = java.net.URL(url)
            u.protocol + "://" + u.host + (if (u.port >= 0) ":" + u.port else "")
        } catch (e: Exception) {
            "an unreadable address"
        }
    }
}
