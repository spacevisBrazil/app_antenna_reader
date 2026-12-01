package com.uhflogger.smartbox.passes

import com.uhflogger.smartbox.ble.Advertisement
import com.uhflogger.smartbox.ble.SmartboxProtocol
import com.uhflogger.smartbox.ble.decodeStateFlags
import com.uhflogger.smartbox.collect.AutoCollectRules
import org.json.JSONObject
import java.time.Instant

/**
 * Passagens do aparelho pelo bebedouro, com ou sem leitura (regras puras).
 * Porte de spacevis-mobile/src/features/smartbox/domain/passes.ts e
 * sync/passUploader.ts; backend: POST /api/antenna-fixed/v1/farms/{farm}/contacts
 * (tabela antenna_fixed_contact, migration 109).
 *
 * Até aqui só a LEITURA deixava rastro. Vagão que passou e não achou nada, que
 * caiu no meio do download ("Parte fora de ordem", Locks 26/11 a 01/12/2026)
 * ou que estava na fazenda errada não deixava registro, e não dava para separar
 * "ninguém passou" de "passou e estava vazio".
 *
 * Fazenda: a passagem sobe pela fazenda do PRÓPRIO bebedouro quando ele é do
 * aparelho ([passFarmFor]); o backend grava o contato na fazenda do módulo.
 * Dado de uma fazenda nunca vai para a outra.
 */
object PassRules {

    /** Os valores que o backend aceita (antenna_fixed_contact.outcome). */
    enum class Outcome(val wire: String, val rank: Int) {
        SEEN("seen", 1),
        DOWNLOADED("downloaded", 3),
        EMPTY("empty", 3),
        FAILED("failed", 3),
        BLOCKED_OTHER_FARM("blocked_other_farm", 2),
        BLOCKED_CONFIG_MODE("blocked_config_mode", 2),
        BLOCKED_WEAK_SIGNAL("blocked_weak_signal", 0),
        BLOCKED_PROTOCOL("blocked_protocol", 2),
    }

    const val APP_NAME = "uhf-logger"
    const val BATCH_SIZE = 200

    /** Uma observação por caixa nesta janela (o anúncio se repete a cada poucos segundos). */
    const val OBSERVATION_WINDOW_MS = 5 * 60_000L

    /** O backend descarta passagem mais velha que isto; guardar não adianta. */
    const val MAX_AGE_MS = 90L * 24 * 60 * 60_000

    /** Enviadas ficam um tempo para diagnóstico local e depois saem. */
    const val SENT_RETENTION_MS = 7L * 24 * 60 * 60_000

    /**
     * Teto de observações (`seen` / sinal fraco) pendentes. Aparelho parado perto
     * de um bebedouro, sem rede, gera uma a cada 5 min; acima disto as mais
     * velhas saem primeiro. Tentativas de descarga e bloqueios nunca são cortados.
     */
    const val MAX_PENDING_OBSERVATIONS = 2_000

    /**
     * O que o anúncio diz desta caixa para ESTE aparelho, sem conectar. Mesma
     * ordem de bloqueio da coleta ([AutoCollectRules.blockReason]), sem os
     * estados que são do aparelho e não da caixa (pausa, sumiu da janela).
     */
    fun observationOutcome(adv: Advertisement, rssi: Int, myFarms: Set<Long>): Outcome = when {
        adv.proto != SmartboxProtocol.VERSION -> Outcome.BLOCKED_PROTOCOL
        adv.farmId !in myFarms -> Outcome.BLOCKED_OTHER_FARM
        decodeStateFlags(adv.state).configMode -> Outcome.BLOCKED_CONFIG_MODE
        rssi < AutoCollectRules.MIN_RSSI -> Outcome.BLOCKED_WEAK_SIGNAL
        else -> Outcome.SEEN
    }

    data class LastObservation(val outcome: Outcome, val at: Long)

    /**
     * Vale gravar esta observação? Uma por caixa a cada [OBSERVATION_WINDOW_MS],
     * salvo quando ela diz mais que a última da janela (sinal fraco → visto →
     * bloqueado). Pendentes mudando não contam: num bebedouro movimentado elas
     * sobem a cada poucos segundos.
     */
    fun shouldRecordObservation(last: LastObservation?, outcome: Outcome, now: Long): Boolean {
        if (last == null || now - last.at >= OBSERVATION_WINDOW_MS) return true
        return outcome.rank > last.outcome.rank
    }

    /**
     * Fazenda pela qual uma passagem sobe: a da caixa, quando é do aparelho;
     * senão a selecionada; sem selecionada, a primeira vinculada (o envio
     * precisa de uma fazenda do aparelho — o farmValidator recusa as outras).
     * `null` = aparelho sem fazenda (nada a registrar).
     */
    fun passFarmFor(boxFarmId: Long?, myFarms: Set<Long>, selected: Long?): Long? {
        if (boxFarmId != null && boxFarmId in myFarms) return boxFarmId
        if (selected != null && selected in myFarms) return selected
        return myFarms.minOrNull()
    }

    enum class Verdict { SENT, REJECTED, STOP, SKIP_FARM }

    /**
     * 2xx enviado; 400/422 recusado (reenviar travaria a fila); 404 = backend
     * ainda sem o endpoint, 401/408/429/5xx/rede = para e tenta depois; outro 4xx
     * (403) = pula só esta fazenda.
     */
    fun classify(status: Int?): Verdict = when {
        status == null -> Verdict.STOP
        status in 200..299 -> Verdict.SENT
        status == 400 || status == 422 -> Verdict.REJECTED
        status == 404 || status == 401 || status == 408 || status == 429 -> Verdict.STOP
        status >= 500 || status < 400 -> Verdict.STOP
        else -> Verdict.SKIP_FARM
    }

    /** Item do lote no formato do backend (antennaFixedContactService.toContactRow). */
    fun toJson(p: Pass): JSONObject = JSONObject()
        .put("clientId", p.clientId)
        .put("moduleId", p.moduleId)
        .put("outcome", p.outcome.wire)
        .put("occurredAt", Instant.ofEpochMilli(p.occurredAt).toString())
        .put("boxFarmId", p.boxFarmId ?: JSONObject.NULL)
        .put("pendingBefore", p.pendingBefore ?: JSONObject.NULL)
        .put("pendingAfter", p.pendingAfter ?: JSONObject.NULL)
        .put("readingsDownloaded", p.readingsDownloaded ?: JSONObject.NULL)
        .put("rssiDbm", p.rssi ?: JSONObject.NULL)
        .put("durationMs", p.durationMs ?: JSONObject.NULL)
        .put("errorCode", p.errorCode ?: JSONObject.NULL)
        .put("errorMessage", p.errorMessage?.take(500) ?: JSONObject.NULL)
        .put("appName", APP_NAME)
        .put("appVersion", p.appVersion ?: JSONObject.NULL)
}

/** Uma passagem na fila local. */
data class Pass(
    /** UUID; o backend deduplica por ele (a fila offline reenvia). */
    val clientId: String,
    val moduleId: String,
    val outcome: PassRules.Outcome,
    /** ms, relógio do aparelho. */
    val occurredAt: Long,
    /** Fazenda pela qual sobe ([PassRules.passFarmFor]). */
    val farmId: Long,
    /** Fazenda que a caixa anunciou (`null` = sem fazenda). */
    val boxFarmId: Long?,
    val pendingBefore: Int? = null,
    val pendingAfter: Long? = null,
    val readingsDownloaded: Int? = null,
    val rssi: Int? = null,
    val durationMs: Long? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val appVersion: String? = null,
)
