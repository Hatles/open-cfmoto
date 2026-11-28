// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import dev.zanderp.opencfmoto.protocol.kove.KoveTelemetryParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Payloads captured from a Kove 800X TFT (2026-11-07). */
class KoveTelemetryParserTest {

    private fun apply(vararg messages: String): BikeTelemetry =
        messages.fold(BikeTelemetry()) { t, m -> KoveTelemetryParser.parse(m)?.invoke(t) ?: t }

    @Test
    fun speedsOdometerAndCarInfo() {
        val t = apply(
            """{"msg_id":10,"item":1,"current":42,"max":120,"average":55}""",
            """{"msg_id":10,"item":2,"total":190,"subtotal":198}""",
            "{\n\t\"msg_id\":\t10,\n\t\"item\":\t3,\n\t\"tire_pressure\":\t0,\n\t\"remaining_oil\":\t0,\n\t\"endurance\":\t63\n}",
        )
        assertEquals(42, t.speedKmh)
        assertEquals(120, t.maxSpeedKmh)
        assertEquals(55, t.avgSpeedKmh)
        assertEquals(190, t.odometerKm)
        assertEquals(198, t.tripKm)
        assertEquals(63, t.rangeKm)
        assertEquals(0, t.fuelLevel)
        assertEquals(0, t.tirePressure)
    }

    @Test
    fun partialUpdateKeepsOtherFields() {
        val t = apply(
            """{"msg_id":10,"item":2,"total":190,"subtotal":198}""",
            """{"msg_id":10,"item":3,"endurance":50}""",
        )
        assertEquals(190, t.odometerKm)
        assertEquals(50, t.rangeKm)
        assertNull(t.fuelLevel)
    }

    @Test
    fun turnSignal() {
        val on = apply("""{"msg_id":27,"func":"MOTOR_SIGNAL","act":"send_signal","value":3,"status":1}""")
        assertEquals(TurnSignal(3, true, SignalSide.RIGHT), on.turnSignal)
        assertEquals(SignalSide.LEFT, KoveTelemetryParser.signalSide(2))
        assertEquals(SignalSide.HAZARD, KoveTelemetryParser.signalSide(4))
        val off = KoveTelemetryParser.parse(
            """{"msg_id":27,"func":"MOTOR_SIGNAL","act":"send_signal","value":3,"status":0}""",
        )!!(on)
        assertEquals(TurnSignal(3, false, SignalSide.RIGHT), off.turnSignal)
    }

    @Test
    fun firmwareStringFromControlPort() {
        val raw = "UC=202502171551189951_PL=202001001_DA=260429_FL=01_SV=10.0.1_TUC=F_CV=1VE=CQKY_" +
            "MO=800CGD_PL=202001001_OV=2.0.18762C92160002_240926_2.1.1"
        val t = KoveTelemetryParser.parseVersion(raw)!!(BikeTelemetry())
        assertEquals("10.0.1", t.firmware)
        assertEquals("800CGD", t.model)
        assertEquals("2026-04-29", t.firmwareDate)
        assertNull(t.serial) // "F" is a placeholder, not a serial
    }

    @Test
    fun firmwareFromBleItem6WithSerial() {
        val t = apply(
            """{"msg_id":10,"item":6,"version":"UC=1_DA=260228_FL=01_SV=2.0.4_TUC=0123456789abcdef_CV=x"}""",
        )
        assertEquals("2.0.4", t.firmware)
        assertEquals("0123456789abcdef", t.serial)
    }

    @Test
    fun ignoresUnrelatedMessages() {
        assertNull(KoveTelemetryParser.parse("""{"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}"""))
        assertNull(KoveTelemetryParser.parse("""{"msg_id":27,"func":"MUSIC","act":"get_status"}"""))
        assertNull(KoveTelemetryParser.parse("not json"))
        assertNull(KoveTelemetryParser.parseVersion(" F0:01:27:59:00:17"))
        assertTrue(BikeTelemetry().isEmpty)
    }
}
