// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import dev.zanderp.opencfmoto.protocol.BaseInputDecoder
import dev.zanderp.opencfmoto.protocol.DashInputListener
import dev.zanderp.opencfmoto.protocol.DashKey
import dev.zanderp.opencfmoto.protocol.DashProtocolFamily
import dev.zanderp.opencfmoto.protocol.DashProtocolRegistry
import dev.zanderp.opencfmoto.protocol.kove.KoveInputDecoder
import dev.zanderp.opencfmoto.protocol.kove.KovePacketBuilder
import dev.zanderp.opencfmoto.protocol.kove.KoveProtocolProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class KoveProtocolTest {

    @Test
    fun koveVideoSizeHeaderFormat() {
        val header = KovePacketBuilder.buildVideoSizeHeader(600, 1024)
        assertEquals(69, header.size)
        // "android" starts at offset 0 (null-padded up to index 64)
        val name = String(header, 0, 7, StandardCharsets.UTF_8)
        assertEquals("android", name)
        assertEquals(0x00.toByte(), header[7])
        assertEquals(0x00.toByte(), header[64])
        // 600 = 0x0258
        assertEquals(0x02.toByte(), header[65])
        assertEquals(0x58.toByte(), header[66])
        // 1024 = 0x0400
        assertEquals(0x04.toByte(), header[67])
        assertEquals(0x00.toByte(), header[68])
    }

    @Test
    fun koveBinaryHandshakePackets() {
        val packets = KovePacketBuilder.buildBinaryHandshakePackets()
        assertEquals(5, packets.size)
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00, 0x00), packets[0])
        assertArrayEquals(byteArrayOf(0x01, 0x17, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x02), packets[1])
        assertEquals(262, packets[2].size)
        assertEquals("yahoo@yahoo.com", String(packets[2], 6, 15, StandardCharsets.UTF_8))
        assertArrayEquals(byteArrayOf(0x01, 0x0E, 0x00, 0x00, 0x00, 0x00), packets[3])
        assertArrayEquals(byteArrayOf(0x01, 0x11, 0x00, 0x00, 0x00, 0x00), packets[4])
    }

    @Test
    fun koveHeartbeatPacket() {
        val hb = KovePacketBuilder.buildHeartbeatPacket()
        assertEquals(6, hb.size)
        assertEquals(0x02.toByte(), hb[0])
        assertEquals(0x01.toByte(), hb[1])
        assertEquals(0x00.toByte(), hb[2])
    }

    @Test
    fun koveJsonFraming() {
        val framed = KovePacketBuilder.buildJsonControlPacket("{\"test\":1}")
        assertEquals(0xEE.toByte(), framed[0])
        assertEquals(0xFD.toByte(), framed[1])
        // Length 10 bytes: 0, 0, 0, 10
        assertEquals(0.toByte(), framed[2])
        assertEquals(0.toByte(), framed[3])
        assertEquals(0.toByte(), framed[4])
        assertEquals(10.toByte(), framed[5])
        assertEquals(0xFF.toByte(), framed.last())
    }

    @Test
    fun koveControlStreamParserHandlesHeartbeatAndCoalescedFrames() {
        val hb = KovePacketBuilder.buildHeartbeatPacket()
        val framedJson = KovePacketBuilder.buildJsonControlPacket("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":1}")
        val rawJson = "{\"msg_id\":27,\"func\":\"AUDIO\",\"act\":\"WAKE\"}".toByteArray(StandardCharsets.UTF_8)
        val partialHeader = byteArrayOf(0xEE.toByte(), 0xFD.toByte(), 0x00)

        val combined = ByteArray(hb.size + framedJson.size + rawJson.size + partialHeader.size)
        var offset = 0
        System.arraycopy(hb, 0, combined, offset, hb.size); offset += hb.size
        System.arraycopy(framedJson, 0, combined, offset, framedJson.size); offset += framedJson.size
        System.arraycopy(rawJson, 0, combined, offset, rawJson.size); offset += rawJson.size
        System.arraycopy(partialHeader, 0, combined, offset, partialHeader.size)

        val (events, consumed) = KovePacketBuilder.parseControlStream(combined)
        assertEquals(3, events.size)
        assertEquals(KovePacketBuilder.ControlStreamEvent.HeartbeatPing, events[0])
        assertEquals(
            KovePacketBuilder.ControlStreamEvent.ControlMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":1}"),
            events[1],
        )
        assertEquals(
            KovePacketBuilder.ControlStreamEvent.ControlMessage("{\"msg_id\":27,\"func\":\"AUDIO\",\"act\":\"WAKE\"}"),
            events[2],
        )
        // Partial trailing frame (3 bytes) must remain unconsumed for next read
        assertEquals(combined.size - partialHeader.size, consumed)
    }

    @Test
    fun koveInputDecoderDispatchesHandlebarKeys() {
        val decoder = KoveInputDecoder(autoBridgeToAndroidAuto = false)
        var lastKey: DashKey? = null
        decoder.registerInputListener(object : DashInputListener {
            override fun onHandlebarKey(key: DashKey) {
                lastKey = key
            }
        })

        // MUSIC/control (verified on a Kove 800X): 0 pause, 1 play, 2 previous, 3 next
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":0}"))
        assertEquals(DashKey.PAUSE, lastKey)
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":1}"))
        assertEquals(DashKey.PLAY, lastKey)
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":2}"))
        assertEquals(DashKey.PREV_TRACK, lastKey)
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"control\",\"status\":3}"))
        assertEquals(DashKey.NEXT_TRACK, lastKey)

        // MUSIC/get_status is a request, not a key
        lastKey = null
        assertFalse(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MUSIC\",\"act\":\"get_status\"}"))
        assertEquals(null, lastKey)

        // Legacy unverified KEY/MEDIA shapes keep the D-pad mapping
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"KEY\",\"act\":\"key\",\"status\":1}"))
        assertEquals(DashKey.ENTER, lastKey)
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"MEDIA\",\"status\":2}"))
        assertEquals(DashKey.UP, lastKey)

        // LEFT / RIGHT: status 4 / 5
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"KEY\",\"status\":4}"))
        assertEquals(DashKey.LEFT, lastKey)
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"KEY\",\"status\":5}"))
        assertEquals(DashKey.RIGHT, lastKey)

        // Voice wake
        assertTrue(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"AUDIO\",\"act\":\"WAKE\"}"))
        assertEquals(DashKey.ASSISTANT, lastKey)

        // Irrelevant message
        assertFalse(decoder.processRawMessage("{\"msg_id\":27,\"func\":\"OTHER\",\"act\":\"noop\"}"))
    }

    @Test
    fun customInputDecoderExtensibility() {
        val customDecoder = object : BaseInputDecoder(autoBridgeToAndroidAuto = false) {
            override fun processRawMessage(text: String): Boolean {
                if (text == "BTN_HOME") {
                    dispatchKey(DashKey.HOME)
                    return true
                }
                return false
            }
        }
        var received: DashKey? = null
        customDecoder.registerInputListener(object : DashInputListener {
            override fun onHandlebarKey(key: DashKey) {
                received = key
            }
        })
        assertTrue(customDecoder.processRawMessage("BTN_HOME"))
        assertEquals(DashKey.HOME, received)
    }

    @Test
    fun koveProfileSelectionAndRegistryResolution() {
        val qr800 = QrData.parse("http://g.thinkerride.com?CQKY_800X_test&pass123&ap=1")
        assertNotNull(qr800)
        assertEquals(Kove800XProfile, BikeProfiles.selectByQr(qr800!!))
        assertEquals(DashProtocolFamily.KOVE, Kove800XProfile.protocolFamily)
        assertTrue(Kove800XProfile.isKove)
        assertFalse(Kove800XProfile.supportsScreenTouch)
        assertEquals(600 to 1024, Kove800XProfile.panelSize)
        assertSame(KoveProtocolProvider, DashProtocolRegistry.findProviderFor(Kove800XProfile))

        val qr450 = QrData.parse("http://g.thinkerride.com?CQKY_450_Rally&pass123&ap=1")
        assertNotNull(qr450)
        assertEquals(Kove450RallyProfile, BikeProfiles.selectByQr(qr450!!))
        assertEquals(DashProtocolFamily.KOVE, Kove450RallyProfile.protocolFamily)
        assertTrue(Kove450RallyProfile.isKove)
        assertFalse(Kove450RallyProfile.supportsScreenTouch)
        assertEquals(1024 to 600, Kove450RallyProfile.panelSize)
        assertSame(KoveProtocolProvider, DashProtocolRegistry.findProviderFor(Kove450RallyProfile))

        val qrAuto = QrData.parse("http://g.thinkerride.com?CQKY_unknown&pass123&ap=1")
        assertNotNull(qrAuto)
        assertEquals(KoveGeneralProfile, BikeProfiles.selectByQr(qrAuto!!))
        assertEquals(DashProtocolFamily.KOVE, KoveGeneralProfile.protocolFamily)
        assertTrue(KoveGeneralProfile.isKove)
        assertFalse(KoveGeneralProfile.supportsScreenTouch)
        assertSame(KoveProtocolProvider, DashProtocolRegistry.findProviderFor(KoveGeneralProfile))

        // Standard Carbit profiles do not match Kove provider
        assertEquals(DashProtocolFamily.CARBIT, Nk800Profile.protocolFamily)
        assertFalse(Nk800Profile.isKove)
        assertNull(DashProtocolRegistry.findProviderFor(Nk800Profile))
    }

    @Test
    fun koveProfileOverrides() {
        assertEquals(Kove800XProfile, ProfileOverride.KOVE_800X.resolve())
        assertEquals(Kove450RallyProfile, ProfileOverride.KOVE_450_RALLY.resolve())
        assertEquals(KoveGeneralProfile, ProfileOverride.KOVE_AUTO.resolve())
    }
}
