package com.uhflogger.smartbox.master

import com.uhflogger.smartbox.ble.Bytes
import com.uhflogger.smartbox.ble.DownloadSession
import com.uhflogger.smartbox.ble.Op
import com.uhflogger.smartbox.ble.Status
import com.uhflogger.smartbox.ble.statusMessage
import com.uhflogger.smartbox.domain.ConfigForms
import kotlinx.coroutines.CancellationException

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
        /** Pediram para parar antes do GET ou do SET (P17/P28). */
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
        /** Caiu durante o SET_CONFIG, sem resposta: continua `aplicando`. */
        SEND_DROPPED("send_dropped"),
    }

    enum class Step { CHECKING, SENDING }

    data class Result(
        val outcome: Outcome,
        /** Só os NOMES dos campos diferentes (nunca valores). */
        val fields: List<String> = emptyList(),
        val text: String? = null,
    )

    /** Queda no meio: o registro já foi gravado; quem chamou trata como falha de conexão. */
    class SessionDropped(val result: Result, cause: Throwable) : Exception(cause.message, cause)

    /**
     * @param farmId fazenda do CHALLENGE (não a selecionada, nem a do anúncio).
     * @param advCfg `cfg` do anúncio que escolheu esta smartbox.
     * @param snapshot master e registros lidos ao conectar (P12).
     * @param shouldStop conferido antes do GET e antes do SET (P17/P28).
     * @param save grava no banco e só volta depois de gravado.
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
        save: suspend (MasterBoxRecord) -> Unit,
    ): Result {
        val master = snapshot.master(farmId)
        val rec = snapshot.box(farmId, moduleId)
        if (master == null || !MasterRules.needsCheck(master, rec, advCfg, now())) return Result(Outcome.NOT_NEEDED)
        if (shouldStop()) return Result(Outcome.STOPPED)

        // 3. GET_CONFIG
        onStep(Step.CHECKING)
        val res = try {
            session.call(Op.GET_CONFIG)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            save(MasterRules.error(rec, farmId, moduleId, master, reason, now()))
            throw SessionDropped(Result(Outcome.CHECK_DROPPED, text = reason), e)
        }
        when {
            res.status == Status.UNKNOWN_COMMAND -> {
                save(MasterRules.withState(rec, farmId, moduleId, master, MasterState.FIRMWARE, null, now()))
                return Result(Outcome.FIRMWARE)
            }
            res.status != Status.OK -> {
                val reason = if (res.status == Status.ERROR_TEXT && res.data.isEmpty()) {
                    "falha interna ao ler a configuração"
                } else {
                    statusMessage(res.status, res.data)
                }
                save(MasterRules.error(rec, farmId, moduleId, master, reason, now()))
                return Result(Outcome.CHECK_ERROR, text = reason)
            }
        }
        val loaded = ConfigForms.parseGetConfig(Bytes.toAscii(res.data))

        // 4–5. comparar e decidir
        val sendPayload: String
        val fields: List<String>
        when (val d = MasterRules.decide(master.form, loaded, rec, now())) {
            is MasterRules.Decision.Equal -> {
                save(MasterRules.equal(rec, farmId, moduleId, master, advCfg, now()))
                return Result(Outcome.EQUAL)
            }
            is MasterRules.Decision.LimitReached -> {
                save(MasterRules.withState(rec, farmId, moduleId, master, MasterState.NAO_FICOU, null, now()))
                return Result(Outcome.NOT_STUCK, d.fields)
            }
            is MasterRules.Decision.Invalid -> {
                save(MasterRules.withState(rec, farmId, moduleId, master, MasterState.RECUSADA, d.text, now()))
                return Result(Outcome.REFUSED, text = d.text)
            }
            is MasterRules.Decision.Send -> {
                sendPayload = d.payload
                fields = d.fields
            }
        }
        if (shouldStop()) return Result(Outcome.STOPPED, fields)

        // 6. GRAVAR antes de mandar: se o app morrer, sabe que pode ter recebido (P3/P5).
        val applying = MasterRules.applying(rec, farmId, moduleId, master, advCfg, now())
        save(applying)

        // 7. SET_CONFIG sem farm_id (D4).
        onStep(Step.SENDING)
        val set = try {
            session.call(Op.SET_CONFIG, Bytes.ascii(sendPayload))
        } catch (e: CancellationException) {
            throw e   // continua `aplicando`
        } catch (e: Exception) {
            throw SessionDropped(Result(Outcome.SEND_DROPPED, fields, e.message), e)
        }
        return when (set.status) {
            // 4/5 só existem com farm_id; se vierem, a configuração foi salva.
            Status.OK, Status.DIFFERENT_FARM, Status.FARM_FROM_KEY -> {
                save(MasterRules.withState(applying, farmId, moduleId, master, MasterState.APLICADA, null, now()))
                Result(Outcome.APPLIED, fields)
            }
            Status.ERROR_TEXT -> {
                val text = Bytes.toAscii(set.data).ifEmpty { "sem motivo" }
                save(MasterRules.withState(applying, farmId, moduleId, master, MasterState.RECUSADA, text, now()))
                Result(Outcome.REFUSED, fields, text)
            }
            Status.UNKNOWN_COMMAND -> {
                save(MasterRules.withState(applying, farmId, moduleId, master, MasterState.FIRMWARE, null, now()))
                Result(Outcome.FIRMWARE, fields)
            }
            else -> {
                val text = statusMessage(set.status, set.data)
                save(MasterRules.withState(applying, farmId, moduleId, master, MasterState.RECUSADA, text, now()))
                Result(Outcome.REFUSED, fields, text)
            }
        }
    }

    /** Evento do desfecho (pedido §5.4), para a lista e o log. null = nada a contar. */
    fun eventText(name: String, r: Result): String? = when (r.outcome) {
        Outcome.EQUAL -> "$name: configuração igual à master"
        Outcome.APPLIED -> "$name: master enviada (${MasterRules.fieldsText(r.fields)}), reiniciando"
        Outcome.REFUSED -> "$name: recusou a master: ${r.text.orEmpty()}"
        Outcome.CHECK_ERROR, Outcome.CHECK_DROPPED -> "$name: não deu para conferir a configuração (${r.text.orEmpty()})"
        else -> null
    }
}
