package com.uhflogger.smartbox.passes

import android.content.Context
import com.uhflogger.backend.BackendApi
import com.uhflogger.backend.BackendSettings
import com.uhflogger.backend.DeviceAuthManager
import org.json.JSONArray
import org.json.JSONObject

/** Envio de um lote de passagens de UMA fazenda. Devolve o HTTP (`null` = sem rede). */
fun interface PassesBackend {
    fun send(farmId: Long, passes: List<Pass>): Int?
}

/**
 * Envio da fila de passagens, fazenda por fazenda. Cada lote vai pela fazenda
 * gravada na passagem (a do bebedouro, quando é do aparelho), com caminho e
 * header `farmid` iguais. Não lança: o resumo diz o que subiu.
 */
object PassUploader {

    data class Summary(val sent: Int, val rejected: Int, val stoppedBecause: Int?, val stopped: Boolean)

    fun upload(store: PassStore, backend: PassesBackend, now: () -> Long, maxBatches: Int = 20): Summary {
        store.cleanup(now())
        var sent = 0
        var rejected = 0
        var batches = 0
        farms@ for (farmId in store.farmsWithPending()) {
            while (true) {
                if (batches >= maxBatches) break@farms
                val batch = store.nextPending(farmId, PassRules.BATCH_SIZE)
                if (batch.isEmpty()) break
                batches += 1
                val ids = batch.map { it.clientId }
                val status = backend.send(farmId, batch)
                when (PassRules.classify(status)) {
                    PassRules.Verdict.SENT -> {
                        store.markSent(ids, now())
                        sent += batch.size
                    }
                    PassRules.Verdict.REJECTED -> {
                        store.markRejected(ids, "HTTP $status")
                        rejected += batch.size
                    }
                    PassRules.Verdict.SKIP_FARM -> continue@farms
                    PassRules.Verdict.STOP -> return Summary(sent, rejected, status, stopped = true)
                }
            }
        }
        return Summary(sent, rejected, null, stopped = false)
    }

    /** POST /api/antenna-fixed/v1/farms/{farm}/contacts com a credencial do aparelho; 401 renova uma vez. */
    class Backend(private val context: Context) : PassesBackend {
        override fun send(farmId: Long, passes: List<Pass>): Int? {
            val farm = farmId.toInt()
            val url = "${BackendSettings.getBaseUrl(context)}/api/antenna-fixed/v1/farms/$farm/contacts"
            val body = JSONObject().put("contacts", JSONArray(passes.map { PassRules.toJson(it) }))
            var token = DeviceAuthManager.validAccessToken(context) ?: return 401
            return try {
                var response = BackendApi.post(url, body, DeviceAuthManager.authHeaders(token, farm))
                if (response.status == 401) {
                    token = DeviceAuthManager.refresh(context) ?: return 401
                    response = BackendApi.post(url, body, DeviceAuthManager.authHeaders(token, farm))
                }
                response.status
            } catch (e: Exception) {
                null
            }
        }
    }
}
