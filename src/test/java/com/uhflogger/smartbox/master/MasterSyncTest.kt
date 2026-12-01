package com.uhflogger.smartbox.master

import com.uhflogger.smartbox.ble.Bytes
import com.uhflogger.smartbox.ble.DownloadSession
import com.uhflogger.smartbox.ble.LinkBrokenException
import com.uhflogger.smartbox.ble.Op
import com.uhflogger.smartbox.ble.Response
import com.uhflogger.smartbox.ble.Status
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Fluxo dentro da sessão (pedido §5.3), com uma smartbox de mentira. */
class MasterSyncTest {
    private val now = 1_800_000_000_000L
    private val farm = 85L
    private val id = "80F3DA62E368"

    private val masterForm = MasterRules.factoryMaster().withNum("power", "25")
    private val master = MasterConfig(farm, masterForm, MasterRules.signature(masterForm), auto = true, updatedAt = now)
    private val snapshot = MasterSnapshot(mapOf(farm to master), emptyMap())
    private val sameText = MasterRules.signature(masterForm) + "&farm_id=85&novo=1"
    private val diffText = sameText.replace("power=25", "power=30")

    /** Responde em ordem; `null` = a conexão cai nesta pergunta. */
    private class FakeBox(vararg replies: Response?) : DownloadSession {
        val queue = ArrayDeque(replies.toList())
        val calls = mutableListOf<Pair<Int, String>>()
        override suspend fun call(op: Int, data: ByteArray, timeoutMs: Long): Response {
            calls += op to Bytes.toAscii(data)
            val r = queue.removeFirst() ?: throw LinkBrokenException("A conexão com a smartbox caiu")
            return r
        }
    }

    private fun get(text: String, status: Int = Status.OK) = Response(Op.GET_CONFIG, status, Bytes.ascii(text))
    private fun set(status: Int = Status.OK, text: String = "") = Response(Op.SET_CONFIG, status, Bytes.ascii(text))

    private class Saved {
        val list = mutableListOf<MasterBoxRecord>()
        val last get() = list.last()
    }

    private suspend fun run(
        box: FakeBox,
        saved: Saved,
        snap: MasterSnapshot = snapshot,
        stopAt: Int = Int.MAX_VALUE,
        advCfg: Int = 7,
    ): MasterSync.Result {
        var checks = 0
        return MasterSync.run(
            session = box, moduleId = id, farmId = farm, advCfg = advCfg, snapshot = snap,
            now = { now }, shouldStop = { ++checks >= stopAt }, onStep = {},
            save = { saved.list += it },
        )
    }

    @Test
    fun `igual - le uma vez e nao escreve`() = runTest {
        val box = FakeBox(get(sameText))
        val saved = Saved()
        assertEquals(MasterSync.Outcome.EQUAL, run(box, saved).outcome)
        assertEquals(listOf(Op.GET_CONFIG), box.calls.map { it.first })
        assertEquals(MasterState.IGUAL, saved.last.state)
        assertEquals(7, saved.last.cfgChecked)
    }

    @Test
    fun `diferente - grava aplicando ANTES do SET_CONFIG, sem farm_id`() = runTest {
        val saved = Saved()
        val box = object : DownloadSession {
            val calls = mutableListOf<Int>()
            override suspend fun call(op: Int, data: ByteArray, timeoutMs: Long): Response {
                calls += op
                if (op == Op.SET_CONFIG) {
                    assertEquals(MasterState.APLICANDO, saved.last.state)
                    assertFalse(Bytes.toAscii(data).contains("farm_id"))
                    assertTrue(Bytes.toAscii(data).endsWith("&novo=1"))
                    return set()
                }
                return get(diffText)
            }
        }
        val r = MasterSync.run(box, id, farm, 7, snapshot, { now }, { false }, {}, { saved.list += it })
        assertEquals(MasterSync.Outcome.APPLIED, r.outcome)
        assertEquals(listOf("Potência"), r.fields)
        assertEquals(MasterState.APLICADA, saved.last.state)
        assertEquals(listOf(now), saved.last.applications)
        assertEquals(listOf(Op.GET_CONFIG, Op.SET_CONFIG), box.calls)
    }

    @Test
    fun `nao precisa conferir - nenhuma pergunta`() = runTest {
        val box = FakeBox()
        val saved = Saved()
        val igual = MasterRules.equal(null, farm, id, master, 7, now)
        val snap = snapshot.copy(boxes = mapOf((farm to id) to igual))
        assertEquals(MasterSync.Outcome.NOT_NEEDED, run(box, saved, snap).outcome)
        assertTrue(box.calls.isEmpty())
        // Fazenda da smartbox sem master neste aparelho: nada é enviado.
        assertEquals(MasterSync.Outcome.NOT_NEEDED, run(box, saved, MasterSnapshot.EMPTY).outcome)
    }

