package com.uhflogger.smartbox.master

import com.uhflogger.smartbox.ble.Bytes
import com.uhflogger.smartbox.ble.DownloadSession
import com.uhflogger.smartbox.ble.Op
import com.uhflogger.smartbox.ble.Status
import com.uhflogger.smartbox.ble.statusMessage
import com.uhflogger.smartbox.domain.ConfigForms
import kotlinx.coroutines.CancellationException

/** Atualização atômica do registro de uma smartbox (sobre o registro ATUAL do banco). */
typealias MasterUpdate = suspend ((MasterBoxRecord?) -> MasterBoxRecord) -> MasterBoxRecord

/**
 * Conferência e envio da master DENTRO da sessão da coleta automática, logo
 * depois da descarga terminar com n = 0 (pedido §5.3 passos 2 a 7). Uma
 * pergunta por vez, sem pausa entre a descarga e o GET_CONFIG.
 *
 * Não abre nem fecha conexão: quem chamou desconecta SEMPRE (passo 8; o
 * reinício da smartbox só acontece ao desconectar).
 */
object MasterSync {

    enum class Outcome(val wire: String) {
        /** Não precisava conferir (ou a fazenda não tem master). Nada foi perguntado. */
        NOT_NEEDED("not_needed"),
        /**
         * Pediram para parar antes do GET ou do SET (P17/P28), ou o registro
         * mudou entre a leitura e o envio (exceção marcada, outra conferência).
         */
        STOPPED("stopped"),
        EQUAL("equal"),
        APPLIED("applied"),
        REFUSED("refused"),
        FIRMWARE("firmware"),
        NOT_STUCK("not_stuck"),
        /** GET_CONFIG com status 1 (ou outro status): erro com espera, a sessão segue boa. */
        CHECK_ERROR("check_error"),
        /** A sessão quebrou no GET_CONFIG: erro + falha de conexão. */
        CHECK_DROPPED("check_dropped"),
        /** Corte forçado (leitor pediu o rádio, coleta parou) durante o GET_CONFIG. Nada foi escrito na smartbox. */
        CHECK_CUT("check_cut"),
        /** Caiu durante o SET_CONFIG, sem resposta: continua `aplicando`. */
        SEND_DROPPED("send_dropped"),
        /** Corte forçado durante o SET_CONFIG (pode ter chegado): continua `aplicando`. */
        SEND_CUT("send_cut"),
        /** O banco da master falhou: a descarga vale; nada é enviado sem `aplicando` gravado. */
        STORE_ERROR("store_error"),
    }

    enum class Step { CHECKING, SENDING }

    data class Result(
        val outcome: Outcome,
        /** Só os NOMES dos campos diferentes (nunca valores). */
        val fields: List<String> = emptyList(),
        val text: String? = null,
        /** Falha ao gravar o desfecho no banco da master (o desfecho no rádio vale). */
        val storeError: String? = null,
    )

    /** Queda no meio: o registro já foi gravado; quem chamou trata como falha de conexão. */
    class SessionDropped(val result: Result, cause: Throwable) : Exception(cause.message, cause)

    /** null = gravou; senão o motivo (erro de banco nunca derruba a descarga, §8). */
    private suspend fun write(update: MasterUpdate, transform: (MasterBoxRecord?) -> MasterBoxRecord): String? = try {
        update(transform)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "banco local: ${e.message ?: e.javaClass.simpleName}"
    }

