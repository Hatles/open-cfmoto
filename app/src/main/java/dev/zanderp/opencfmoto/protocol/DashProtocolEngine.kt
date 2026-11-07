// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol

import android.content.Context
import android.net.Network
import dev.zanderp.opencfmoto.AaVideoBridge
import dev.zanderp.opencfmoto.BikeProfile
import dev.zanderp.opencfmoto.aa.AaInput
import dev.zanderp.opencfmoto.protocol.kove.KoveProtocolProvider
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Identifies the protocol family used by a motorcycle dashboard.
 * Allows adding new protocol families without adding boolean flags to [BikeProfile] (OCP).
 */
enum class DashProtocolFamily {
    CARBIT,
    YUNMO,
    KOVE,
}

/**
 * Standard handlebar and navigation key actions across motorcycle dashboard protocols.
 */
enum class DashKey {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    ENTER,
    BACK,
    HOME,
    ASSISTANT,
    PREV_TRACK,
    NEXT_TRACK,
    PLAY_PAUSE,
    PLAY,
    PAUSE,
}

/**
 * Callback interface for dashboard input events (handlebar buttons, touch events).
 */
interface DashInputListener {
    fun onHandlebarKey(key: DashKey)
    fun onTouch(action: Int, pointerId: Int, canvasX: Int, canvasY: Int) {}
}

/**
 * Segregated interface (ISP) for components that emit dashboard input events
 * (handlebar controls, rotary knobs, touchscreens, BLE remotes).
 */
interface DashInputSource {
    fun registerInputListener(listener: DashInputListener)
    fun unregisterInputListener(listener: DashInputListener)
}

/**
 * Segregated interface (ISP) for protocol-specific input decoders.
 * Decouples raw transport parsing (TCP / BLE / UART) from action dispatching (SRP).
 */
interface ProtocolInputDecoder : DashInputSource {
    fun processRawMessage(text: String): Boolean
    fun processRawBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Boolean =
        processRawMessage(String(bytes, offset, length, Charsets.UTF_8))
    fun dispatchKey(key: DashKey)
    fun dispatchTouch(action: Int, pointerId: Int, canvasX: Int, canvasY: Int)
}

/**
 * Reusable base implementation of [ProtocolInputDecoder] that handles thread-safe listener
 * registration and event broadcasting. Subclasses only need to implement [processRawMessage]
 * or [processRawBytes] (SRP / OCP).
 */