    @Test
    fun `parar antes do GET_CONFIG - desconecta sem GET_CONFIG`() = runTest {
        val box = FakeBox(get(diffText))
        assertEquals(MasterSync.Outcome.STOPPED, run(box, Saved(), stopAt = 1).outcome)
        assertTrue(box.calls.isEmpty())
    }

    @Test
    fun `parar antes do SET_CONFIG - desconecta sem SET_CONFIG e sem gastar envio`() = runTest {
        val box = FakeBox(get(diffText), set())
        val saved = Saved()
        assertEquals(MasterSync.Outcome.STOPPED, run(box, saved, stopAt = 2).outcome)
        assertEquals(listOf(Op.GET_CONFIG), box.calls.map { it.first })
        assertTrue(saved.list.isEmpty())
    }

    @Test
    fun `2 envios em 24 h - nao_ficou sem SET_CONFIG`() = runTest {
        val two = MasterRules.applying(MasterRules.applying(null, farm, id, master, 7, now - 2_000), farm, id, master, 7, now - 1_000)
            .copy(state = MasterState.APLICADA)
        val box = FakeBox(get(diffText))
        val saved = Saved()
        val r = run(box, saved, snapshot.copy(boxes = mapOf((farm to id) to two)))
        assertEquals(MasterSync.Outcome.NOT_STUCK, r.outcome)
        assertEquals(MasterState.NAO_FICOU, saved.last.state)
        assertEquals(1, box.calls.size)
    }

    @Test
    fun `SET_CONFIG status 1 - recusada com o texto do firmware`() = runTest {
        val saved = Saved()
        val r = run(FakeBox(get(diffText), set(Status.ERROR_TEXT, "Potencia fora")), saved)
        assertEquals(MasterSync.Outcome.REFUSED, r.outcome)
        assertEquals(MasterState.RECUSADA, saved.last.state)
        assertEquals("Potencia fora", saved.last.text)
    }

    @Test
    fun `status 2 no GET - firmware`() = runTest {
        val saved = Saved()
        assertEquals(MasterSync.Outcome.FIRMWARE, run(FakeBox(get("", Status.UNKNOWN_COMMAND)), saved).outcome)
        assertEquals(MasterState.FIRMWARE, saved.last.state)
    }

    @Test
    fun `GET status 1 vazio - erro com espera, sessao segue`() = runTest {
        val saved = Saved()
        val r = run(FakeBox(get("", Status.ERROR_TEXT)), saved)
        assertEquals(MasterSync.Outcome.CHECK_ERROR, r.outcome)
        assertEquals(MasterState.ERRO, saved.last.state)
        assertEquals(now + 10 * 60_000L, saved.last.next)
    }

    @Test
    fun `caiu no GET - erro gravado e queda para a coleta`() = runTest {
        val saved = Saved()
        try {
            run(FakeBox(null), saved)
            fail("devia cair")
        } catch (e: MasterSync.SessionDropped) {
            assertEquals(MasterSync.Outcome.CHECK_DROPPED, e.result.outcome)
        }
        assertEquals(MasterState.ERRO, saved.last.state)
        assertEquals(1, saved.last.errors)
    }

    @Test
    fun `caiu no SET sem resposta - continua aplicando e conta no limite`() = runTest {
        val saved = Saved()
        try {
            run(FakeBox(get(diffText), null), saved)
            fail("devia cair")
        } catch (e: MasterSync.SessionDropped) {
            assertEquals(MasterSync.Outcome.SEND_DROPPED, e.result.outcome)
        }
        assertEquals(MasterState.APLICANDO, saved.last.state)
        assertEquals(listOf(now), saved.last.applications)
        // Na próxima passada, aplicando → confere de novo.
        assertTrue(MasterRules.needsCheck(master, saved.last, 7, now))
    }

    @Test
    fun `depois de aplicar - igual na conferencia vira igual`() = runTest {
        val applied = MasterRules.withState(MasterRules.applying(null, farm, id, master, 7, now - 1_000), farm, id, master, MasterState.APLICADA, null, now)
        val saved = Saved()
        val r = run(FakeBox(get(sameText)), saved, snapshot.copy(boxes = mapOf((farm to id) to applied)), advCfg = 8)
        assertEquals(MasterSync.Outcome.EQUAL, r.outcome)
        assertEquals(8, saved.last.cfgChecked)
        assertNull(saved.last.text)
    }

    @Test
    fun `textos dos eventos`() {
        assertEquals("SPV-62E368: configuração igual à master", MasterSync.eventText("SPV-62E368", MasterSync.Result(MasterSync.Outcome.EQUAL)))
        assertEquals(
            "SPV-62E368: master enviada (2 campos: Potência, Intervalo entre varreduras), reiniciando",
            MasterSync.eventText("SPV-62E368", MasterSync.Result(MasterSync.Outcome.APPLIED, listOf("Potência", "Intervalo entre varreduras"))),
        )
    }
}
