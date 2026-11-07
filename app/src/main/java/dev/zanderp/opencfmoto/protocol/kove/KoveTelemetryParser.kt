// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.kove

import dev.zanderp.opencfmoto.BikeTelemetry
import dev.zanderp.opencfmoto.SignalSide
import dev.zanderp.opencfmoto.TurnSignal
import org.json.JSONObject

/**
 * Pure decoding of Kove / ThinkerRide dash → phone telemetry into [BikeTelemetry] updates.
 * Field meanings cross-checked against the official app's own storage names (totalMileage,
 * subtotalMileage, endurance, remainingOil, tirePressure, current/max/averageSpeed).
 */
object KoveTelemetryParser {

    /**
     * Returns a merge function for a JSON message from the dash, or null when the message carries
     * no telemetry. Observed on a Kove 800X:
     *  - `{"msg_id":10,"item":1,"current":0,"max":0,"average":0}` — speeds
     *  - `{"msg_id":10,"item":2,"total":190,"subtotal":198}` — odometer / trip
     *  - `{"msg_id":10,"item":3,"tire_pressure":0,"remaining_oil":0,"endurance":63}`
     *  - `{"msg_id":10,"item":6,"version":"UC=…_SV=…"}` — firmware
     *  - `{"msg_id":27,"func":"MOTOR_SIGNAL","act":"send_signal","value":3,"status":1}`
     */
    fun parse(message: String): ((BikeTelemetry) -> BikeTelemetry)? {
        val json = try { JSONObject(message.trim()) } catch (_: Exception) { return null }
        val msgId = json.optInt("msg_id", -1)
        if (msgId == 10) {
            return when (json.optInt("item", -1)) {
                1 -> { t -> t.copy(
                    speedKmh = json.intOrNull("current") ?: t.speedKmh,
                    maxSpeedKmh = json.intOrNull("max") ?: t.maxSpeedKmh,
                    avgSpeedKmh = json.intOrNull("average") ?: t.avgSpeedKmh,
                ) }
                2 -> { t -> t.copy(
                    odometerKm = json.intOrNull("total") ?: t.odometerKm,
                    tripKm = json.intOrNull("subtotal") ?: t.tripKm,
                ) }
                3 -> { t -> t.copy(
                    tirePressure = json.intOrNull("tire_pressure") ?: t.tirePressure,
                    fuelLevel = json.intOrNull("remaining_oil") ?: t.fuelLevel,
                    rangeKm = json.intOrNull("endurance") ?: t.rangeKm,
                ) }
                6 -> {
                    val version = json.optString("version")
                    if (version.isBlank()) null else parseVersion(version)
                }
                else -> null
            }
        }
        if (msgId == 27 && json.optString("func").equals("MOTOR_SIGNAL", ignoreCase = true)) {
            val value = json.intOrNull("value") ?: return null
            val on = json.optInt("status", 0) == 1
            return { t -> t.copy(turnSignal = TurnSignal(value, on, signalSide(value))) }
        }
        return null
    }

    /**
     * Firmware descriptor sent by the dash (BLE item 6 or raw on `:17818`), e.g.
     * `UC=2025…_PL=…_DA=260429_FL=01_SV=10.0.1_TUC=F_CV=1VE=CQKY_MO=800CGD_…`.
     */
    fun parseVersion(raw: String): ((BikeTelemetry) -> BikeTelemetry)? {
        if (!raw.contains("SV=")) return null
        val fields = HashMap<String, String>()
        for (part in raw.trim().split('_')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq)
            // First occurrence wins (the string repeats sub-blocks such as PL=).
            fields.putIfAbsent(key, part.substring(eq + 1))
        }
        val sv = fields["SV"]?.takeIf { it.isNotBlank() }
        val model = fields["MO"]?.takeIf { it.isNotBlank() }
        val date = fields["DA"]?.takeIf { it.length == 6 }?.let { "20${it.substring(0, 2)}-${it.substring(2, 4)}-${it.substring(4, 6)}" }
        val serial = fields["TUC"]?.takeIf { it.length >= 8 }
        if (sv == null && model == null) return null
        return { t -> t.copy(
            firmware = sv ?: t.firmware,
            model = model ?: t.model,
            firmwareDate = date ?: t.firmwareDate,
            serial = serial ?: t.serial,
        ) }
    }

    /** Verified on a Kove 800X: 2 = left, 3 = right; 4 seen alone (hazard, assumed). */
    fun signalSide(code: Int): SignalSide = when (code) {
        2 -> SignalSide.LEFT
        3 -> SignalSide.RIGHT
        4 -> SignalSide.HAZARD
        else -> SignalSide.UNKNOWN
    }

    private fun JSONObject.intOrNull(key: String): Int? =
        if (has(key)) optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
}
