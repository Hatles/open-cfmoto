// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.kove

import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.Looper
import dev.zanderp.opencfmoto.BikeMemory
import dev.zanderp.opencfmoto.BikeTelemetryBus
import dev.zanderp.opencfmoto.LinkKind
import dev.zanderp.opencfmoto.LinkState
import dev.zanderp.opencfmoto.LinkStatusBus
import dev.zanderp.opencfmoto.protocol.DashBleCompanion
import dev.zanderp.opencfmoto.protocol.DashInputListener
import dev.zanderp.opencfmoto.protocol.DashProtocolEngine
import dev.zanderp.opencfmoto.protocol.DashProtocolFamily
import dev.zanderp.opencfmoto.protocol.DashProtocolProvider
import dev.zanderp.opencfmoto.protocol.ProtocolInputDecoder
import dev.zanderp.opencfmoto.protocol.kove.KovePacketBuilder.ControlStreamEvent
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Provider strategy (OCP + DIP) for registering the Kove / ThinkerRide engine in [dev.zanderp.opencfmoto.protocol.DashProtocolRegistry].
 */
object KoveProtocolProvider : DashProtocolProvider {
    override val family: DashProtocolFamily = DashProtocolFamily.KOVE
    override val useAsFallback: Boolean = true

    override fun create(context: Context, log: (String) -> Unit): DashProtocolEngine =
        KoveProtocolEngine(context, log)
}

/**
 * Kove / ThinkerRide protocol engine for OpenCfMoto.
 *
 * Hosts the three TCP servers expected by ThinkerRide TFT clusters when the phone joins the bike's
 * SoftAP (`192.168.10.2`):
 *  - `:15456` ([PORT_VIDEO]): 69-byte geometry preamble, H.264 Annex-B video stream, and 2 s keep-alives.
 *  - `:17818` ([PORT_CONTROL]): `TUC GET` negotiation, binary `WifiMessageHead` activation,
 *    `INSIDENAVI` queries, 2026+ security heartbeat echo, and handlebar button decoding.
 *  - `:15457` ([PORT_HEARTBEAT]): dedicated 200 ms binary keep-alive stream.
 */
