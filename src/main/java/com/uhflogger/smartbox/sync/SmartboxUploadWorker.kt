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
        return if (summary.retryLater) Result.retry() else Result.success()
    }

    /**
     * A lista de fazendas da conta só era atualizada ao abrir a tela de
     * configuração. A coleta depende dela (quais bebedouros baixar), então o
     * envio a renova no máximo uma vez por hora. Falhar aqui não impede o envio:
     * a lista em disco continua valendo.
     */
    private fun refreshFarmsIfDue(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - SmartboxPrefs.lastFarmsRefresh(ctx) < FARMS_REFRESH_MS) return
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
        private const val FARMS_REFRESH_MS = 60 * 60_000L

        fun scheduleNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SmartboxUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
