package com.uhflogger.smartbox.master

import com.uhflogger.smartbox.domain.ConfigForms
import com.uhflogger.smartbox.domain.Envio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Testes de aceite da §7 do pedido "Configuração master" (regras puras). */
class MasterRulesTest {
    private val now = 1_800_000_000_000L
    private val farm = 85L
    private val id = "80F3DA62E368"
    private val hour = 60 * 60_000L

    private val masterForm = MasterRules.factoryMaster().withNum("power", "25")
    private val master = MasterConfig(farm, masterForm, MasterRules.signature(masterForm), auto = true, updatedAt = now)

    private fun rec(
        state: MasterState? = MasterState.IGUAL,
        signature: String? = master.signature,
        cfg: Int? = 7,
        apps: List<Long> = emptyList(),
        next: Long? = null,
        exception: Boolean = false,
    ) = MasterBoxRecord(farm, id, signature, state, cfg, null, apps, 0, next, null, exception, now)

    /** GET_CONFIG igual à master (Bluetooth), com fazenda e extras. */
    private val sameText = MasterRules.signature(masterForm) + "&farm_id=85&farm_src=0&novo_campo=3"

    // ── precisaConferir ─────────────────────────────────────────────────────

    @Test
    fun `precisaConferir - sem registro sim, igual com mesmo cfg nao, outro cfg sim`() {
        assertTrue(MasterRules.needsCheck(master, null, 7, now))
        assertFalse(MasterRules.needsCheck(master, rec(), 7, now))
        assertTrue(MasterRules.needsCheck(master, rec(), 8, now))
    }

    @Test
    fun `precisaConferir - cfg da volta 65535 para 0 e so igualdade`() {
        assertTrue(MasterRules.needsCheck(master, rec(cfg = 65535), 0, now))
    }

    @Test
    fun `precisaConferir - assinatura nova confere de novo, mesmo recusada ou nao_ficou`() {
        assertTrue(MasterRules.needsCheck(master, rec(state = MasterState.RECUSADA, signature = "antiga"), 7, now))
        assertTrue(MasterRules.needsCheck(master, rec(state = MasterState.NAO_FICOU, signature = "antiga"), 7, now))
        assertFalse(MasterRules.needsCheck(master, rec(state = MasterState.RECUSADA), 8, now))
        assertFalse(MasterRules.needsCheck(master, rec(state = MasterState.NAO_FICOU), 8, now))
        assertFalse(MasterRules.needsCheck(master, rec(state = MasterState.FIRMWARE), 8, now))
    }

    @Test
    fun `precisaConferir - excecao, envio desligado e sem master nao`() {
        assertFalse(MasterRules.needsCheck(master, rec(exception = true, state = null, signature = null), 8, now))
        assertFalse(MasterRules.needsCheck(master.copy(auto = false), null, 7, now))
        assertFalse(MasterRules.needsCheck(null, null, 7, now))
    }

    @Test
    fun `precisaConferir - aplicada com 2 envios em 24 h le (nao envia)`() {
        val r = rec(state = MasterState.APLICADA, apps = listOf(now - hour, now - 2 * hour))
        assertTrue(MasterRules.needsCheck(master, r, 7, now))
        assertTrue(MasterRules.needsCheck(master, r.copy(state = MasterState.APLICANDO), 7, now))
    }

    @Test
    fun `precisaConferir - erro antes de proxima nao, depois sim`() {
        val r = rec(state = MasterState.ERRO, next = now + 1)
        assertFalse(MasterRules.needsCheck(master, r, 7, now))
        assertTrue(MasterRules.needsCheck(master, r, 7, now + 1))
    }

    @Test
    fun `precisaConferir - limpo pelo salvar manual confere de novo`() {
        val cleared = MasterRules.clearCheck(rec(apps = listOf(now - hour), exception = false))
        assertTrue(MasterRules.needsCheck(master, cleared, 7, now))
        assertEquals(listOf(now - hour), cleared.applications)
        val clearedExc = MasterRules.clearCheck(rec(exception = true))
        assertTrue(clearedExc.exception)
    }

    // ── Limite D5 ──────────────────────────────────────────────────────────

    @Test
    fun `limite - diferente com 2 envios em 24 h vira nao_ficou sem SET_CONFIG`() {
        val diff = ConfigForms.parseGetConfig(sameText.replace("power=25", "power=30"))
        val d = MasterRules.decide(masterForm, diff, rec(apps = listOf(now - hour, now - 2 * hour)), now)
        assertTrue(d is MasterRules.Decision.LimitReached)
        assertEquals(listOf("Potência"), (d as MasterRules.Decision.LimitReached).fields)
    }