    /**
     * @param farmId fazenda do CHALLENGE (não a selecionada, nem a do anúncio).
     * @param advCfg `cfg` do anúncio que escolheu esta smartbox.
     * @param snapshot master e registros lidos ao conectar (P12). Só decide SE confere;
     *   toda escrita parte do registro atual do banco ([update]).
     * @param shouldStop conferido antes do GET e antes do SET (P17/P28).
     * @throws SessionDropped se a sessão quebrou no GET ou no SET (o registro já está gravado).
     */
    suspend fun run(
        session: DownloadSession,
        moduleId: String,
        farmId: Long,
        advCfg: Int,
        snapshot: MasterSnapshot,
        now: () -> Long,
        shouldStop: () -> Boolean,
        onStep: (Step) -> Unit,
        update: MasterUpdate,
    ): Result {
        val master = snapshot.master(farmId)
        val seen = snapshot.box(farmId, moduleId)
        if (master == null || !MasterRules.needsCheck(master, seen, advCfg, now())) return Result(Outcome.NOT_NEEDED)
        if (shouldStop()) return Result(Outcome.STOPPED)

        // 3. GET_CONFIG
        onStep(Step.CHECKING)
        val res = try {
            session.call(Op.GET_CONFIG)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            val err = write(update) { cur -> MasterRules.error(cur, farmId, moduleId, master, reason, now()) }
            throw SessionDropped(Result(Outcome.CHECK_DROPPED, text = reason, storeError = err), e)
        }
        when {
            res.status == Status.UNKNOWN_COMMAND -> {
                val err = write(update) { cur -> MasterRules.withState(cur, farmId, moduleId, master, MasterState.FIRMWARE, null, now()) }
                return Result(Outcome.FIRMWARE, storeError = err)
            }
            res.status != Status.OK -> {
                val reason = if (res.status == Status.ERROR_TEXT && res.data.isEmpty()) {
                    "falha interna ao ler a configuração"
                } else {
                    statusMessage(res.status, res.data)
                }
                val err = write(update) { cur -> MasterRules.error(cur, farmId, moduleId, master, reason, now()) }
                return Result(Outcome.CHECK_ERROR, text = reason, storeError = err)
            }
        }
        val loaded = ConfigForms.parseGetConfig(Bytes.toAscii(res.data))

        // 4–5. comparar e decidir (limite D5 com as aplicações lidas ao conectar;
        // o passo 6 confere de novo sobre o registro atual).
        val sendPayload: String
        val fields: List<String>
        when (val d = MasterRules.decide(master.form, loaded, seen, now())) {
            is MasterRules.Decision.Equal -> {
                val err = write(update) { cur -> MasterRules.equal(cur, farmId, moduleId, master, advCfg, now()) }
                return Result(Outcome.EQUAL, storeError = err)
            }
            is MasterRules.Decision.LimitReached -> {
                val err = write(update) { cur -> MasterRules.withState(cur, farmId, moduleId, master, MasterState.NAO_FICOU, null, now()) }
                return Result(Outcome.NOT_STUCK, d.fields, storeError = err)
            }
            is MasterRules.Decision.Invalid -> {
                val err = write(update) { cur -> MasterRules.withState(cur, farmId, moduleId, master, MasterState.RECUSADA, d.text, now()) }
                return Result(Outcome.REFUSED, text = d.text, storeError = err)
            }
            is MasterRules.Decision.Send -> {
                sendPayload = d.payload
                fields = d.fields
            }
        }
        if (shouldStop()) return Result(Outcome.STOPPED, fields)

        // 6. GRAVAR antes de mandar, sobre o registro ATUAL: se nesse meio tempo
        // marcaram exceção ou o registro mudou (outra conferência, retry), não envia.
        var changed = false
        val err = write(update) { cur ->
            changed = cur?.exception == true || cur?.signature != seen?.signature ||
                cur?.state != seen?.state || cur?.applications != seen?.applications
            if (changed) cur ?: MasterBoxRecord(farmId, moduleId)
            else MasterRules.applying(cur, farmId, moduleId, master, advCfg, now())
        }
        if (err != null) return Result(Outcome.STORE_ERROR, fields, storeError = err)   // sem `aplicando` gravado, sem SET
        if (changed) return Result(Outcome.STOPPED, fields, "o registro mudou antes do envio")

        // 7. SET_CONFIG sem farm_id (D4).
        onStep(Step.SENDING)
        val set = try {
            session.call(Op.SET_CONFIG, Bytes.ascii(sendPayload))
        } catch (e: CancellationException) {
            throw e   // continua `aplicando`
        } catch (e: Exception) {
            throw SessionDropped(Result(Outcome.SEND_DROPPED, fields, e.message), e)
        }
        val (state, outcome, text) = when (set.status) {
            // 4/5 só existem com farm_id; se vierem, a configuração foi salva.
            Status.OK, Status.DIFFERENT_FARM, Status.FARM_FROM_KEY -> Triple(MasterState.APLICADA, Outcome.APPLIED, null)
            Status.ERROR_TEXT -> Triple(MasterState.RECUSADA, Outcome.REFUSED, Bytes.toAscii(set.data).ifEmpty { "sem motivo" })
            Status.UNKNOWN_COMMAND -> Triple(MasterState.FIRMWARE, Outcome.FIRMWARE, null)
            else -> Triple(MasterState.RECUSADA, Outcome.REFUSED, statusMessage(set.status, set.data))
        }
        // Falhou gravar aqui: fica `aplicando` e confere na próxima passada (seguro).
        val after = write(update) { cur -> MasterRules.withState(cur, farmId, moduleId, master, state, text, now()) }
        return Result(outcome, fields, text, after)
    }

    /** Evento do desfecho (pedido §5.4), para a lista e o log. null = nada a contar. */
    fun eventText(name: String, r: Result): String? = when (r.outcome) {
        Outcome.EQUAL -> "$name: configuração igual à master"
        Outcome.APPLIED -> "$name: master enviada (${MasterRules.fieldsText(r.fields)}), reiniciando"
        Outcome.REFUSED -> "$name: recusou a master: ${r.text.orEmpty()}"
        Outcome.CHECK_ERROR, Outcome.CHECK_DROPPED, Outcome.CHECK_CUT ->
            "$name: não deu para conferir a configuração (${r.text.orEmpty()})"
        Outcome.STORE_ERROR -> "$name: não deu para conferir a configuração (${r.storeError.orEmpty()})"
        else -> null
    }
}
