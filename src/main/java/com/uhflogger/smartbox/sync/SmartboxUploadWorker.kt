package com.uhflogger.smartbox.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.uhflogger.backend.BackendSettings
import com.uhflogger.backend.DeviceAuthManager
import com.uhflogger.smartbox.collect.SmartboxCollector
import com.uhflogger.smartbox.SmartboxPrefs
import com.uhflogger.smartbox.data.RoomSmartboxRepository
import com.uhflogger.smartbox.passes.PassUploader
import com.uhflogger.smartbox.passes.RoomPassStore
import java.util.concurrent.TimeUnit

/**
 * Envio das leituras da smartbox ao backend, na mesma esteira do app
 * (WorkManager, como o BackendUploadWorker): só roda com rede, um por vez
 * (trabalho único), e tenta de novo sozinho com backoff quando para por rede ou
 * servidor. A coleta só avisa no fim de cada descarga ([scheduleNow]).
 */
class SmartboxUploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val ctx = applicationContext
        val farmId = BackendSettings.getFarmId(ctx).toLong()
        if (farmId <= 0) return Result.success()
        val repo = RoomSmartboxRepository.get(ctx)

        // Cadastro no backend é por fazenda: trocou a fazenda, recadastra tudo.
        if (SmartboxPrefs.lastUploadFarm(ctx) != farmId) {
            repo.resetRegistrations()
            SmartboxPrefs.setLastUploadFarm(ctx, farmId)
        }

        refreshFarmsIfDue(ctx)
        // A selecionada primeiro; depois as outras fazendas da conta (vagão de grupo de fazendas).
        val farms = listOf(farmId) + (SmartboxCollector.allowedFarms(ctx) - farmId).sorted()
        val summary = SmartboxUploader.uploadAllFarms(farms, repo, SmartboxApi.Backend(ctx)) { System.currentTimeMillis() }
        Log.i(
            TAG,
            "envio: ${summary.sentReadings} enviadas (${summary.accepted} aceitas), ${summary.rejectedReadings} recusadas, " +
                "${summary.otherFarmPending} de outra fazenda paradas, ${summary.errors.size} erro(s), parou=${summary.stoppedBecause}",
        )
        SmartboxPrefs.setLastUpload(ctx, summary)
        // Passagens (com ou sem leitura) depois das leituras; com a rede ruim
        // (envio das leituras parou) nem tenta. Falha aqui não muda o resultado
        // do worker: a fila fica e sobe no próximo envio.
        if (!summary.retryLater) uploadPasses(ctx)
        return if (summary.retryLater) Result.retry() else Result.success()
    }

    private fun uploadPasses(ctx: Context) {
        try {
            val s = PassUploader.upload(RoomPassStore.get(ctx), PassUploader.Backend(ctx), { System.currentTimeMillis() })
            Log.i(TAG, "passagens: ${s.sent} enviadas, ${s.rejected} recusadas, parou=${s.stoppedBecause}")
        } catch (e: Exception) {
            Log.w(TAG, "passagens não enviadas: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * A lista de fazendas da conta só era atualizada ao abrir a tela de
     * configuração. A coleta depende dela (quais bebedouros baixar), então o
     * envio a renova no máximo uma vez por hora. Falhar aqui não impede o envio:
     * a lista em disco continua valendo.
     */
    private fun refreshFarmsIfDue(ctx: Context) {
        val now = System.currentTimeMillis()
        if (!isFarmsRefreshDue(SmartboxPrefs.lastFarmsRefresh(ctx), now)) return
        try {
            val token = DeviceAuthManager.validAccessToken(ctx) ?: return
            if (DeviceAuthManager.fetchFarms(ctx, token) != null) SmartboxPrefs.setLastFarmsRefresh(ctx, now)
        } catch (e: Exception) {
            Log.w(TAG, "não atualizou as fazendas: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SmartboxUploadWorker"
        private const val WORK_NAME = "smartbox_upload"
        const val FARMS_REFRESH_MS = 60 * 60_000L

        fun isFarmsRefreshDue(lastRefreshAt: Long, now: Long): Boolean = now - lastRefreshAt >= FARMS_REFRESH_MS

        /**
         * Chamado pelo laço da coleta (heartbeat de 15 min). Sem isto a lista de
         * fazendas só se renovava quando o envio rodava — ao subir a coleta e
         * depois de uma descarga —, e um vagão com o app aberto por dias, sem
         * coletar justamente porque a fazenda nova não estava na lista, nunca a
         * receberia. Agenda o envio, que renova a lista antes de enviar.
         */
        fun scheduleFarmsRefreshIfDue(context: Context) {
            if (isFarmsRefreshDue(SmartboxPrefs.lastFarmsRefresh(context), System.currentTimeMillis())) scheduleNow(context)
        }

        /**
         * Pedido das passagens: agenda só se NÃO há envio na fila (KEEP). Com
         * APPEND, um caminhão sem rede empilharia um pedido por passagem no
         * WorkManager; o envio que já está na fila sobe as passagens junto.
         */
        fun scheduleIfIdle(context: Context) {
            val request = OneTimeWorkRequestBuilder<SmartboxUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun scheduleNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SmartboxUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
