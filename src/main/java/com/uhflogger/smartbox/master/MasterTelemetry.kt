package com.uhflogger.smartbox.master

/**
 * Telemetria da configuração master: um evento por desfecho, com o moduleId,
 * o desfecho e SÓ os nomes dos campos que mudaram. Nunca valores nem o
 * formulário inteiro (pedido §8).
 */
object MasterTelemetry {
    const val EVENT = "Smartbox Master Result"
    const val EVENT_SAVED = "Smartbox Master Saved"
    const val EVENT_AUTO = "Smartbox Master Auto Toggled"

    fun props(moduleId: String, r: MasterSync.Result): Map<String, Any?> = mapOf(
        "module_id" to moduleId,
        "outcome" to r.outcome.wire,
        "changed_count" to r.fields.size,
        "changed_fields" to r.fields.joinToString(",").takeIf { it.isNotEmpty() },
        "store_error" to (r.storeError != null),
    )

    fun saved(farmId: Long, fields: List<String>, first: Boolean): Map<String, Any?> = mapOf(
        "farm_id" to farmId,
        "first" to first,
        "changed_fields" to fields.joinToString(",").takeIf { it.isNotEmpty() },
    )

    fun auto(farmId: Long, on: Boolean): Map<String, Any?> = mapOf("farm_id" to farmId, "on" to on)
}
