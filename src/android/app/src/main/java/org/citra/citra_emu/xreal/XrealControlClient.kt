// Copyright 2026 Azahar-Universal Contributors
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

class XrealControlClient(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Object()
    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val pollRequested = AtomicBoolean(false)

    @Volatile
    private var snapshot = XrealControlSnapshot()

    @Volatile
    private var onSnapshot: ((XrealControlSnapshot) -> Unit)? = null

    private var worker: Thread? = null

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
        stop()
        onSnapshot = callback
        snapshot = XrealControlSnapshot()
        stopRequested.set(false)
        pollRequested.set(false)
        running.set(true)
        worker = Thread({ runLoop() }, "XrealControlClient").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        stopRequested.set(true)
        synchronized(lock) {
            lock.notifyAll()
        }
        val t = worker
        worker = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(1000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun requestImmediatePoll() {
        pollRequested.set(true)
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    private fun publishIfChanged(next: XrealControlSnapshot) {
        if (snapshot == next) return
        snapshot = next
        onSnapshot?.invoke(next)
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

    private fun openControlSocket(): Socket? {
        val ethNetworks = ethernetNetworks()
        // Try bound USB Ethernet networks first so Android routes link-local 169.254.x.x cleanly.
        for (network in ethNetworks) {
            for (host in XrealProtocol.CONTROL_HOSTS) {
                if (stopRequested.get()) return null
                val sock = tryConnect(host, network)
                if (sock != null) return sock
            }
        }
        // Fallback to default routing if OS routes link-local directly.
        for (host in XrealProtocol.CONTROL_HOSTS) {
            if (stopRequested.get()) return null
            val sock = tryConnect(host, null)
            if (sock != null) return sock
        }
        return null
    }

    private fun tryConnect(host: String, network: Network?): Socket? {
        val socket = Socket()
        return try {
            network?.bindSocket(socket)
            socket.soTimeout = READ_TIMEOUT_MS
            socket.connect(InetSocketAddress(host, XrealProtocol.CONTROL_PORT), CONNECT_TIMEOUT_MS)
            Log.info("[Xreal] Control channel connected to $host:${XrealProtocol.CONTROL_PORT}")
            socket
        } catch (_: IOException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            null
        } catch (_: SecurityException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            null
        }
    }

    private fun runLoop() {
        var txCounter = 0
        val recvBuf = ByteArray(4096)

        while (!stopRequested.get()) {
            val socket = openControlSocket()
            if (socket == null) {
                publishIfChanged(XrealControlSnapshot())
                synchronized(lock) {
                    if (!stopRequested.get() && !pollRequested.getAndSet(false)) {
                        try {
                            lock.wait(RECONNECT_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                }
                continue
            }

            var local = XrealControlSnapshot(linkActive = true)
            publishIfChanged(local)

            val framer = XrealProtocol.ControlFramer()
            var nextPollAt = System.currentTimeMillis()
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

                while (!stopRequested.get() && linkOk) {
                    val now = System.currentTimeMillis()
                    if (pollRequested.getAndSet(false) || now >= nextPollAt) {
                        sendQueries()
                        nextPollAt = now + POLL_INTERVAL_MS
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
                                val value = reply.value.toInt()
                                local = when (frame.magic) {
                                    XrealProtocol.MAGIC_STEREO_GET -> {
                                        local.copy(stereoState = value)
                                    }

                                    XrealProtocol.MAGIC_ULTRAWIDE_GET -> {
                                        local.copy(ultrawideState = value)
                                    }

                                    XrealProtocol.MAGIC_EDID_GET -> {
                                        local.copy(edidMode = value)
                                    }

                                    else -> {
                                        local
                                    }
                                }
                                publishIfChanged(local)
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Socket closed or USB unplugged.
            } finally {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
                Log.info("[Xreal] Control channel disconnected")
                publishIfChanged(XrealControlSnapshot())
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 600
        private const val READ_TIMEOUT_MS = 150
        private const val RECONNECT_INTERVAL_MS = 1500L
        private const val POLL_INTERVAL_MS = 1500L
        private const val EVENT_DEBOUNCE_MS = 300L
    }
}
