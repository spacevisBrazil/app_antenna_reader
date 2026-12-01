package com.uhflogger.smartbox.passes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Envio da fila: cada lote pela fazenda gravada na passagem; nada se perde em falha. */
class PassUploaderTest {
    private val now = 1_764_600_000_000L

    private class FakeStore(passes: List<Pass>) : PassStore {
        val rows = passes.associateBy { it.clientId }.toMutableMap()
        val state = rows.keys.associateWith { PassState.PENDING }.toMutableMap()
        var cleanups = 0

        override fun insert(pass: Pass) { rows[pass.clientId] = pass; state[pass.clientId] = PassState.PENDING }
        override fun farmsWithPending() = rows.values.filter { state[it.clientId] == PassState.PENDING }.map { it.farmId }.distinct().sorted()
        override fun nextPending(farmId: Long, limit: Int) =
            rows.values.filter { state[it.clientId] == PassState.PENDING && it.farmId == farmId }.sortedBy { it.occurredAt }.take(limit)
        override fun markSent(clientIds: List<String>, now: Long) = clientIds.forEach { state[it] = PassState.SENT }
        override fun markRejected(clientIds: List<String>, error: String) = clientIds.forEach { state[it] = PassState.REJECTED }
        override fun cleanup(now: Long) { cleanups += 1 }
        fun pending() = state.count { it.value == PassState.PENDING }
    }

    private fun pass(id: Int, farm: Long) = Pass(
        clientId = "00000000-0000-4000-8000-%012d".format(id), moduleId = "80F3DAAD4C14",
        outcome = PassRules.Outcome.SEEN, occurredAt = now + id, farmId = farm, boxFarmId = farm,
    )

    @Test
    fun `cada lote vai pela fazenda da passagem`() {
        val store = FakeStore(listOf(pass(1, 119), pass(2, 122), pass(3, 119)))
        val calls = mutableListOf<Pair<Long, Int>>()
        val s = PassUploader.upload(store, { farm, batch -> calls += farm to batch.size; 201 }, { now })

        assertEquals(listOf(119L to 2, 122L to 1), calls)
        assertEquals(3, s.sent)
        assertEquals(0, store.pending())
        assertEquals(1, store.cleanups)
    }

    @Test
    fun `sem rede para tudo e deixa pendente`() {
        val store = FakeStore(listOf(pass(1, 119), pass(2, 122)))
        var calls = 0
        val s = PassUploader.upload(store, { _, _ -> calls += 1; 0 }, { now })

        assertEquals(1, calls)
        assertTrue(s.stopped)
        assertEquals(2, store.pending())
    }

    @Test
    fun `403 pula so aquela fazenda`() {
        val store = FakeStore(listOf(pass(1, 119), pass(2, 122)))
        val s = PassUploader.upload(store, { farm, _ -> if (farm == 119L) 403 else 201 }, { now })

        assertEquals(1, s.sent)
        assertEquals(1, store.pending())
    }

    @Test
    fun `400 marca recusada para nao travar a fila`() {
        val store = FakeStore(listOf(pass(1, 119)))
        val s = PassUploader.upload(store, { _, _ -> 400 }, { now })

        assertEquals(1, s.rejected)
        assertEquals(0, store.pending())
    }

    @Test
    fun `respeita o limite de lotes por envio`() {
        val store = FakeStore((1..(PassRules.BATCH_SIZE * 3)).map { pass(it, 119) })
        val s = PassUploader.upload(store, { _, _ -> 201 }, { now }, maxBatches = 2)

        assertEquals(PassRules.BATCH_SIZE * 2, s.sent)
        assertEquals(PassRules.BATCH_SIZE, store.pending())
    }
}
