package com.uhflogger.smartbox.passes

import android.content.Context
import android.util.Log
import com.uhflogger.BuildConfig
import com.uhflogger.smartbox.ble.DownloadException
import com.uhflogger.smartbox.ble.DownloadResult
import com.uhflogger.smartbox.ble.NearbySmartbox
import com.uhflogger.smartbox.sync.SmartboxUploadWorker
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Grava as passagens na fila local e pede o envio. Nunca lança: registrar a
 * passagem é diagnóstico, não pode atrapalhar a descarga nem o scan. A escrita
 * vai numa thread própria (o laço da coleta não espera o disco).
 */
object PassRecorder {
    private const val TAG = "PassRecorder"

    /** Passagem nova pede envio no máximo uma vez neste intervalo (o envio já roda em outros gatilhos). */
    private const val UPLOAD_THROTTLE_MS = 5 * 60_000L

    private val io = Executors.newSingleThreadExecutor()
    private val lastObservation = ConcurrentHashMap<String, PassRules.LastObservation>()
    @Volatile private var lastUploadRequest = 0L

    /** O que se sabe da caixa antes de tentar a descarga. */
    data class Session(
        val moduleId: String,
        /** Fazenda pela qual a passagem sobe; atualize com a do CHALLENGE quando conectar. */
        var farmId: Long,
        var boxFarmId: Long?,
        var pendingBefore: Int?,
        val rssi: Int?,
        val startedAt: Long = System.currentTimeMillis(),
    )

    /**
     * Anúncios ouvidos pelo scan: viram passagem sem conexão (`seen` ou o
     * bloqueio que impede a descarga). Uma por caixa a cada 5 min, salvo quando
     * o motivo fica mais informativo.
     */
    fun observe(context: Context, nearby: Collection<NearbySmartbox>, myFarms: Set<Long>, selected: Long?, now: Long) {
        for (box in nearby) {
            val boxFarmId = box.adv.farmId.takeIf { it > 0 }
            val farmId = PassRules.passFarmFor(boxFarmId, myFarms, selected) ?: continue
            val outcome = PassRules.observationOutcome(box.adv, box.rssi, myFarms)
            // Por fazenda também: a passagem de caixa alheia sobe pela selecionada.
            val key = "$farmId|${box.adv.moduleId}"
            if (!PassRules.shouldRecordObservation(lastObservation[key], outcome, now)) continue
            lastObservation[key] = PassRules.LastObservation(outcome, now)
            record(
                context,
                Pass(
                    clientId = UUID.randomUUID().toString(), moduleId = box.adv.moduleId, outcome = outcome,
                    occurredAt = now, farmId = farmId, boxFarmId = boxFarmId,
                    pendingBefore = box.adv.pending, rssi = box.rssi, appVersion = BuildConfig.VERSION_NAME,
                ),
            )
        }
    }

    /** Descarga terminou: `downloaded` com N leituras ou `empty`. */
    fun downloaded(context: Context, s: Session, result: DownloadResult) {
        val now = System.currentTimeMillis()
        record(
            context,
            base(s, if (result.readings > 0) PassRules.Outcome.DOWNLOADED else PassRules.Outcome.EMPTY, now).copy(
                pendingAfter = result.remaining,
                readingsDownloaded = result.readings,
            ),
        )
    }

    /** Conectou e a caixa não deixou baixar: fazenda que não é do aparelho ou modo configuração. */
    fun blocked(context: Context, s: Session, outcome: PassRules.Outcome) =
        record(context, base(s, outcome, System.currentTimeMillis()))

    /** Tentativa que deu erro (conexão, queda no meio, recusa da caixa). */
    fun failed(context: Context, s: Session, error: Throwable) {
        if (error is DownloadException && error.kind == DownloadException.Kind.CONFIG_MODE) {
            blocked(context, s, PassRules.Outcome.BLOCKED_CONFIG_MODE)
            return
        }
        record(
            context,
            base(s, PassRules.Outcome.FAILED, System.currentTimeMillis()).copy(
                errorCode = error.javaClass.simpleName,
                errorMessage = error.message ?: error.javaClass.simpleName,
            ),
        )
    }

    private fun base(s: Session, outcome: PassRules.Outcome, now: Long) = Pass(
        clientId = UUID.randomUUID().toString(), moduleId = s.moduleId, outcome = outcome, occurredAt = now,
        farmId = s.farmId, boxFarmId = s.boxFarmId, pendingBefore = s.pendingBefore, rssi = s.rssi,
        durationMs = (now - s.startedAt).coerceAtLeast(0), appVersion = BuildConfig.VERSION_NAME,
    )

    private fun record(context: Context, pass: Pass) {
        val app = context.applicationContext
        io.execute {
            try {
                RoomPassStore.get(app).insert(pass)
                val now = System.currentTimeMillis()
                if (now - lastUploadRequest >= UPLOAD_THROTTLE_MS) {
                    lastUploadRequest = now
                    SmartboxUploadWorker.scheduleIfIdle(app)
                }
            } catch (e: Exception) {
                Log.w(TAG, "passagem ${pass.moduleId}/${pass.outcome.wire} não gravada: ${e.message}")
            }
        }
    }
}
