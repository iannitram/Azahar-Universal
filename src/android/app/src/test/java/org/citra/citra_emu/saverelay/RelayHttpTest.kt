// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay's HTTP for any method (#30).
//
// A local mock server and invented paths, names and bytes only: no real account or save (M14).

package org.citra.citra_emu.saverelay

import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RelayHttpTest {
    private lateinit var server: MockWebServer
    private val logged = mutableListOf<String>()
    private val http = RelayHttp(connectTimeoutMs = 2_000, readTimeoutMs = 2_000, log = {
        logged +=
            it
    })

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun url(path: String) = server.url(path).toString()

    @Test
    fun propfindListingIsSentWithItsBodyAndDepth() {
        val listing = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"/>"
        server.enqueue(
            MockResponse().setResponseCode(
                207
            ).setHeader("Content-Type", "application/xml").setBody(listing)
        )
        val query = "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getetag/></d:prop></d:propfind>"

        val answer = http.send(
            "PROPFIND",
            url("/remote.php/dav/files/someone/save-relay/"),
            "Depth: 1\nContent-Type: application/xml\nContent-Length: 999\nHost: elsewhere",
            query.toByteArray(),
            0
        )

        assertNotNull(answer)
        assertEquals(207, answer!!.status)
        assertEquals(listing, String(answer.body))
        assertTrue(answer.headers, answer.headers.contains("Content-Type: application/xml"))
        val request = server.takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("1", request.getHeader("Depth"))
        assertEquals("identity", request.getHeader("Accept-Encoding"))
        // Content-Length and Host come from the body and the URL, not from the lines given.
        assertEquals(query.length.toString(), request.getHeader("Content-Length"))
        assertFalse(request.getHeader("Host")!!.contains("elsewhere"))
        assertEquals(query, request.body.readUtf8())
        assertNull(http.lastFailure)
    }

    @Test
    fun uploadsAndAnEmptyPutAndMkcol() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        val bytes = ByteArray(70_000) { (it % 251).toByte() }

        assertEquals(
            201,
            http.send("PUT", url("/dav/game/rev/2/save.bin"), null, bytes, 0)!!.status
        )
        assertEquals(
            201,
            http.send("PUT", url("/dav/game/empty.bin"), null, ByteArray(0), 0)!!.status
        )
        assertEquals(
            201,
            http.send("MKCOL", url("/dav/game/rev/3/"), null, ByteArray(0), 0)!!.status
        )

        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertArrayEquals(bytes, put.body.readByteArray())
        val empty = server.takeRequest()
        assertEquals("PUT", empty.method)
        assertEquals("0", empty.getHeader("Content-Length"))
        val mkcol = server.takeRequest()
        assertEquals("MKCOL", mkcol.method)
        assertEquals(0L, mkcol.bodySize)
    }

    @Test
    fun moveCarriesDestinationAndOverwrite() {
        server.enqueue(MockResponse().setResponseCode(201))
        val target = url("/dav/game/state.json")

        val answer = http.send(
            "MOVE",
            url("/dav/game/state.json.tmp"),
            "Destination: $target\nOverwrite: T",
            ByteArray(0),
            0
        )

        assertEquals(201, answer!!.status)
        val request = server.takeRequest()
        assertEquals("MOVE", request.method)
        assertEquals(target, request.getHeader("Destination"))
        assertEquals("T", request.getHeader("Overwrite"))
    }

    @Test
    fun aMethodTheServerRefusesIsItsAnswer() {
        server.enqueue(MockResponse().setResponseCode(405).setBody("not here"))

        val answer = http.send(
            "COPY",
            url("/dav/game/a"),
            "Destination: ${url("/dav/game/b")}",
            ByteArray(0),
            0
        )

        assertEquals(405, answer!!.status)
        assertEquals("not here", String(answer.body))
    }

    @Test
    fun aRequestOkHttpRefusesIsAFailureNotACrash() {
        // GET cannot carry a body: OkHttp refuses to build it.
        val answer = http.send("GET", url("/dav/game/secret-name"), null, "x".toByteArray(), 0)

        assertNull(answer)
        assertEquals(0, server.requestCount)
        assertTrue(http.lastFailure!!.startsWith("IllegalArgumentException (GET http://"))
        assertFalse(logged.single().contains("secret-name"))
    }

    @Test
    fun anUnreachableServerIsAFailureThatNamesOnlyTheServer() {
        val port = ServerSocket(0).use { it.localPort } // free, then closed: nothing listens there
        val answer = http.send(
            "PROPFIND",
            "http://user:password@127.0.0.1:$port/remote.php/dav/files/someone/?q=token",
            "Authorization: Basic c2VjcmV0",
            ByteArray(0),
            0
        )

        assertNull(answer)
        val line = logged.single()
        assertTrue(line, line.endsWith("(PROPFIND http://127.0.0.1:$port)"))
        for (secret in listOf("someone", "password", "token", "c2VjcmV0", "remote.php")) {
            assertFalse(line, line.contains(secret))
        }
    }

    @Test
    fun theBodyIsCutAtOneByteOverTheLimit() {
        server.enqueue(MockResponse().setBody("x".repeat(100)))
        server.enqueue(MockResponse().setBody("y".repeat(100)))

        assertEquals(11, http.send("GET", url("/dav/a"), null, ByteArray(0), 10)!!.body.size)
        assertEquals(100, http.send("GET", url("/dav/b"), null, ByteArray(0), 0)!!.body.size)
    }

    @Test
    fun everyRequestOpensAFreshConnectionSoAClosedOneIsNeverReused() {
        // The server drops the connection after each answer, as a web server does with an idle
        // keep-alive connection. A MOVE or MKCOL is not safe to resend, so no connection is reused.
        server.enqueue(
            MockResponse().setBody("first").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
        )
        server.enqueue(MockResponse().setBody("second"))

        assertEquals("first", String(http.send("GET", url("/dav/a"), null, ByteArray(0), 0)!!.body))
        val again = http.send("PROPFIND", url("/dav/b"), "Depth: 0", ByteArray(0), 0)

        assertNotNull(http.lastFailure ?: "no failure", again)
        assertEquals("second", String(again!!.body))
        assertEquals(0, server.takeRequest().sequenceNumber)
        assertEquals(0, server.takeRequest().sequenceNumber)
    }

    @Test
    fun redirectsAreHandedBackNotFollowed() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url("/elsewhere")))

        val answer = http.send("GET", url("/dav/a"), null, ByteArray(0), 0)

        assertEquals(302, answer!!.status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aPostWithoutATypeIsOctetStreamAndGzipIsNotUndone() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Encoding", "gzip").setBody("raw")
        )

        http.send("POST", url("/2/files/download"), "Dropbox-API-Arg: {}", ByteArray(0), 0)
        val gz = http.send("GET", url("/dav/z"), "Accept-Encoding: gzip", ByteArray(0), 0)

        val post = server.takeRequest()
        assertEquals("application/octet-stream", post.getHeader("Content-Type"))
        assertEquals("identity", post.getHeader("Accept-Encoding"))
        assertEquals("gzip", server.takeRequest().getHeader("Accept-Encoding"))
        // save-relay asked for gzip itself, so the bytes come back as the server sent them.
        assertEquals("raw", String(gz!!.body))
    }

    @Test
    fun a408WithoutRetryAfterReachesTheCallerAndIsNotSentAgain() {
        server.enqueue(MockResponse().setResponseCode(408).setBody("too slow"))
        server.enqueue(MockResponse().setResponseCode(201).setBody("second"))

        val answer = http.send(
            "MOVE",
            url("/dav/a"),
            "Destination: " + url("/dav/b"),
            ByteArray(0),
            0
        )

        assertEquals(408, answer!!.status)
        assertEquals("too slow", String(answer.body))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun a503WithRetryAfterZeroReachesTheCallerAndIsNotSentAgain() {
        server.enqueue(
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy")
        )
        server.enqueue(MockResponse().setResponseCode(201).setBody("second"))

        val answer = http.send("PUT", url("/dav/a"), null, "data".toByteArray(), 0)

        assertEquals(503, answer!!.status)
        assertEquals("busy", String(answer.body))
        assertTrue(answer.headers, answer.headers.contains("Retry-After: 0"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun lowercasePropfindUsesRootLocaleUnderTurkishDefaultLocale() {
        server.enqueue(MockResponse().setResponseCode(207).setBody("ok"))
        val previous = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val answer = http.send("propfind", url("/dav/a"), "Depth: 0", ByteArray(0), 0)
            assertNotNull(answer)
            assertEquals(207, answer!!.status)
            assertEquals("PROPFIND", server.takeRequest().method)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun a200ResponseCannotSpoofRetryAfterViaHiddenHeader() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("X-Relay-Hidden-Retry-After", "60")
                .setBody("ok")
        )

        val answer = http.send("GET", url("/dav/a"), null, ByteArray(0), 0)

        assertNotNull(answer)
        assertEquals(200, answer!!.status)
        assertFalse(answer.headers, answer.headers.contains("Retry-After:"))
    }

    @Test
    fun defaultCallTimeoutZeroAllowsStreamingResponses() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("streamed"))
        val unlimited = RelayHttp(connectTimeoutMs = 2_000, readTimeoutMs = 2_000)

        val answer = unlimited.send("GET", url("/bulk"), null, ByteArray(0), 0)

        assertNotNull(answer)
        assertEquals(200, answer!!.status)
    }

    @Test
    fun explicitCallTimeoutAbortsSlowResponse() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("too-slow")
                .setHeadersDelay(500, TimeUnit.MILLISECONDS)
        )
        val bounded = RelayHttp(
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_000,
            callTimeoutMs = 50
        )

        val answer = bounded.send("GET", url("/slow"), null, ByteArray(0), 0)

        assertNull(answer)
    }
}
