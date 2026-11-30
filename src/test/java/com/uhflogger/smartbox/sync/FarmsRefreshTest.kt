package com.uhflogger.smartbox.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FarmsRefreshTest {
    private val now = 10_000_000_000L

    @Test
    fun `renova a lista de fazendas no maximo uma vez por hora`() {
        assertTrue(SmartboxUploadWorker.isFarmsRefreshDue(0, now))
        assertFalse(SmartboxUploadWorker.isFarmsRefreshDue(now - SmartboxUploadWorker.FARMS_REFRESH_MS + 1, now))
        assertTrue(SmartboxUploadWorker.isFarmsRefreshDue(now - SmartboxUploadWorker.FARMS_REFRESH_MS, now))
    }
}
