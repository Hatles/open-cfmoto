// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.kove

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Binary and JSON frame encoder/decoder for Kove / ThinkerRide clusters.
 *
 * Wire formats handled:
 *  - 69-byte stream geometry preamble on TCP `:15456`
 *  - 6-byte `WifiMessageHead` binary frames (`[type: u8, cmd: u8, len: u32 BE, payload...]`)
 *  - Framed JSON control envelopes (`0xEE 0xFD` + `u32 BE length` + `UTF-8 JSON` + `0xFF`) on TCP `:17818`
 *  - Unframed BLE GATT JSON messages on characteristic `0xFFE1`
 */
object KovePacketBuilder {

    const val MAGIC_HEADER_1: Byte = 0xEE.toByte()
    const val MAGIC_HEADER_2: Byte = 0xFD.toByte()
    const val MAGIC_FOOTER: Byte = 0xFF.toByte()

    const val MSG_TYPE_CONTROL: Int = 0x01
    const val MSG_TYPE_HEARTBEAT: Int = 0x02

    private const val VIDEO_PREAMBLE_SIZE = 69
    private const val CLIENT_TAG_BYTES = 65
    private const val CLIENT_TAG = "android"
    private const val DEFAULT_AUTH_IDENTITY = "yahoo@yahoo.com"
    private const val AUTH_IDENTITY_BLOCK_SIZE = 256
    private const val MAX_CONTROL_FRAME_BYTES = 65536

    /**
     * Parsed event emitted by the TCP `:17818` control stream parser.
     */
    sealed interface ControlStreamEvent {
        /** 6-byte binary keep-alive (`02 01 00 00 00 00`) that must be echoed back to the dash. */
        data object HeartbeatPing : ControlStreamEvent

        /** Decoded JSON or ASCII control message ready for [KoveInputDecoder] and handshake progression. */
        data class ControlMessage(val payload: String) : ControlStreamEvent
    }

    /**
     * Encodes the 69-byte video geometry header sent at the start of a `:15456` session:
     *  - `[0..64]`  `"android"` UTF-8 string at offset 0, zero-padded to 65 bytes
     *  - `[65..66]` `uint16` width (Big-Endian)
     *  - `[67..68]` `uint16` height (Big-Endian)
     */
    fun buildVideoSizeHeader(width: Int, height: Int): ByteArray {
        val buffer = ByteBuffer.allocate(VIDEO_PREAMBLE_SIZE).order(ByteOrder.BIG_ENDIAN)
        val tagBytes = CLIENT_TAG.toByteArray(StandardCharsets.UTF_8)
        buffer.put(tagBytes, 0, minOf(tagBytes.size, CLIENT_TAG_BYTES))
        buffer.position(CLIENT_TAG_BYTES)
        buffer.putShort((width and 0xFFFF).toShort())
        buffer.putShort((height and 0xFFFF).toShort())
        return buffer.array()
    }

    /**
     * Encodes a `WifiMessageHead` binary frame: `[type (1B), subType (1B), payloadLen BE (4B), payload]`.
     */
    fun buildWifiMessageHead(
        msgType: Int,
        subType: Int,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val buffer = ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buffer.put((msgType and 0xFF).toByte())
        buffer.put((subType and 0xFF).toByte())
        buffer.putInt(payload.size)
        if (payload.isNotEmpty()) {
            buffer.put(payload)
        }
        return buffer.array()
    }

    /**
     * Builds the 6-byte binary keep-alive frame (`02 01 00 00 00 00`).
     */
    fun buildHeartbeatPacket(): ByteArray =
        buildWifiMessageHead(MSG_TYPE_HEARTBEAT, 0x01)

