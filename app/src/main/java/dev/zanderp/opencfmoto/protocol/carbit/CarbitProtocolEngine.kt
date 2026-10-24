// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.carbit

import android.content.Context
import android.net.Network
import dev.zanderp.opencfmoto.EasyConnProber
import dev.zanderp.opencfmoto.protocol.DashInputListener
import dev.zanderp.opencfmoto.protocol.DashProtocolEngine
import dev.zanderp.opencfmoto.protocol.DashProtocolFamily
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Protocol engine implementing Carbit / EasyConnect (PXC) and Yunmo Link protocols.
 */
class CarbitProtocolEngine(
    private val context: Context,
    private val prober: EasyConnProber,
    private val log: (String) -> Unit,
) : DashProtocolEngine {

    override val engineName: String = "Carbit / EasyConnect"
    override val family: DashProtocolFamily = DashProtocolFamily.CARBIT
    override val requiresPushVideoRelay: Boolean = false

    private val running = AtomicBoolean(false)
    private val listeners = CopyOnWriteArraySet<DashInputListener>()

    override var onDashConnected: (() -> Unit)? = null
    override var onDashDisconnected: (() -> Unit)? = null

    override val isRunning: Boolean
        get() = running.get() && prober.isRunning

    override val isConnected: Boolean
        get() = prober.isStreaming

    override val framesSent: Int
        get() = prober.totalFramesSent

    override val lastFrameAt: Long
        get() = prober.lastFrameTimestamp

    override val streamWidth: Int
        get() = prober.streamWidth

    override val streamHeight: Int
        get() = prober.streamHeight

    override fun start(
        network: Network?,
        bikeIp: Inet4Address?,
        myIp: Inet4Address?,
        width: Int,
        height: Int,
    ): Boolean {
        running.set(true)
        prober.start(network, bikeIp, myIp)
        return true
    }

    override fun stop() {
        running.set(false)
        prober.stop()
    }

    override fun sendVideoFrame(nalUnits: ByteArray, timestampUs: Long, isKeyFrame: Boolean): Boolean {
        // In Carbit/PXC, the dashboard pulls frames via REQ_RV_DATA_NEXT (114) from the VideoPipeline queue.
        return true
    }

    override fun sendHeartbeat() {
        // Carbit proactively sends 0x70000000 on CAR_CTRL & CAR_DATA sockets
    }

    override fun registerInputListener(listener: DashInputListener) {
        listeners.add(listener)
    }

    override fun unregisterInputListener(listener: DashInputListener) {
        listeners.remove(listener)
    }
}
