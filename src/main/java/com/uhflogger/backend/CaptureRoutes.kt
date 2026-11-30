package com.uhflogger.backend

/**
 * Endereços da captura de brincos no backend.
 *
 * A captura é do APARELHO (`/antenna/v1/device/captures`), não de uma fazenda:
 * o vagão que atende um grupo de fazendas lê brincos de todas na mesma volta, e
 * o servidor separa cada leitura pela fazenda do animal cadastrado naquele
 * instante (contrato em cattlevis-backend docs/antenna-device-capture-contract.md).
 * Payload, idempotência por `client_id` e lotes são os mesmos da rota antiga por
 * fazenda; uma captura aberta pela rota antiga continua pela nova sem duplicar.
 */
object CaptureRoutes {
    private const val BASE = "/api/antenna/v1/device/captures"

    /** Conta que não é de aparelho (pessoa, teste) precisa dizer as fazendas. */
    const val FARM_IDS_REQUIRED = "antennaFarmIdsRequired"

    fun open(baseUrl: String): String = "$baseUrl$BASE"

    fun batch(baseUrl: String, captureId: String): String = "$baseUrl$BASE/$captureId/readings/batch"

    fun close(baseUrl: String, captureId: String): String = "$baseUrl$BASE/$captureId/close"

    /** A abertura foi recusada só por faltar `farm_ids`: repetir com a fazenda do arquivo. */
    fun needsFarmIds(status: Int, i18n: String?): Boolean = status == 400 && i18n == FARM_IDS_REQUIRED
}