    /**
     * Wraps a UTF-8 JSON string in the `:17818` framed envelope:
     * `[0xEE, 0xFD] + [u32 BE length] + [UTF-8 payload] + [0xFF]`.
     */
    fun buildJsonControlPacket(jsonStr: String): ByteArray {
        val payload = jsonStr.toByteArray(StandardCharsets.UTF_8)
        val buffer = ByteBuffer.allocate(2 + 4 + payload.size + 1).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC_HEADER_1)
        buffer.put(MAGIC_HEADER_2)
        buffer.putInt(payload.size)
        buffer.put(payload)
        buffer.put(MAGIC_FOOTER)
        return buffer.array()
    }

    /**
     * Builds the initial `TUC` query sent as soon as the dash connects to `:17818`.
     */
    fun buildTucQueryPacket(): ByteArray =
        buildJsonControlPacket("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}")

    /**
     * Builds an `INSIDENAVI` status query packet for `:17818`.
     */
    fun buildInsideNaviQuery(queryId: Int): ByteArray =
        buildJsonControlPacket("{\"msg_id\":27,\"func\":\"INSIDENAVI\",\"query\":$queryId}")

    /**
     * Builds the 5 binary `WifiMessageHead` activation packets required on `:17818` after the
     * first dash response:
     *  1. `01 01` (0B) — session init ping
     *  2. `01 17` (4B BE = 2) — mirror projection enable
     *  3. `01 12` (256B zero-padded identity) — account sync block
     *  4. `01 0E` (0B) — status query 14
     *  5. `01 11` (0B) — status query 17
     */
    fun buildBinaryHandshakePackets(): List<ByteArray> {
        val mirrorModePayload = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2).array()
        val identityPayload = ByteArray(AUTH_IDENTITY_BLOCK_SIZE).also { block ->
            val raw = DEFAULT_AUTH_IDENTITY.toByteArray(StandardCharsets.UTF_8)
            System.arraycopy(raw, 0, block, 0, minOf(raw.size, block.size))
        }
        return listOf(
            buildWifiMessageHead(MSG_TYPE_CONTROL, 0x01),
            buildWifiMessageHead(MSG_TYPE_CONTROL, 0x17, mirrorModePayload),
            buildWifiMessageHead(MSG_TYPE_CONTROL, 0x12, identityPayload),
            buildWifiMessageHead(MSG_TYPE_CONTROL, 0x0E),
            buildWifiMessageHead(MSG_TYPE_CONTROL, 0x11),
        )
    }

    // ─── BLE GATT JSON Builders ─────────────────────────────────────

    fun buildBleInitSequence(now: Date = Date()): List<JSONObject> {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(now)
        return listOf(
            JSONObject().put("msg_id", 27).put("func", "PAIR").put("act", "get_pairinfo"),
            JSONObject().put("msg_id", 13),
            JSONObject().put("msg_id", 25).put("msg_type", 18).put("msg_source", 2).put("language", 2),
            JSONObject().put("msg_id", 11).put("time", timestamp).put("tag", -1),
        )
    }

    fun buildBleStatusMessage(msgType: Int, status: Int = 1): JSONObject =
        JSONObject()
            .put("msg_id", 25)
            .put("msg_type", msgType)
            .put("msg_source", 2)
            .put("status", status)

    /**
     * Telemetry poll as the official app does it (`requestSpeed` / `requestMileage`):
     * `{"msg_id":10,"item":1}` speeds, `item 2` odometer/trip, `item 3` fuel/tyres/range.
     * (`{"msg_id":13}` is the *version* request, not a telemetry one.)
     */
    fun buildTelemetryQuery(item: Int): JSONObject = JSONObject().put("msg_id", 10).put("item", item)

    /** Fuel / tyre / range request (`msg_id 10, item 3` reply), as the official app sends it. */
    fun buildCarInfoQuery(): JSONObject =
        JSONObject().put("msg_id", 27).put("func", "CAR_INFO").put("act", "get_car_info")

    /** Phone → dash playback state (`status` 1 = playing, 0 = paused) for the TFT music widget. */
    fun buildMusicStatus(playing: Boolean): JSONObject =
        JSONObject()
            .put("msg_id", 27)
            .put("func", "MUSIC")
            .put("act", "ret_status")
            .put("status", if (playing) 1 else 0)

    /** Phone → dash now-playing metadata for the TFT music widget. */
    fun buildMusicInfo(title: String, author: String, album: String = ""): JSONObject =
        JSONObject()
            .put("msg_id", 27)
            .put("func", "MUSIC")
            .put("act", "ret_msg")
            .put("title", title)
            .put("author", author)
            .put("album", album)
            .put("lyrics", "")

    // ─── Cursor-Based Stream Parser for TCP Port 17818 ──────────────

    /**
     * Incrementally parses complete [ControlStreamEvent] frames from [data] without copying
     * intermediate sub-arrays on every token.
     *
     * @return Pair of `(decodedEvents, consumedByteCount)`. Remaining bytes (`consumedByteCount..data.size`)
     *         should be retained in the caller's stream accumulator for the next socket read.
     */
    fun parseControlStream(data: ByteArray): Pair<List<ControlStreamEvent>, Int> {
        val events = ArrayList<ControlStreamEvent>()
        var cursor = 0
        val limit = data.size

        while (cursor < limit) {
            val remaining = limit - cursor
            val lead = data[cursor]

            // 1. 6-byte binary heartbeat frame (02 01 00 00 00 00)
            if (lead == MSG_TYPE_HEARTBEAT.toByte()) {
                if (remaining < 6) {
                    // Could still be a partial heartbeat if bytes so far match 02 01 00 ...
                    if (isHeartbeatPrefix(data, cursor, remaining)) break
                } else if (isHeartbeatPrefix(data, cursor, 6)) {
                    events.add(ControlStreamEvent.HeartbeatPing)
                    cursor += 6
                    continue
                }
            }

            // 2. Framed JSON envelope: EE FD [u32 BE len] [UTF-8 JSON] FF
            if (lead == MAGIC_HEADER_1) {
                if (remaining < 2) break
                if (data[cursor + 1] == MAGIC_HEADER_2) {
                    if (remaining < 6) break
                    val payloadLen = readInt32Be(data, cursor + 2)
                    if (payloadLen < 0 || payloadLen > MAX_CONTROL_FRAME_BYTES) {
                        // Corrupted length field: skip the 2 magic bytes to resynchronize
                        cursor += 2
                        continue
                    }
                    val totalFrameSize = 7 + payloadLen
                    if (remaining < totalFrameSize) break

                    val text = String(data, cursor + 6, payloadLen, StandardCharsets.UTF_8)
                    events.add(ControlStreamEvent.ControlMessage(text))
                    cursor += totalFrameSize
                    continue
                }
            }

            // 3. Unframed JSON object starting with '{'
            if (lead == '{'.code.toByte()) {
                val closeIdx = findBalancedCloseBrace(data, cursor, limit)
                if (closeIdx != -1) {
                    val len = closeIdx - cursor + 1
                    val text = String(data, cursor, len, StandardCharsets.UTF_8)
                    events.add(ControlStreamEvent.ControlMessage(text))
                    cursor = closeIdx + 1
                    continue
                } else {
                    if (remaining > MAX_CONTROL_FRAME_BYTES) {
                        cursor = limit
                    }
                    break
                }
            }

            // 4. Unframed ASCII / diagnostic segment (e.g., "UC=...") or noise before next frame marker
            val nextMarker = findNextFrameMarker(data, cursor + 1, limit)
            val spanEnd = if (nextMarker != -1) nextMarker else limit
            val printable = extractPrintableAscii(data, cursor, spanEnd)
            if (printable.isNotBlank()) {
                events.add(ControlStreamEvent.ControlMessage(printable))
            }
            cursor = spanEnd
        }

        return events to cursor
    }

    private fun isHeartbeatPrefix(buf: ByteArray, offset: Int, count: Int): Boolean {
        val expected = byteArrayOf(0x02, 0x01, 0x00, 0x00, 0x00, 0x00)
        for (i in 0 until minOf(count, expected.size)) {
            if (buf[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun readInt32Be(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun findBalancedCloseBrace(buf: ByteArray, start: Int, limit: Int): Int {
        var depth = 0
        for (i in start until limit) {
            when (buf[i]) {
                '{'.code.toByte() -> depth++
                '}'.code.toByte() -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun findNextFrameMarker(buf: ByteArray, start: Int, limit: Int): Int {
        for (i in start until limit) {
            val b = buf[i]
            if (b == MSG_TYPE_HEARTBEAT.toByte() || b == MAGIC_HEADER_1 || b == '{'.code.toByte()) {
                return i
            }
        }
        return -1
    }

    private fun extractPrintableAscii(buf: ByteArray, start: Int, end: Int): String {
        val sb = StringBuilder(end - start)
        for (i in start until end) {
            val code = buf[i].toInt() and 0xFF
            if (code in 32..126) sb.append(code.toChar())
        }
        return sb.toString()
    }
}