    @Test
    fun `limite - envio de 25 h atras nao conta`() {
        val diff = ConfigForms.parseGetConfig(sameText.replace("power=25", "power=30"))
        val d = MasterRules.decide(masterForm, diff, rec(apps = listOf(now - hour, now - 25 * hour)), now)
        assertTrue(d is MasterRules.Decision.Send)
        val applied = MasterRules.applying(rec(apps = listOf(now - hour, now - 25 * hour)), farm, id, master, 7, now)
        assertEquals(listOf(now - hour, now), applied.applications)
        assertEquals(MasterState.APLICANDO, applied.state)
        assertEquals(7, applied.cfgBefore)
    }

    // ── Comparar ───────────────────────────────────────────────────────────

    @Test
    fun `comparar - power 030 e 30 sao iguais`() {
        val f = MasterRules.factoryMaster()
        val box = ConfigForms.parseGetConfig(MasterRules.signature(f).replace("power=30", "power=030"))
        assertTrue(MasterRules.compare(f, box).lines.isEmpty())
    }

    @Test
    fun `comparar - checkbox ausente vs marcado e diferente`() {
        val box = ConfigForms.parseGetConfig(sameText.replace("adaptive=1&", ""))
        assertEquals(listOf("Modo adaptativo"), MasterRules.compare(masterForm, box).fields)
    }

    @Test
    fun `comparar - extras e fazenda nao entram`() {
        val box = ConfigForms.parseGetConfig(sameText.replace("novo_campo=3", "novo_campo=9&outro=1").replace("farm_id=85", "farm_id=99"))
        assertTrue(MasterRules.compare(masterForm, box).lines.isEmpty())
        assertTrue(MasterRules.decide(masterForm, box, null, now) is MasterRules.Decision.Equal)
    }

    @Test
    fun `comparar - smartbox em Wi-Fi e diferente (envio)`() {
        val box = ConfigForms.parseGetConfig(sameText.replace("envio=1", "envio=0&ssid=Rede"))
        assertEquals(listOf("Envio"), MasterRules.compare(masterForm, box).fields)
    }

    @Test
    fun `comparar - horario da W1 por valor`() {
        val box = ConfigForms.parseGetConfig(sameText.replace("w1_sh=8", "w1_sh=08"))
        assertTrue(MasterRules.compare(masterForm, box).lines.isEmpty())
    }

    // ── Formulário de envio ────────────────────────────────────────────────

    @Test
    fun `envio - sem rede, senha, chave e farm_id, com os extras da smartbox, envio=1, ate 1023 B`() {
        val box = ConfigForms.parseGetConfig("envio=0&ssid=Rede&power=30&farm_id=85&farm_src=1&novo_campo=3&flag")
        val d = MasterRules.decide(masterForm, box, null, now) as MasterRules.Decision.Send
        val keys = d.payload.split('&').map { it.substringBefore('=') }
        assertEquals("envio=1", d.payload.split('&').first())
        listOf("ssid", "password", "act_code", "farm_id", "farm_src", "open_network").forEach { assertFalse(it, it in keys) }
        assertTrue(d.payload.contains("&novo_campo=3&flag"))
        assertTrue(d.payload.length <= 1023)
        assertTrue("power=25" in d.payload.split('&'))
    }

    @Test
    fun `envio - grande demais vira recusada`() {
        val huge = "x=" + "a".repeat(1100)
        val box = ConfigForms.parseGetConfig("envio=1&power=30&$huge")
        val d = MasterRules.decide(masterForm, box, null, now)
        assertEquals(MasterRules.Decision.Invalid(MasterRules.TOO_BIG), d)
    }

    // ── Master e editor ────────────────────────────────────────────────────

    @Test
    fun `master e sempre Bluetooth, sem rede`() {
        val wifi = ConfigForms.factoryForm().copy(envio = Envio.WIFI, ssid = "Rede", password = "12345678", actCode = "ABCD")
        val m = MasterRules.normalize(wifi)
        assertEquals(Envio.BLUETOOTH, m.envio)
        assertEquals("", m.ssid)
        assertEquals("", m.password)
        assertEquals("", m.actCode)
        assertFalse(MasterRules.signature(wifi).contains("ssid"))
        assertTrue(MasterRules.signature(wifi).startsWith("envio=1&"))
    }

