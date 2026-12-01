package com.uhflogger.smartbox.passes

import com.uhflogger.smartbox.ble.Advertisement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O caso que motivou: Locks (25/11 a 01/12/2026). Vagão e Hand Held vinculados
 * a 119/120/122; bebedouros da Faz. São Paulo (119). Passagem de bebedouro de
 * uma fazenda do aparelho sobe pela fazenda DELE — dado nunca vai para a outra.
 */
class PassRulesTest {
    private val saoPaulo = 119L
    private val galleto = 122L
    private val locks = setOf(119L, 120L, 122L)
    private val now = 1_764_600_000_000L

    private fun adv(farmId: Long = saoPaulo, proto: Int = 2, state: Int = 0x02, pending: Int = 423) =
        Advertisement(proto, "80F3DAAD4C14", state, 0, pending, farmId, 0)

    @Test
    fun `bebedouro de fazenda do aparelho e seen mesmo com outra selecionada`() {
        assertEquals(PassRules.Outcome.SEEN, PassRules.observationOutcome(adv(), -70, locks))
    }

    @Test
    fun `bebedouro de fazenda fora do aparelho e blocked_other_farm`() {
        assertEquals(PassRules.Outcome.BLOCKED_OTHER_FARM, PassRules.observationOutcome(adv(), -70, setOf(galleto)))
        assertEquals(PassRules.Outcome.BLOCKED_OTHER_FARM, PassRules.observationOutcome(adv(farmId = 0), -70, locks))
    }

    @Test
    fun `protocolo vem antes de tudo, depois modo configuracao, depois sinal fraco`() {
        assertEquals(PassRules.Outcome.BLOCKED_PROTOCOL, PassRules.observationOutcome(adv(proto = 1), -70, setOf(galleto)))
        assertEquals(PassRules.Outcome.BLOCKED_CONFIG_MODE, PassRules.observationOutcome(adv(state = 0x01), -95, locks))
        assertEquals(PassRules.Outcome.BLOCKED_WEAK_SIGNAL, PassRules.observationOutcome(adv(), -95, locks))
    }

    @Test
    fun `uma observacao por caixa na janela, salvo quando fica mais informativa`() {
        val seen = PassRules.LastObservation(PassRules.Outcome.SEEN, now)
        assertTrue(PassRules.shouldRecordObservation(null, PassRules.Outcome.SEEN, now))
        assertFalse(PassRules.shouldRecordObservation(seen, PassRules.Outcome.SEEN, now + 60_000))
        assertTrue(PassRules.shouldRecordObservation(seen, PassRules.Outcome.SEEN, now + PassRules.OBSERVATION_WINDOW_MS))
        assertTrue(PassRules.shouldRecordObservation(seen, PassRules.Outcome.BLOCKED_OTHER_FARM, now + 1))
        assertFalse(PassRules.shouldRecordObservation(seen, PassRules.Outcome.BLOCKED_WEAK_SIGNAL, now + 1))
    }

    @Test
    fun `passagem sobe pela fazenda da caixa quando e do aparelho`() {
        assertEquals(saoPaulo, PassRules.passFarmFor(saoPaulo, locks, galleto))
    }

    @Test
    fun `caixa alheia ou sem fazenda sobe pela selecionada, senao a primeira vinculada`() {
        assertEquals(galleto, PassRules.passFarmFor(7, locks, galleto))
        assertEquals(galleto, PassRules.passFarmFor(null, locks, galleto))
        assertEquals(119L, PassRules.passFarmFor(7, locks, null))
        // Selecionada fora dos vínculos não serve (o backend recusaria).
        assertEquals(saoPaulo, PassRules.passFarmFor(null, setOf(saoPaulo), galleto))
        assertNull(PassRules.passFarmFor(7, emptySet(), null))
    }

    @Test
    fun `classifica a resposta`() {
        assertEquals(PassRules.Verdict.SENT, PassRules.classify(201))
        assertEquals(PassRules.Verdict.REJECTED, PassRules.classify(400))
        assertEquals(PassRules.Verdict.REJECTED, PassRules.classify(422))
        assertEquals(PassRules.Verdict.STOP, PassRules.classify(404))
        assertEquals(PassRules.Verdict.STOP, PassRules.classify(401))
        assertEquals(PassRules.Verdict.STOP, PassRules.classify(503))
        assertEquals(PassRules.Verdict.STOP, PassRules.classify(0))
        assertEquals(PassRules.Verdict.STOP, PassRules.classify(null))
        assertEquals(PassRules.Verdict.SKIP_FARM, PassRules.classify(403))
    }

    @Test
    fun `payload no formato do backend`() {
        val json = PassRules.toJson(
            Pass(
                clientId = "6f1c2b8e-9a4d-4c3e-8f7a-1b2c3d4e5f60", moduleId = "80F3DAAD4C14",
                outcome = PassRules.Outcome.FAILED, occurredAt = 1_764_600_000_000L, farmId = saoPaulo,
                boxFarmId = saoPaulo, pendingBefore = 510, rssi = -86, durationMs = 120,
                errorCode = "LinkBrokenException", errorMessage = "Parte fora de ordem (1)", appVersion = "1.5.0-b17",
            ),
        )
        assertEquals("failed", json.getString("outcome"))
        assertEquals("2025-12-01T14:40:00Z", json.getString("occurredAt"))
        assertEquals(119, json.getInt("boxFarmId"))
        assertEquals(510, json.getInt("pendingBefore"))
        assertEquals(-86, json.getInt("rssiDbm"))
        assertEquals("uhf-logger", json.getString("appName"))
        assertTrue(json.isNull("pendingAfter"))
        assertTrue(json.isNull("readingsDownloaded"))
    }
}
