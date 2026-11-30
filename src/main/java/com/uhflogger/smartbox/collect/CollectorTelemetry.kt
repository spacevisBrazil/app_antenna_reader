package com.uhflogger.smartbox.collect

import com.uhflogger.analytics.ConnectionTelemetry
import com.uhflogger.smartbox.ble.NearbySmartbox
import com.uhflogger.smartbox.ble.decodeStateFlags

/**
 * Telemetria do laço da coleta automática: o que acontece ANTES de uma sessão.
 * Sem isso, "não coletou" não deixa rastro: o serviço pode não ter subido, a
 * busca pode não achar nada ou a caixa pode ser descartada por uma regra do
 * §7.2, e nenhum desses casos gera evento de sessão. Montagem e limites puros, testados.
 */
object CollectorTelemetry {
    const val EVENT_SEEN = "Smartbox Seen"
    const val EVENT_STARTED = "Smartbox Collector Started"
    const val EVENT_STOPPED = "Smartbox Collector Stopped"
    const val EVENT_HEARTBEAT = "Smartbox Collector Heartbeat"
    const val EVENT_SERVICE_REFUSED = "Smartbox Service Refused"

    /** Mesma caixa com o mesmo veredito: no máximo um evento a cada 30 min. */
    const val SEEN_REPEAT_MS = 30 * 60_000L
    const val HEARTBEAT_INTERVAL_MS = 15 * 60_000L

    /** Veredito da caixa: o bloqueio do §7.2 em minúsculas, ou candidata. */
    const val VERDICT_CANDIDATE = "candidate"

    object StopReason {
        /** Chave, fazenda, preferência ou permissão faltando. */
        const val DISABLED = "disabled"
        /** O serviço foi parado ou destruído. */
        const val STOPPED = "stopped"
    }

    object RefusedStep {
        const val START_SERVICE = "start_service"
        const val START_FOREGROUND = "start_foreground"
    }

    data class SeenReport(val verdict: String, val at: Long)

    fun verdict(block: AutoCollectRules.Block?): String = block?.name?.lowercase() ?: VERDICT_CANDIDATE

    /** Reporta na primeira vez, quando o veredito muda ou a cada [SEEN_REPEAT_MS]. */
    fun shouldReportSeen(last: SeenReport?, verdict: String, now: Long): Boolean =
        last == null || last.verdict != verdict || now - last.at >= SEEN_REPEAT_MS

    fun shouldHeartbeat(lastAt: Long, now: Long): Boolean = now - lastAt >= HEARTBEAT_INTERVAL_MS

    fun seen(
        box: NearbySmartbox,
        myFarms: Set<Long>,
        verdict: String,
        readerState: String,
        collectMode: String,
        now: Long,
    ): Map<String, Any?> {
        val flags = decodeStateFlags(box.adv.state)
        return mapOf(
            "module_id" to box.adv.moduleId,
            "verdict" to verdict,
            "box_farm_id" to box.adv.farmId,
            "my_farm_ids" to myFarms.sorted().joinToString(","),
            "pending" to box.adv.pending,
            "rssi_dbm" to box.rssi,
            "adv_age_ms" to (now - box.seenAt).coerceAtLeast(0),
            "proto" to box.adv.proto,
            "config_mode" to flags.configMode,
            "memory_full" to flags.memoryFull,
            "wifi" to flags.wifi,
            "reader_state" to readerState,
            "collect_mode" to collectMode,
        )
    }

    fun started(readerState: String): Map<String, Any?> = mapOf("reader_state" to readerState)

    fun stopped(reason: String, runningMs: Long, readerState: String): Map<String, Any?> = mapOf(
        "reason" to reason,
        "running_ms" to runningMs.coerceAtLeast(0),
        "reader_state" to readerState,
    )

    /**
     * Retrato periódico. [advReceived] e [scanStarts] contam desde o heartbeat
     * anterior: zero anúncios com o scan aberto = a busca não está enxergando nada.
     */
    fun heartbeat(
        phase: String,
        scannerStatus: String,
        readerState: String,
        nearbyCount: Int,
        ownFarmNearby: Int,
        advReceived: Long,
        scanStarts: Long,
        runningMs: Long,
    ): Map<String, Any?> = mapOf(
        "phase" to phase.lowercase(),
        "scanner_status" to scannerStatus.lowercase(),
        "reader_state" to readerState,
        "nearby_count" to nearbyCount,
        "own_farm_nearby" to ownFarmNearby,
        "adv_received" to advReceived.coerceAtLeast(0),
        "scan_starts" to scanStarts.coerceAtLeast(0),
        "running_ms" to runningMs.coerceAtLeast(0),
    )

    fun serviceRefused(step: String, error: Throwable): Map<String, Any?> = mapOf(
        "step" to step,
        "error_name" to error.javaClass.simpleName,
        "error_message" to ConnectionTelemetry.truncate(error.message ?: ""),
    )
}