class KoveProtocolEngine(
    private val context: Context,
    private val log: (String) -> Unit,
    val inputDecoder: ProtocolInputDecoder = KoveInputDecoder(log),
    private val bleFactory: (Context, ProtocolInputDecoder, (String) -> Unit) -> DashBleCompanion = ::KoveBleManager,
) : DashProtocolEngine {

    companion object {
        const val PORT_VIDEO = 15456
        const val PORT_CONTROL = 17818
        const val PORT_HEARTBEAT = 15457

        private const val ACCEPT_TIMEOUT_MS = 5000
        private const val DEDICATED_HB_INTERVAL_MS = 200L
        private const val VIDEO_HB_INTERVAL_MS = 2000L
        private const val HANDSHAKE_SETTLE_DELAY_MS = 100L
        private const val BLE_REINIT_DELAY_MS = 2000L
        private const val RX_LOG_MAX_CHARS = 400
        private const val BIND_ATTEMPTS = 10
        /** Off: tested on a Kove 800X (2026-11-07) — the TFT ignored it and sent no MUSIC keys. */
        private const val MUSIC_ANNOUNCE_ENABLED = false
        private const val MUSIC_ANNOUNCE_INTERVAL_MS = 5000L
        private const val MUSIC_TITLE = "OpenCfMoto"
        private const val MUSIC_AUTHOR = "Android Auto"
        private const val MUSIC_ALBUM = "Kove"
        private const val BIND_RETRY_DELAY_MS = 300L
    }

    override val engineName: String = "Kove / ThinkerRide"
    override val family: DashProtocolFamily = DashProtocolFamily.KOVE
    override val requiresPushVideoRelay: Boolean = true

    private val engineActive = AtomicBoolean(false)
    private val videoSessionOpen = AtomicBoolean(false)
    private val controlSessionOpen = AtomicBoolean(false)
    private val videoStreamLock = Any()
    private val mainLooper = Handler(Looper.getMainLooper())

    private val _framesSent = AtomicInteger(0)
    override val framesSent: Int get() = _framesSent.get()

    private val _lastFrameAt = AtomicLong(0L)
    override val lastFrameAt: Long get() = _lastFrameAt.get()

    /** Diagnostics: last time anything (heartbeat or JSON) arrived from the dash on :17818. */
    private val lastControlRxAt = AtomicLong(0L)
    private val controlHeartbeatsRx = AtomicInteger(0)
    private val controlMessagesRx = AtomicInteger(0)

    override var streamWidth: Int = 0
        private set
    override var streamHeight: Int = 0
        private set

    override val isConnected: Boolean
        get() = engineActive.get() && videoSessionOpen.get()

    val isControlConnected: Boolean
        get() = engineActive.get() && controlSessionOpen.get()

    override val isRunning: Boolean
        get() = engineActive.get()

    override var onDashConnected: (() -> Unit)? = null
    override var onDashDisconnected: (() -> Unit)? = null

    var onTftConnected: (() -> Unit)?
        get() = onDashConnected
        set(value) { onDashConnected = value }

    var onTftDisconnected: (() -> Unit)?
        get() = onDashDisconnected
        set(value) { onDashDisconnected = value }

    private var videoListener: ServerSocket? = null
    private var controlListener: ServerSocket? = null
    private var heartbeatListener: ServerSocket? = null

    private var videoPeer: Socket? = null
    private var controlPeer: Socket? = null
    private var heartbeatPeer: Socket? = null

    @Volatile private var videoOut: OutputStream? = null
    @Volatile private var controlOut: OutputStream? = null

    private var videoAcceptWorker: Thread? = null
    private var controlAcceptWorker: Thread? = null
    private var heartbeatAcceptWorker: Thread? = null

    private var videoKeepAliveWorker: Thread? = null
    private var dedicatedKeepAliveWorker: Thread? = null
    private var musicAnnounceWorker: Thread? = null
    private var videoEofMonitorWorker: Thread? = null

    var bleManager: DashBleCompanion? = null
        private set

    override fun start(
        network: Network?,
        bikeIp: Inet4Address?,
        myIp: Inet4Address?,
        width: Int,
        height: Int,
    ): Boolean {
        stop()
        engineActive.set(true)
        streamWidth = width
        streamHeight = height
        _framesSent.set(0)
        _lastFrameAt.set(0L)

        LinkStatusBus.update(LinkKind.CONTROL, LinkState.CONNECTING, "listening :$PORT_CONTROL")
        LinkStatusBus.update(LinkKind.VIDEO, LinkState.CONNECTING, "listening :$PORT_VIDEO")
        LinkStatusBus.update(LinkKind.HEARTBEAT, LinkState.CONNECTING, "listening :$PORT_HEARTBEAT")
        log("[KOVE] Launching servers (Video :$PORT_VIDEO, Control :$PORT_CONTROL, Heartbeat :$PORT_HEARTBEAT) at ${width}x${height}")

        videoAcceptWorker = spawnDaemon("Kove-VideoAccept") {
            acceptLoop(PORT_VIDEO, myIp, network, { videoListener = it }) { peer ->
                try { videoPeer?.close() } catch (_: Exception) {}
                videoPeer = peer
                log("[KOVE] Dash connected on video port :$PORT_VIDEO (${peer.inetAddress.hostAddress}:${peer.port})")
                LinkStatusBus.update(LinkKind.VIDEO, LinkState.UP, "${peer.inetAddress.hostAddress} :$PORT_VIDEO")
                runVideoSession(peer)
            }
        }

        controlAcceptWorker = spawnDaemon("Kove-ControlAccept") {
            acceptLoop(PORT_CONTROL, myIp, network, { controlListener = it }) { peer ->
                try { controlPeer?.close() } catch (_: Exception) {}
                controlPeer = peer
                log("[KOVE] Dash connected on control port :$PORT_CONTROL (${peer.inetAddress.hostAddress}:${peer.port})")
                LinkStatusBus.update(LinkKind.CONTROL, LinkState.UP, "${peer.inetAddress.hostAddress} :$PORT_CONTROL")
                runControlSession(peer)
            }
        }

        heartbeatAcceptWorker = spawnDaemon("Kove-HbAccept") {
            acceptLoop(PORT_HEARTBEAT, myIp, network, { heartbeatListener = it }) { peer ->
                try { heartbeatPeer?.close() } catch (_: Exception) {}
                heartbeatPeer = peer
                log("[KOVE] Dash connected on heartbeat port :$PORT_HEARTBEAT (${peer.inetAddress.hostAddress}:${peer.port})")
                LinkStatusBus.update(LinkKind.HEARTBEAT, LinkState.UP, "${peer.inetAddress.hostAddress} :$PORT_HEARTBEAT")
                startDedicatedHeartbeatWorker(peer)
            }
        }

        autoStartBleCompanion()
        if (MUSIC_ANNOUNCE_ENABLED) startMusicAnnouncer()
        return true
    }

    override fun stop() {
        if (!engineActive.getAndSet(false)) return
        log("[KOVE] Shutting down Kove protocol engine")

        mainLooper.removeCallbacksAndMessages(null)
        videoSessionOpen.set(false)
        controlSessionOpen.set(false)

        videoKeepAliveWorker?.interrupt()
        dedicatedKeepAliveWorker?.interrupt()
        videoEofMonitorWorker?.interrupt()
        musicAnnounceWorker?.interrupt()
        musicAnnounceWorker = null

        videoKeepAliveWorker = null
        dedicatedKeepAliveWorker = null
        videoEofMonitorWorker = null

        closeQuietly(videoPeer)
        closeQuietly(controlPeer)
        closeQuietly(heartbeatPeer)
        closeQuietly(videoListener)
        closeQuietly(controlListener)
        closeQuietly(heartbeatListener)

        videoPeer = null
        controlPeer = null
        heartbeatPeer = null
        videoListener = null
        controlListener = null
        heartbeatListener = null

        videoOut = null
        controlOut = null

        bleManager?.disconnect()
        bleManager = null
        LinkStatusBus.update(LinkKind.CONTROL, LinkState.DOWN)
        LinkStatusBus.update(LinkKind.VIDEO, LinkState.DOWN)
        LinkStatusBus.update(LinkKind.HEARTBEAT, LinkState.DOWN)
    }

    override fun sendVideoFrame(nalUnits: ByteArray, timestampUs: Long, isKeyFrame: Boolean): Boolean {
        if (!videoSessionOpen.get()) return false
        val out = videoOut ?: return false
        return try {
            synchronized(videoStreamLock) {
                out.write(nalUnits)
                out.flush()
            }
            _framesSent.incrementAndGet()
            _lastFrameAt.set(System.currentTimeMillis())
            true
        } catch (e: Exception) {
            log("[KOVE] Video frame write error: ${e.message}")
            videoSessionOpen.set(false)
            closeQuietly(videoPeer)
            false
        }
    }

    override fun sendHeartbeat() {
        if (!videoSessionOpen.get()) return
        val out = videoOut ?: return
        try {
            val packet = KovePacketBuilder.buildHeartbeatPacket()
            synchronized(videoStreamLock) {
                out.write(packet)
                out.flush()
            }
        } catch (_: Exception) {
            videoSessionOpen.set(false)
            closeQuietly(videoPeer)
        }
    }

    override fun registerInputListener(listener: DashInputListener) {
        inputDecoder.registerInputListener(listener)
    }

    override fun unregisterInputListener(listener: DashInputListener) {
        inputDecoder.unregisterInputListener(listener)
    }

    fun startBle(mac: String) {
        if (bleManager == null) {
            bleManager = bleFactory(context, inputDecoder, log)
        }
        bleManager?.connect(mac)
    }

    private fun autoStartBleCompanion() {
        try {
            if (bleManager == null) {
                bleManager = bleFactory(context, inputDecoder, log)
            }
            val qr = try { BikeMemory.selected(context)?.qr } catch (_: Exception) { null }
            bleManager?.connectOrAutoSelect(preferredMac = qr?.mac, preferredName = qr?.ssid)
        } catch (e: Exception) {
            log("[KOVE] BLE auto-selection warning: ${e.message}")
        }
    }

    // ─── Shared TCP Server Infrastructure ───────────────────────────

    private fun acceptLoop(
        port: Int,
        bindAddress: Inet4Address?,
        network: Network?,
        registerServer: (ServerSocket) -> Unit,
        onClientAccepted: (Socket) -> Unit,
    ) {
        try {
            val server = bindWithRetry(port, bindAddress) ?: return
            registerServer(server)
            log("[KOVE] Listening on TCP :$port")

            while (engineActive.get() && !server.isClosed) {
                try {
                    val client = server.accept() ?: continue
                    client.tcpNoDelay = true
                    client.keepAlive = true
                    try { network?.bindSocket(client) } catch (_: Exception) {}
                    onClientAccepted(client)
                } catch (_: SocketTimeoutException) {
                } catch (e: Exception) {
                    if (engineActive.get()) {
                        Thread.sleep(1000L)
                    }
                }
            }
        } catch (e: Exception) {
            log("[KOVE] Failed to bind TCP :$port: ${e.message}")
        }
    }

    /**
     * Closing a [ServerSocket] that another thread is blocked in `accept()` on can release the port
     * a little later on Android, so a quick engine restart may hit EADDRINUSE. Retry briefly.
     */
    private fun bindWithRetry(port: Int, bindAddress: Inet4Address?): ServerSocket? {
        var lastError: Exception? = null
        repeat(BIND_ATTEMPTS) { attempt ->
            if (!engineActive.get()) return null
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.soTimeout = ACCEPT_TIMEOUT_MS
                val endpoint = if (bindAddress != null) {
                    InetSocketAddress(bindAddress, port)
                } else {
                    InetSocketAddress(port)
                }
                server.bind(endpoint)
                if (attempt > 0) log("[KOVE] Bound TCP :$port after ${attempt + 1} attempts")
                return server
            } catch (e: Exception) {
                lastError = e
                closeQuietly(server)
                try { Thread.sleep(BIND_RETRY_DELAY_MS) } catch (_: InterruptedException) { return null }
            }
        }
        log("[KOVE] Failed to bind TCP :$port: ${lastError?.message}")
        return null
    }

    // ─── Video Session (:15456) ─────────────────────────────────────

    private fun runVideoSession(socket: Socket) {
        try {
            val out = socket.getOutputStream()
            videoOut = out

            val geometryHeader = KovePacketBuilder.buildVideoSizeHeader(streamWidth, streamHeight)
            synchronized(videoStreamLock) {
                out.write(geometryHeader)
                out.flush()
            }
            videoSessionOpen.set(true)
            log("[KOVE] Sent 69-byte VideoSize preamble (${streamWidth}x${streamHeight})")

            startVideoEofMonitor(socket, socket.getInputStream())
            startVideoKeepAliveWorker(socket, out)

            onDashConnected?.invoke()

            while (engineActive.get() && videoSessionOpen.get() && !socket.isClosed) {
                Thread.sleep(500L)
            }
        } catch (e: Exception) {
            log("[KOVE] Video session error: ${e.message}")
        } finally {
            videoSessionOpen.set(false)
            videoOut = null
            videoKeepAliveWorker?.interrupt()
            videoKeepAliveWorker = null
            videoEofMonitorWorker?.interrupt()
            videoEofMonitorWorker = null
            closeQuietly(socket)
            log("[KOVE] Video session closed")
            markWaiting(LinkKind.VIDEO, PORT_VIDEO)
            onDashDisconnected?.invoke()

            if (engineActive.get()) {
                mainLooper.postDelayed({
                    if (engineActive.get() && !videoSessionOpen.get()) {
                        bleManager?.sendInitPackets()
                    }
                }, BLE_REINIT_DELAY_MS)
            }
        }
    }

    private fun startVideoKeepAliveWorker(socket: Socket, out: OutputStream) {
        videoKeepAliveWorker?.interrupt()
        videoKeepAliveWorker = spawnDaemon("Kove-VideoKeepAlive") {
            val keepAlive = KovePacketBuilder.buildHeartbeatPacket()
            try {
                while (engineActive.get() && videoSessionOpen.get() && !socket.isClosed) {
                    Thread.sleep(VIDEO_HB_INTERVAL_MS)
                    if (!videoSessionOpen.get()) break
                    synchronized(videoStreamLock) {
                        out.write(keepAlive)
                        out.flush()
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
                videoSessionOpen.set(false)
                closeQuietly(socket)
            }
        }
    }

    private fun startVideoEofMonitor(socket: Socket, input: InputStream) {
        videoEofMonitorWorker?.interrupt()
        videoEofMonitorWorker = spawnDaemon("Kove-VideoRxMonitor") {
            val scratch = ByteArray(1024)
            try {
                while (engineActive.get() && videoSessionOpen.get() && !socket.isClosed) {
                    val n = input.read(scratch)
                    if (n == -1) {
                        log("[KOVE] Dash closed video socket (EOF) — ${controlLinkSummary()}")
                        break
                    }
                    if (n > 0) {
                        log("[KOVE-RX] :$PORT_VIDEO ${n}B ${hexPreview(scratch, n)}")
                    }
                }
            } catch (_: Exception) {
            } finally {
                videoSessionOpen.set(false)
                closeQuietly(socket)
            }
        }
    }

    // ─── Control Session (:17818) ───────────────────────────────────

    private fun runControlSession(socket: Socket) {
        try {
            val out = socket.getOutputStream()
            controlOut = out
            controlSessionOpen.set(true)
            lastControlRxAt.set(System.currentTimeMillis())
            controlHeartbeatsRx.set(0)
            controlMessagesRx.set(0)

            out.write(KovePacketBuilder.buildTucQueryPacket())
            out.flush()
            log("[KOVE] Sent TUC GET query on :$PORT_CONTROL")

            val activationSent = AtomicBoolean(false)
            fun ensureActivationSequenceSent() {
                if (activationSent.compareAndSet(false, true)) {
                    try {
                        Thread.sleep(HANDSHAKE_SETTLE_DELAY_MS)
                        synchronized(out) {
                            for (frame in KovePacketBuilder.buildBinaryHandshakePackets()) {
                                out.write(frame)
                            }
                            out.write(KovePacketBuilder.buildInsideNaviQuery(2))
                            out.write(KovePacketBuilder.buildInsideNaviQuery(1))
                            out.flush()
                        }
                        log("[KOVE] Sent binary activation & INSIDENAVI handshake on :$PORT_CONTROL")
                    } catch (e: Exception) {
                        log("[KOVE] Activation sequence failed: ${e.message}")
                    }
                }
            }

            val input = socket.getInputStream()
            val rxChunk = ByteArray(4096)
            val streamAccumulator = ByteArrayOutputStream()

            while (engineActive.get() && !socket.isClosed) {
                val readCount = input.read(rxChunk)
                if (readCount == -1) break
                if (readCount > 0) {
                    streamAccumulator.write(rxChunk, 0, readCount)
                    drainControlAccumulator(streamAccumulator, out, ::ensureActivationSequenceSent)
                }
            }
        } catch (e: Exception) {
            log("[KOVE] Control session error: ${e.message}")
        } finally {
            controlSessionOpen.set(false)
            controlOut = null
            closeQuietly(socket)
            log("[KOVE] Control session closed — ${controlLinkSummary()}")
            markWaiting(LinkKind.CONTROL, PORT_CONTROL)
        }
    }

    internal fun drainControlAccumulator(
        accumulator: ByteArrayOutputStream,
        out: OutputStream,
        onPeerActivity: () -> Unit,
    ) {
        val snapshot = accumulator.toByteArray()
        if (snapshot.isEmpty()) return

        val (events, consumed) = KovePacketBuilder.parseControlStream(snapshot)
        if (consumed > 0) {
            accumulator.reset()
            if (consumed < snapshot.size) {
                accumulator.write(snapshot, consumed, snapshot.size - consumed)
            }
        }

        val heartbeatReply = KovePacketBuilder.buildHeartbeatPacket()
        for (event in events) {
            when (event) {
                is ControlStreamEvent.HeartbeatPing -> {
                    lastControlRxAt.set(System.currentTimeMillis())
                    val count = controlHeartbeatsRx.incrementAndGet()
                    if (count == 1) log("[KOVE-RX] :$PORT_CONTROL first heartbeat from dash — echoing")
                    try {
                        synchronized(out) {
                            out.write(heartbeatReply)
                            out.flush()
                        }
                    } catch (_: Exception) {}
                    onPeerActivity()
                }
                is ControlStreamEvent.ControlMessage -> {
                    lastControlRxAt.set(System.currentTimeMillis())
                    controlMessagesRx.incrementAndGet()
                    log("[KOVE-RX] :$PORT_CONTROL ${event.payload.take(RX_LOG_MAX_CHARS)}")
                    inputDecoder.processRawMessage(event.payload)
                    (KoveTelemetryParser.parse(event.payload) ?: KoveTelemetryParser.parseVersion(event.payload))
                        ?.let(BikeTelemetryBus::update)
                    onPeerActivity()
                }
            }
        }
    }

    // ─── Dedicated Heartbeat Session (:15457) ───────────────────────

    private fun startDedicatedHeartbeatWorker(socket: Socket) {
        dedicatedKeepAliveWorker?.interrupt()
        dedicatedKeepAliveWorker = spawnDaemon("Kove-DedicatedKeepAlive") {
            val keepAlive = KovePacketBuilder.buildHeartbeatPacket()
            try {
                val out = socket.getOutputStream()
                while (engineActive.get() && !socket.isClosed) {
                    out.write(keepAlive)
                    out.flush()
                    Thread.sleep(DEDICATED_HB_INTERVAL_MS)
                }
            } catch (_: Exception) {
            } finally {
                closeQuietly(socket)
                markWaiting(LinkKind.HEARTBEAT, PORT_HEARTBEAT)
            }
        }
    }

    /**
     * Experiment: the TFT may only forward handlebar media keys (`MUSIC/control`) while it believes
     * the phone is playing. Periodically announce a playing state + metadata over BLE and `:17818`.
     */
    private fun startMusicAnnouncer() {
        musicAnnounceWorker?.interrupt()
        musicAnnounceWorker = spawnDaemon("Kove-MusicAnnounce") {
            var sentBle = 0
            var sentTcp = 0
            try {
                while (engineActive.get()) {
                    Thread.sleep(MUSIC_ANNOUNCE_INTERVAL_MS)
                    val status = KovePacketBuilder.buildMusicStatus(playing = true)
                    val info = KovePacketBuilder.buildMusicInfo(MUSIC_TITLE, MUSIC_AUTHOR, MUSIC_ALBUM)
                    val ble = bleManager as? KoveBleManager
                    if (ble?.isSessionReady == true) {
                        ble.enqueueJson(info)
                        ble.enqueueJson(status)
                        if (sentBle++ == 0) log("[KOVE-MUSIC] announcing playing state over BLE: $status $info")
                    }
                    val out = controlOut
                    if (out != null && controlSessionOpen.get()) {
                        try {
                            synchronized(out) {
                                out.write(KovePacketBuilder.buildJsonControlPacket(info.toString()))
                                out.write(KovePacketBuilder.buildJsonControlPacket(status.toString()))
                                out.flush()
                            }
                            if (sentTcp++ == 0) log("[KOVE-MUSIC] announcing playing state on :$PORT_CONTROL")
                        } catch (e: Exception) {
                            log("[KOVE-MUSIC] :$PORT_CONTROL write failed: ${e.message}")
                        }
                    }
                }
            } catch (_: InterruptedException) {
            }
        }
    }

    /** A session socket closed: back to "waiting for the dash" while the engine still listens. */
    private fun markWaiting(kind: LinkKind, port: Int) {
        if (engineActive.get()) LinkStatusBus.update(kind, LinkState.CONNECTING, "listening :$port")
    }

    private fun controlLinkSummary(): String {
        val last = lastControlRxAt.get()
        val ago = if (last == 0L) "never" else "${System.currentTimeMillis() - last}ms ago"
        val ble = (bleManager as? KoveBleManager)?.isSessionReady == true
        return "control open=${controlSessionOpen.get()} lastRx=$ago " +
            "hbRx=${controlHeartbeatsRx.get()} msgRx=${controlMessagesRx.get()} ble=$ble"
    }

    private fun hexPreview(buf: ByteArray, len: Int): String =
        buf.take(minOf(len, 32)).joinToString(" ") { "%02x".format(it) } + if (len > 32) " …" else ""

    private fun spawnDaemon(name: String, block: () -> Unit): Thread =
        Thread(block, name).apply {
            isDaemon = true
            start()
        }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try { closeable?.close() } catch (_: Exception) {}
    }
}
