// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import android.content.Context
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.utils.Log

data class XrealControlSnapshot(
    val linkActive: Boolean = false,
    val stereoState: Int? = null,
    val ultrawideState: Int? = null,
    val edidMode: Int? = null
)

class XrealControlClient(
    context: Context,
    private val shouldProbe: () -> Boolean = { true },
    private val hosts: List<String> = XrealProtocol.CONTROL_HOSTS,
    private val port: Int = XrealProtocol.CONTROL_PORT
) {
    private class Session(val callback: (XrealControlSnapshot) -> Unit) {
        val lock = Object()
        val cancelled = AtomicBoolean(false)
        val pollRequested = AtomicBoolean(false)

        @Volatile
        var activeSocket: Socket? = null

        @Volatile
        var thread: Thread? = null

        fun cancel() {
            cancelled.set(true)
            closeActiveSocket()
            synchronized(lock) {
                lock.notifyAll()
            }
        }

        fun closeActiveSocket() {
            val s = activeSocket
            activeSocket = null
            if (s != null) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private val appContext = context.applicationContext
    private val sessionLock = Object()

    @Volatile
    private var currentSession: Session? = null

    @Volatile
    private var snapshot = XrealControlSnapshot()

    fun currentSnapshot(): XrealControlSnapshot = snapshot

    fun hasXrealUsbDevice(): Boolean {
        val usbManager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return false
        return try {
            usbManager.deviceList.values.any { device ->
                XrealProtocol.isXrealUsbDevice(device.vendorId, device.productId)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun start(callback: (XrealControlSnapshot) -> Unit) {
        val session = Session(callback)
        val previous: Session?
        synchronized(sessionLock) {
            previous = currentSession
            currentSession = session
            snapshot = XrealControlSnapshot()
        }
        previous?.cancel()
        session.thread = Thread({ runLoop(session) }, "XrealControlClient").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val previous: Session?
        synchronized(sessionLock) {
            previous = currentSession
            currentSession = null
            snapshot = XrealControlSnapshot()
        }
        // Cancelling closes any in-flight Socket immediately, so the worker unblocks without
        // blocking the UI thread in join().
        previous?.cancel()
    }

    fun requestImmediatePoll() {
        val s = currentSession ?: return
        s.pollRequested.set(true)
        synchronized(s.lock) {
            s.lock.notifyAll()
        }
    }

    private fun publishIfChanged(session: Session, next: XrealControlSnapshot) {
        if (session.cancelled.get() || currentSession !== session) return
        if (snapshot == next) return
        snapshot = next
        session.callback(next)
    }

    private fun ethernetNetworks(): List<Network> {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return emptyList()
        return try {
            @Suppress("DEPRECATION")
            cm.allNetworks.filter { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun openControlSocket(session: Session): Socket? {
        val ethNetworks = ethernetNetworks()
        for (network in ethNetworks) {
            for (host in hosts) {
                if (session.cancelled.get()) return null
                val sock = tryConnect(session, host, network)
                if (sock != null) return sock
            }
        }
        // Avoid sending unbound link-local TCP probes over default Wi-Fi/Cellular unless an XREAL
        // USB device or display candidate is explicitly detected by shouldProbe().
        if (ethNetworks.isEmpty() && !hasXrealUsbDevice() && !shouldProbe()) {
            return null
        }
        for (host in hosts) {
            if (session.cancelled.get()) return null
            val sock = tryConnect(session, host, null)
            if (sock != null) return sock
        }
        return null
    }

    private fun tryConnect(session: Session, host: String, network: Network?): Socket? {
        val socket = Socket()
        session.activeSocket = socket
        return try {
            if (session.cancelled.get()) {
                socket.close()
                return null
            }
            network?.bindSocket(socket)
            socket.soTimeout = READ_TIMEOUT_MS
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            Log.info("[Xreal] Control channel connected to $host:$port")
            socket
        } catch (_: IOException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            if (session.activeSocket === socket) {
                session.activeSocket = null
            }
            null
        } catch (_: SecurityException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            if (session.activeSocket === socket) {
                session.activeSocket = null
            }
            null
        }
    }

    private fun waitReconnect(session: Session) {
        synchronized(session.lock) {
            if (!session.cancelled.get() && !session.pollRequested.getAndSet(false)) {
                try {
                    session.lock.wait(RECONNECT_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    session.cancelled.set(true)
                }
            }
        }
    }

    private fun runLoop(session: Session) {
        var txCounter = 0
        val recvBuf = ByteArray(4096)

        while (!session.cancelled.get()) {
            if (!shouldProbe() && !hasXrealUsbDevice() && ethernetNetworks().isEmpty()) {
                publishIfChanged(session, XrealControlSnapshot())
                waitReconnect(session)
                continue
            }

            val socket = openControlSocket(session)
            if (socket == null) {
                publishIfChanged(session, XrealControlSnapshot())
                waitReconnect(session)
                continue
            }

            var local = XrealControlSnapshot(linkActive = true)
            var initialPublished = false
            val connectedAt = System.currentTimeMillis()
            var lastRxAt = connectedAt

            val framer = XrealProtocol.ControlFramer()
            var nextPollAt = connectedAt
            var linkOk = true

            try {
                val out = socket.getOutputStream()
                val input = socket.getInputStream()

                fun sendQueries() {
                    out.write(
                        XrealProtocol.buildRpcGetRequest(
                            XrealProtocol.MAGIC_STEREO_GET,
                            txCounter++
                        )
                    )
                    out.write(
                        XrealProtocol.buildRpcGetRequest(
                            XrealProtocol.MAGIC_ULTRAWIDE_GET,
                            txCounter++
                        )
                    )
                    out.write(
                        XrealProtocol.buildRpcGetRequest(
                            XrealProtocol.MAGIC_EDID_GET,
                            txCounter++
                        )
                    )
                    out.flush()
                }

                while (!session.cancelled.get() && linkOk) {
                    val now = System.currentTimeMillis()
                    if (session.pollRequested.getAndSet(false) || now >= nextPollAt) {
                        sendQueries()
                        nextPollAt = now + POLL_INTERVAL_MS
                    }

                    if (!initialPublished && now - connectedAt >= INITIAL_SETTLE_MS) {
                        initialPublished = true
                        publishIfChanged(session, local)
                    }

                    if (now - lastRxAt >= DEAD_LINK_TIMEOUT_MS) {
                        Log.warning("[Xreal] Control channel timed out waiting for replies")
                        linkOk = false
                        break
                    }

                    val readBytes = try {
                        input.read(recvBuf)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    if (readBytes <= 0) {
                        linkOk = false
                        break
                    }

                    val frames = framer.feed(recvBuf, readBytes)
                    if (framer.droppedBytes > 0L) {
                        Log.warning("[Xreal] Control channel framing desync; reconnecting")
                        linkOk = false
                        break
                    }
                    if (frames.isNotEmpty()) {
                        lastRxAt = System.currentTimeMillis()
                    }

                    var batchUpdated = false
                    for (frame in frames) {
                        when (frame.magic) {
                            XrealProtocol.MAGIC_DP_WORKING_STATE,
                            XrealProtocol.MAGIC_ACTION_EVENT,
                            XrealProtocol.MAGIC_KEY_STATE_CHANGE -> {
                                val sooner = System.currentTimeMillis() + EVENT_DEBOUNCE_MS
                                if (sooner < nextPollAt) {
                                    nextPollAt = sooner
                                }
                            }

                            XrealProtocol.MAGIC_STEREO_GET,
                            XrealProtocol.MAGIC_ULTRAWIDE_GET,
                            XrealProtocol.MAGIC_EDID_GET -> {
                                val reply = XrealProtocol.parseRpcNumericReply(frame)
                                if (reply == null || !reply.isReply || reply.result != 0L) {
                                    continue
                                }
                                val value = XrealProtocol.clampReplyValueToInt(reply.value)
                                local = when (frame.magic) {
                                    XrealProtocol.MAGIC_STEREO_GET -> {
                                        batchUpdated = true
                                        local.copy(stereoState = value)
                                    }

                                    XrealProtocol.MAGIC_ULTRAWIDE_GET -> {
                                        batchUpdated = true
                                        local.copy(ultrawideState = value)
                                    }

                                    XrealProtocol.MAGIC_EDID_GET -> {
                                        batchUpdated = true
                                        local.copy(edidMode = value)
                                    }

                                    else -> {
                                        local
                                    }
                                }
                            }
                        }
                    }

                    val readyToPublish = initialPublished ||
                        (local.stereoState != null && local.ultrawideState != null)
                    if (batchUpdated && readyToPublish) {
                        initialPublished = true
                        publishIfChanged(session, local)
                    }
                }
            } catch (_: IOException) {
                // Socket closed or USB unplugged.
            } finally {
                session.closeActiveSocket()
                Log.info("[Xreal] Control channel disconnected")
                publishIfChanged(session, XrealControlSnapshot())
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 600
        private const val READ_TIMEOUT_MS = 100
        private const val RECONNECT_INTERVAL_MS = 1500L
        private const val POLL_INTERVAL_MS = 1500L
        private const val EVENT_DEBOUNCE_MS = 300L
        private const val INITIAL_SETTLE_MS = 350L
        private const val DEAD_LINK_TIMEOUT_MS = 4500L
    }
}
