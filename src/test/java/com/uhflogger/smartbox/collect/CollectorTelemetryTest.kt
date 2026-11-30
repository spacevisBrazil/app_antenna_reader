package com.uhflogger.smartbox.collect

import com.uhflogger.smartbox.ble.Advertisement
import com.uhflogger.smartbox.ble.NearbySmartbox
import com.uhflogger.smartbox.collect.CollectorTelemetry.SeenReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectorTelemetryTest {
    private val now = 10_000_000L

    private fun box(farmId: Long = 119, pending: Int = 42, rssi: Int = -70, state: Int = 0, seenAt: Long = now - 300) =
        NearbySmartbox(Advertisement(2, "80F3DA62E368", state, 0, pending, farmId, 1), "00:11:22:33:44:55", rssi, seenAt)

    @Test
    fun `veredito e o bloqueio em minusculas ou candidata`() {
        assertEquals("candidate", CollectorTelemetry.verdict(null))
        assertEquals("other_farm", CollectorTelemetry.verdict(AutoCollectRules.Block.OTHER_FARM))
        assertEquals("no_readings", CollectorTelemetry.verdict(AutoCollectRules.Block.NO_READINGS))
        assertEquals("weak_signal", CollectorTelemetry.verdict(AutoCollectRules.Block.WEAK_SIGNAL))
    }

    @Test
    fun `seen reporta na primeira vez, quando o veredito muda e a cada 30 min`() {
        assertTrue(CollectorTelemetry.shouldReportSeen(null, "candidate", now))
        val last = SeenReport("no_readings", now)
        assertFalse(CollectorTelemetry.shouldReportSeen(last, "no_readings", now + 60_000))
        assertFalse(CollectorTelemetry.shouldReportSeen(last, "no_readings", now + CollectorTelemetry.SEEN_REPEAT_MS - 1))
        assertTrue(CollectorTelemetry.shouldReportSeen(last, "no_readings", now + CollectorTelemetry.SEEN_REPEAT_MS))
        assertTrue(CollectorTelemetry.shouldReportSeen(last, "candidate", now + 1))
    }

    @Test
    fun `heartbeat a cada 15 min`() {
        assertFalse(CollectorTelemetry.shouldHeartbeat(now, now + CollectorTelemetry.HEARTBEAT_INTERVAL_MS - 1))
        assertTrue(CollectorTelemetry.shouldHeartbeat(now, now + CollectorTelemetry.HEARTBEAT_INTERVAL_MS))
    }

    @Test
    fun `seen leva fazenda da caixa e do aparelho, pendentes, sinal e estado do leitor`() {
        val p = CollectorTelemetry.seen(box(farmId = 65, state = 1), setOf(122L, 119L, 120L), "other_farm", "bt_capturing", "background", now)
        assertEquals("80F3DA62E368", p["module_id"])
        assertEquals("other_farm", p["verdict"])
        assertEquals(65L, p["box_farm_id"])
        assertEquals("119,120,122", p["my_farm_ids"])
        assertEquals(42, p["pending"])
        assertEquals(-70, p["rssi_dbm"])
        assertEquals(300L, p["adv_age_ms"])
        assertEquals(2, p["proto"])
        assertEquals(true, p["config_mode"])
        assertEquals("bt_capturing", p["reader_state"])
        assertEquals("background", p["collect_mode"])
    }

    @Test
    fun `heartbeat normaliza nomes e nao manda contagem negativa`() {
        val p = CollectorTelemetry.heartbeat("SEARCHING", "BLOCKED_BY_READER", "bt_reconnecting", 2, 1, -5, 3, 1_000)
        assertEquals("searching", p["phase"])
        assertEquals("blocked_by_reader", p["scanner_status"])
        assertEquals(0L, p["adv_received"])
        assertEquals(3L, p["scan_starts"])
        assertEquals(1, p["own_farm_nearby"])
    }

    @Test
    fun `servico recusado leva passo e erro`() {
        val p = CollectorTelemetry.serviceRefused(CollectorTelemetry.RefusedStep.START_FOREGROUND, SecurityException("sem\npermissão"))
        assertEquals("start_foreground", p["step"])
        assertEquals("SecurityException", p["error_name"])
        assertEquals("sem permissão", p["error_message"])
    }
}
