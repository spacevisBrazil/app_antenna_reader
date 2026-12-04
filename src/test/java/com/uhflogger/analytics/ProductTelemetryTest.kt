package com.uhflogger.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductTelemetryTest {

    @Test
    fun `nome da tela vem da classe em kebab-case`() {
        assertEquals("main", ProductTelemetry.screenName("MainActivity"))
        assertEquals("settings", ProductTelemetry.screenName("SettingsActivity"))
        assertEquals("backend-settings", ProductTelemetry.screenName("BackendSettingsActivity"))
        assertEquals("smartbox-search", ProductTelemetry.screenName("SmartboxSearchActivity"))
        assertEquals("google-sign-in", ProductTelemetry.screenName("GoogleSignInActivity"))
    }

    @Test
    fun `motivo do login_failed segue o hand held`() {
        assertEquals("network", ProductTelemetry.loginFailureReason(0))
        assertEquals("network", ProductTelemetry.loginFailureReason(null))
        assertEquals("invalid_credentials", ProductTelemetry.loginFailureReason(400))
        assertEquals("invalid_credentials", ProductTelemetry.loginFailureReason(404))
        assertEquals("rate_limited", ProductTelemetry.loginFailureReason(429))
        assertEquals("server_error", ProductTelemetry.loginFailureReason(502))
        assertEquals("device_key", ProductTelemetry.loginFailed("network")["method"])
    }

    @Test
    fun `primeira fazenda nao e troca, so de uma para outra`() {
        assertFalse(ProductTelemetry.isFarmSwitch(0, 85))
        assertFalse(ProductTelemetry.isFarmSwitch(85, 85))
        assertFalse(ProductTelemetry.isFarmSwitch(85, 0))
        assertTrue(ProductTelemetry.isFarmSwitch(85, 110))
    }

    @Test
    fun `ids de fazenda vao como texto, igual hand held e web`() {
        val ctx = ProductTelemetry.contextProperties(85, "Santa Martha", "Costa 01", "dev@x", true)
        assertEquals("85", ctx["current_farm_id"])
        assertEquals("Santa Martha", ctx["current_farm_name"])
        val sw = ProductTelemetry.farmSwitched(85, 110, "Costa", "selector")
        assertEquals("85", sw["from_farm_id"])
        assertEquals("110", sw["to_farm_id"])
    }

    @Test
    fun `sem fazenda o contexto fica vazio, nao com nome velho`() {
        val ctx = ProductTelemetry.contextProperties(0, "Antiga", "Costa 01", "", false)
        assertEquals("", ctx["current_farm_id"])
        assertEquals("", ctx["current_farm_name"])
        assertEquals(false, ctx["activated"])
    }

    @Test
    fun `so ajustes de escolha viram Setting Changed`() {
        assertTrue(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("uhf_logger_prefs", "winnix_power_dbm")))
        assertTrue(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("backend_prefs", "enabled")))
        assertTrue(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("smartbox", "auto_collect_enabled")))
        // Estado interno e segredos nunca.
        assertFalse(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("uhf_logger_prefs", "was_capturing")))
        assertFalse(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("backend_prefs", "access_token")))
        assertFalse(ProductTelemetry.isTrackedSetting(ProductTelemetry.settingName("backend_prefs", "device_secret")))
    }

    @Test
    fun `valor de ajuste textual longo e cortado`() {
        val p = ProductTelemetry.settingChanged("filter_l1_patterns", "X".repeat(500))
        assertEquals(160, (p["value"] as String).length)
        assertEquals(30, ProductTelemetry.settingChanged("winnix_power_dbm", 30)["value"])
    }

    @Test
    fun `captura que nunca abriu nao tem duracao`() {
        val p = ProductTelemetry.captureFinished("user", 0, null, null, "winnix", false)
        assertNull(p["duration_ms"])
        assertNull(p["duration_min"])
        assertEquals(false, p["file_saved"])
    }

    @Test
    fun `captura finalizada com duracao em minutos`() {
        val p = ProductTelemetry.captureFinished("user", 1234, 3_900_000, "bluetooth", "winnix", true)
        assertEquals(1234, p["tag_count"])
        assertEquals(65L, p["duration_min"])
    }

    @Test
    fun `crash sem mensagem nao fica vazio`() {
        val p = ProductTelemetry.appError("IllegalStateException", null, true, "main")
        assertEquals("unknown", p["message"])
        assertEquals("global", p["source"])
    }
}