abstract class BaseInputDecoder(
    protected val log: (String) -> Unit = {},
    autoBridgeToAndroidAuto: Boolean = true,
) : ProtocolInputDecoder {

    private val listeners = CopyOnWriteArraySet<DashInputListener>()

    init {
        if (autoBridgeToAndroidAuto) {
            listeners.add(AaDashInputDispatcher)
        }
    }

    override fun registerInputListener(listener: DashInputListener) {
        listeners.add(listener)
    }

    override fun unregisterInputListener(listener: DashInputListener) {
        listeners.remove(listener)
    }

    override fun dispatchKey(key: DashKey) {
        log("[INPUT] Handlebar action: $key")
        for (listener in listeners) {
            try {
                listener.onHandlebarKey(key)
            } catch (_: Exception) {
            }
        }
    }

    override fun dispatchTouch(action: Int, pointerId: Int, canvasX: Int, canvasY: Int) {
        for (listener in listeners) {
            try {
                listener.onTouch(action, pointerId, canvasX, canvasY)
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Single-responsibility listener (SRP) that bridges normalized [DashKey] and touch events
 * to Android Auto via [AaVideoBridge]. Shared across all protocol decoders.
 */
object AaDashInputDispatcher : DashInputListener {
    override fun onHandlebarKey(key: DashKey) {
        when (key) {
            DashKey.UP -> {
                AaVideoBridge.keySink?.invoke(AaInput.KEY_UP)
                AaVideoBridge.scrollSink?.invoke(-1)
            }
            DashKey.DOWN -> {
                AaVideoBridge.keySink?.invoke(AaInput.KEY_DOWN)
                AaVideoBridge.scrollSink?.invoke(1)
            }
            DashKey.LEFT -> AaVideoBridge.keySink?.invoke(AaInput.KEY_LEFT)
            DashKey.RIGHT -> AaVideoBridge.keySink?.invoke(AaInput.KEY_RIGHT)
            DashKey.ENTER -> AaVideoBridge.keySink?.invoke(AaInput.KEY_ENTER)
            DashKey.BACK -> AaVideoBridge.keySink?.invoke(AaInput.KEY_BACK)
            DashKey.HOME -> AaVideoBridge.keySink?.invoke(AaInput.KEY_HOME)
            DashKey.ASSISTANT -> AaVideoBridge.keySink?.invoke(AaInput.KEY_ASSISTANT)
            // Media keys: real media keycodes so Android Auto drives the playing app
            // (advertised in service discovery when the profile sets advertisesMediaKeys).
            DashKey.PREV_TRACK -> sendMedia(AaInput.KEY_MEDIA_PREVIOUS)
            DashKey.NEXT_TRACK -> sendMedia(AaInput.KEY_MEDIA_NEXT)
            DashKey.PLAY_PAUSE -> sendMedia(AaInput.KEY_MEDIA_PLAY_PAUSE)
            DashKey.PLAY -> sendMedia(AaInput.KEY_MEDIA_PLAY)
            DashKey.PAUSE -> sendMedia(AaInput.KEY_MEDIA_PAUSE)
        }
    }

    override fun onTouch(action: Int, pointerId: Int, canvasX: Int, canvasY: Int) {
        AaVideoBridge.touchSink?.invoke(action, pointerId, canvasX, canvasY)
    }

    private fun sendMedia(keycode: Int) {
        val sink = AaVideoBridge.keySink
        if (sink == null) {
            dev.zanderp.opencfmoto.LogBus.log("[INPUT] media key $keycode dropped — no Android Auto session")
            return
        }
        sink(keycode)
    }
}

/**
 * Segregated interface (ISP) for components that consume encoded H.264 video frames.
 */
interface DashVideoSink {
    val engineName: String
    val isConnected: Boolean
    val framesSent: Int
    val lastFrameAt: Long
    val streamWidth: Int
    val streamHeight: Int

    /**
     * Send an encoded H.264 video frame (NAL units) to the motorcycle dashboard.
     */
    fun sendVideoFrame(nalUnits: ByteArray, timestampUs: Long = 0L, isKeyFrame: Boolean = false): Boolean
}

/**
 * Segregated interface (ISP) for optional Bluetooth Low Energy companion links
 * (e.g., Kove / ThinkerRide BLE pairing & handlebar notifications).
 */
interface DashBleCompanion {
    fun connect(macAddress: String)
    fun connectOrAutoSelect(preferredMac: String? = null, preferredName: String? = null) {}
    fun sendInitPackets() {}
    fun disconnect()
}

/**
 * Unified protocol engine abstraction for motorcycle dashboard projection.
 *
 * Composes [DashVideoSink] and [DashInputSource] with lifecycle management for:
 *  - Carbit / EasyConnect / PXC (CFMoto, Voge, Benelli, Moto Morini, QJ Motor)
 *  - Yunmo Link (Moto Morini X-Cape 1200 / :8200)
 *  - Kove / ThinkerRide (Kove 450 Rally, 800X, etc. / :17818, :15456, :15457)
 */
interface DashProtocolEngine : DashVideoSink, DashInputSource {
    val family: DashProtocolFamily
    val isRunning: Boolean

    /**
     * Whether this engine expects an active push relay ([dev.zanderp.opencfmoto.video.VideoStreamRelay])
     * to poll frames from the video pipeline and push them via [sendVideoFrame].
     */
    val requiresPushVideoRelay: Boolean get() = true

    /** Invoked when the dashboard establishes an active streaming/control connection. */
    var onDashConnected: (() -> Unit)?

    /** Invoked when the dashboard disconnects. */
    var onDashDisconnected: (() -> Unit)?

    /**
     * Start the protocol engine and begin negotiation / serving the dashboard.
     */
    fun start(
        network: Network?,
        bikeIp: Inet4Address?,
        myIp: Inet4Address?,
        width: Int,
        height: Int,
    ): Boolean

    /**
     * Stop and release all network sockets, threads, and resources.
     */
    fun stop()

    /**
     * Proactively send a protocol heartbeat or ping if applicable.
     */
    fun sendHeartbeat()
}

/**
 * Factory / strategy interface (OCP + DIP) for instantiating a [DashProtocolEngine].
 * New protocols can be added by implementing this interface and registering it in [DashProtocolRegistry].
 */
interface DashProtocolProvider {
    val family: DashProtocolFamily

    /** Whether this provider is the primary protocol for the given [profile]. */
    fun matchesProfile(profile: BikeProfile): Boolean = profile.protocolFamily == family

    /** Whether this provider should be tried as a fallback when standard discovery fails. */
    val useAsFallback: Boolean get() = true

    /** Instantiate a fresh [DashProtocolEngine] instance. */
    fun create(context: Context, log: (String) -> Unit): DashProtocolEngine
}

/**
 * Central registry of pluggable [DashProtocolProvider]s (OCP).
 * Allows [dev.zanderp.opencfmoto.EasyConnProber] to resolve and launch protocol engines
 * without hardcoding concrete engine classes.
 */
object DashProtocolRegistry {
    private val providers = CopyOnWriteArraySet<DashProtocolProvider>()

    init {
        register(KoveProtocolProvider)
    }

    fun register(provider: DashProtocolProvider) {
        providers.add(provider)
    }

    fun unregister(provider: DashProtocolProvider) {
        providers.remove(provider)
    }

    fun findProviderFor(profile: BikeProfile): DashProtocolProvider? =
        providers.firstOrNull { it.matchesProfile(profile) }

    fun fallbackProviders(): List<DashProtocolProvider> =
        providers.filter { it.useAsFallback }
}
