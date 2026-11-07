// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.kove

import dev.zanderp.opencfmoto.protocol.BaseInputDecoder
import dev.zanderp.opencfmoto.protocol.DashInputListener
import dev.zanderp.opencfmoto.protocol.DashKey
import org.json.JSONObject

/**
 * Translates Kove / ThinkerRide handlebar and voice-trigger JSON payloads (arriving from either
 * TCP `:17818` or BLE `0xFFE2`) into normalized [DashKey] events for OpenCfMoto and Android Auto.
 */
class KoveInputDecoder(
    log: (String) -> Unit = {},
    autoBridgeToAndroidAuto: Boolean = true,
) : BaseInputDecoder(log, autoBridgeToAndroidAuto) {

    fun registerListener(listener: DashInputListener) = registerInputListener(listener)

    fun unregisterListener(listener: DashInputListener) = unregisterInputListener(listener)

    override fun processRawMessage(text: String): Boolean {
        if (text.isBlank()) return false
        var dispatched = false

        for (jsonBlock in tokenizeJsonObjects(text)) {
            try {
                val obj = JSONObject(jsonBlock)
                val decodedKey = decodeKeyFromJson(obj)
                if (decodedKey != null) {
                    dispatchKey(decodedKey)
                    dispatched = true
                }
            } catch (e: Exception) {
                log("[KOVE-INPUT] Malformed JSON block ignored: ${e.message}")
            }
        }
        return dispatched
    }

    private fun decodeKeyFromJson(obj: JSONObject): DashKey? {
        val func = obj.optString("func").uppercase()
        val act = obj.optString("act").uppercase()

        if ((func == "AUDIO" && act == "WAKE") || (func == "LED" && act == "START_VOICE")) {
            return DashKey.ASSISTANT
        }

        // Verified on a Kove 800X (2026-11-07): the TFT only sends these from its own MUSIC screen
        // (never during projection). Up = previous track, Down = next, ENT toggles play (1) / pause (0).
        if (func == "MUSIC" && act == "CONTROL") {
            return mapMusicControl(obj.optInt("status", -1))
        }

        val isKeyCategory = func in KEY_FUNCTIONS
        val isKeyAction = act.isEmpty() || act in KEY_ACTIONS
        if (!isKeyCategory || !isKeyAction) return null

        val code = when {
            obj.has("status") -> obj.optInt("status", -1)
            obj.has("key") -> obj.optInt("key", -1)
            obj.has("button") -> obj.optInt("button", -1)
            else -> -1
        }
        return mapStatusToKey(code)
    }

    /**
     * Scans [source] for balanced `{ ... }` substrings so concatenated JSON packets are split cleanly.
     */
    private fun tokenizeJsonObjects(source: String): List<String> {
        val results = ArrayList<String>()
        var depth = 0
        var blockStart = -1
        var inQuotes = false
        var escaped = false

        for (i in source.indices) {
            val ch = source[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inQuotes) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inQuotes = !inQuotes
                continue
            }
            if (inQuotes) continue

            if (ch == '{') {
                if (depth == 0) blockStart = i
                depth++
            } else if (ch == '}' && depth > 0) {
                depth--
                if (depth == 0 && blockStart >= 0) {
                    results.add(source.substring(blockStart, i + 1))
                    blockStart = -1
                }
            }
        }
        return results
    }

    companion object {
        /** Unverified legacy shapes kept for other firmwares; MUSIC/control is handled above. */
        private val KEY_FUNCTIONS = setOf("KEY", "MEDIA")

        fun mapMusicControl(status: Int): DashKey? = when (status) {
            0 -> DashKey.PAUSE
            1 -> DashKey.PLAY
            2 -> DashKey.PREV_TRACK
            3 -> DashKey.NEXT_TRACK
            else -> null
        }
        private val KEY_ACTIONS = setOf("CONTROL", "KEY")

        fun mapStatusToKey(status: Int): DashKey? = when (status) {
            0 -> DashKey.BACK
            1 -> DashKey.ENTER
            2 -> DashKey.UP
            3 -> DashKey.DOWN
            4 -> DashKey.LEFT
            5 -> DashKey.RIGHT
            else -> null
        }
    }
}