    @Test
    fun `modelo Wi-Fi no editor usa so leitor e Window`() {
        val tpl = ConfigForms.templateFromForm(ConfigForms.factoryForm().copy(envio = Envio.WIFI, ssid = "Rede").withNum("power", "20"))
        val m = MasterRules.fromTemplate(tpl)
        assertEquals(Envio.BLUETOOTH, m.envio)
        assertEquals("20", m.num("power"))
        assertEquals("", m.ssid)
    }

    @Test
    fun `validacao usa os textos do 12_5 sem as regras de Wi-Fi`() {
        assertNull(MasterRules.validate(masterForm))
        assertEquals("Potencia fora do intervalo permitido (5 a 33 dBm).", MasterRules.validate(masterForm.withNum("power", "40")))
        assertEquals("Selecione pelo menos uma antena.", MasterRules.validate(masterForm.withCheck("ant1", false)))
    }

    @Test
    fun `json da master ida e volta`() {
        val back = MasterRules.fromJson(MasterRules.toJson(masterForm))
        assertEquals(MasterRules.signature(masterForm), MasterRules.signature(back))
    }

    @Test
    fun `assinatura muda quando a master muda`() {
        assertFalse(MasterRules.signature(masterForm) == MasterRules.signature(masterForm.withNum("sweep_sec", "600")))
    }

    // ── Erro, textos ───────────────────────────────────────────────────────

    @Test
    fun `erro - espera 10 min x 2^(erros-1) ate 2 h`() {
        assertEquals(now + 10 * 60_000L, MasterRules.errorNext(1, now))
        assertEquals(now + 20 * 60_000L, MasterRules.errorNext(2, now))
        assertEquals(now + 80 * 60_000L, MasterRules.errorNext(4, now))
        assertEquals(now + 2 * hour, MasterRules.errorNext(5, now))
        assertEquals(now + 2 * hour, MasterRules.errorNext(40, now))
        val e1 = MasterRules.error(null, farm, id, master, "caiu", now)
        val e2 = MasterRules.error(e1, farm, id, master, "caiu", now)
        assertEquals(2, e2.errors)
        assertEquals(now + 20 * 60_000L, e2.next)
        assertEquals(0, MasterRules.equal(e2, farm, id, master, 9, now).errors)
    }

    @Test
    fun `tentar de novo zera tentativas e falhas`() {
        val r = MasterRules.retry(rec(state = MasterState.NAO_FICOU, apps = listOf(now, now - 1)).copy(errors = 3))
        assertTrue(r.applications.isEmpty())
        assertEquals(0, r.errors)
        assertTrue(MasterRules.needsCheck(master, r, 7, now))
    }

    @Test
    fun `textos da situacao por smartbox`() {
        assertEquals("Ainda não conferida", MasterRules.statusText(null, master, now))
        assertEquals("Igual à master", MasterRules.statusText(rec(), master, now))
        assertEquals("Ainda não conferida", MasterRules.statusText(rec(signature = "antiga"), master, now))
        assertEquals("Exceção: não recebe a master", MasterRules.statusText(rec(exception = true), master, now))
        assertEquals("Enviando a master…", MasterRules.statusText(rec(state = MasterState.APLICANDO), master, now, sendingNow = true))
        assertEquals("Pode ter recebido: confere na próxima passada", MasterRules.statusText(rec(state = MasterState.APLICANDO), master, now))
        assertEquals(
            "Não deu para conferir: caiu. Tenta de novo em 10 min.",
            MasterRules.statusText(MasterRules.error(null, farm, id, master, "caiu", now), master, now),
        )
    }

    @Test
    fun `cabecalho da tela Configurar`() {
        val same = ConfigForms.parseGetConfig(sameText)
        val diff = ConfigForms.parseGetConfig(sameText.replace("power=25", "power=30").replace("adaptive=1&", ""))
        assertNull(MasterRules.headerLine(null, null, same))
        assertEquals("Master: igual", MasterRules.headerLine(master, null, same))
        assertEquals("Master: diferente (2 campos)", MasterRules.headerLine(master, null, diff))
        assertEquals("Master: exceção", MasterRules.headerLine(master, rec(exception = true), diff))
    }

    @Test
    fun `registro no banco - aplicacoes ida e volta`() {
        val r = rec(apps = listOf(now, now - hour), state = MasterState.APLICANDO)
        assertEquals(r, MasterRows.toRecord(MasterRows.toEntity(r)))
        assertTrue(MasterRows.parseApplications("lixo").isEmpty())
    }
}
