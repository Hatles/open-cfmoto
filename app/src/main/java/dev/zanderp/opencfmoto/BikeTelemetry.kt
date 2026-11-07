// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

enum class SignalSide { LEFT, RIGHT, HAZARD, UNKNOWN }

/** Turn-indicator state reported by the dash. [code] keeps the raw protocol value. */
data class TurnSignal(val code: Int, val on: Boolean, val side: SignalSide = SignalSide.UNKNOWN)

/**
 * Protocol-agnostic snapshot of what the dash tells us about the bike (identity, counters, live
 * state). Every field is nullable: a protocol fills only what it knows, the UI shows only what is set.
 *
 * Units are the dash's own (km on the Kove 800X observed so far).
 */
data class BikeTelemetry(
    // Identity / firmware (F8)
    val model: String? = null,
    val firmware: String? = null,
    val firmwareDate: String? = null,
    val serial: String? = null,
    // Counters (F2)
    val odometerKm: Int? = null,
    val tripKm: Int? = null,
    val rangeKm: Int? = null,
    val fuelLevel: Int? = null,
    val tirePressure: Int? = null,
    val speedKmh: Int? = null,
    val maxSpeedKmh: Int? = null,
    val avgSpeedKmh: Int? = null,
    // Live state
    val turnSignal: TurnSignal? = null,
    val updatedAt: Long = 0L,
) {
    val isEmpty: Boolean
        get() = model == null && firmware == null && odometerKm == null && tripKm == null &&
            rangeKm == null && fuelLevel == null && tirePressure == null && speedKmh == null &&
            turnSignal == null
}

/**
 * Process-global telemetry store, like [LinkStatusBus]: protocol engines merge what they decode,
 * the main screen renders [current]. Adding a protocol needs no UI change (OCP).
 */
object BikeTelemetryBus {
    @Volatile
    var current: BikeTelemetry = BikeTelemetry()
        private set

    /** Observer (MainActivity) — receives every update, on any thread. */
    @Volatile
    var listener: ((BikeTelemetry) -> Unit)? = null

    /** Merge a partial update: [change] receives the current snapshot and returns the new one. */
    @Synchronized
    fun update(change: (BikeTelemetry) -> BikeTelemetry) {
        val next = change(current).copy(updatedAt = System.currentTimeMillis())
        if (next.copy(updatedAt = 0L) == current.copy(updatedAt = 0L)) return
        current = next
        try {
            listener?.invoke(next)
        } catch (_: Exception) {
        }
    }

    /** New session / different bike: forget everything. */
    @Synchronized
    fun clear() {
        current = BikeTelemetry()
        try {
            listener?.invoke(current)
        } catch (_: Exception) {
        }
    }
}
