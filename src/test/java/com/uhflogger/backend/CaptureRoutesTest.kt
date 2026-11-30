package com.uhflogger.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRoutesTest {
    private val base = "https://api.example"

    @Test
    fun `captura e do aparelho, sem fazenda na url`() {
        assertEquals("https://api.example/api/antenna/v1/device/captures", CaptureRoutes.open(base))
        assertEquals("https://api.example/api/antenna/v1/device/captures/18342/readings/batch", CaptureRoutes.batch(base, "18342"))
        assertEquals("https://api.example/api/antenna/v1/device/captures/18342/close", CaptureRoutes.close(base, "18342"))
    }

    @Test
    fun `so repete com farm_ids quando o servidor pede`() {
        assertTrue(CaptureRoutes.needsFarmIds(400, "antennaFarmIdsRequired"))
        assertFalse(CaptureRoutes.needsFarmIds(400, "antennaStartedAtRequired"))
        assertFalse(CaptureRoutes.needsFarmIds(403, "antennaFarmIdsRequired"))
        assertFalse(CaptureRoutes.needsFarmIds(400, null))
    }
}
