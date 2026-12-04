package com.uhflogger.analytics

/**
 * Eventos de PRODUTO (uso do app), com os mesmos nomes e propriedades do app de
 * campo (spacevis-mobile) e da plataforma web sempre que o conceito é o mesmo:
 * um funil de `login_success` ou um gráfico de `Screen Viewed` cobre as três
 * plataformas, separadas pela super property `platform`.
 *
 * Lógica pura, sem Android, para ser testada na JVM. O envio fica em
 * [Analytics]; a ligação com o ciclo de vida do app, em [AnalyticsBindings].
 * Catálogo: docs/analytics.md.
 */
object ProductTelemetry {

    /** Super property `platform`: `web` na plataforma, `mobile` no hand held. */
    const val PLATFORM = "antenna"

    // Mesmos nomes do hand held / web.
    const val EVENT_APP_OPENED     = "App Opened"
    const val EVENT_SCREEN_VIEWED  = "Screen Viewed"
    const val EVENT_LOGIN_SUCCESS  = "login_success"
    const val EVENT_LOGIN_FAILED   = "login_failed"
    const val EVENT_FARM_SWITCHED  = "Farm Switched"
    const val EVENT_APP_ERROR      = "App Error"

    // Próprios da antena.
    const val EVENT_CAPTURE_STARTED  = "Capture Started"
    const val EVENT_CAPTURE_FINISHED = "Capture Finished"
    const val EVENT_CAPTURE_UPLOADED = "Capture Uploaded"
    const val EVENT_SETTING_CHANGED  = "Setting Changed"

    /** A antena só entra por chave de ativação (conta-device), nunca por senha. */
    const val LOGIN_METHOD = "device_key"

    /** Por que a ativação falhou — mesmo vocabulário do `login_failed` do hand held. */
    object LoginFailure {
        const val INVALID_CREDENTIALS = "invalid_credentials"  // chave inválida/expirada (400/404)
        const val RATE_LIMITED        = "rate_limited"         // 429
        const val NETWORK             = "network"              // sem resposta do servidor
        const val SERVER_ERROR        = "server_error"         // 5xx, resposta sem token etc.
        const val NOT_CONFIGURED      = "not_configured"       // build sem URL do servidor
    }

    /** Como a captura terminou. */
    object FinishReason {
        const val USER        = "user"         // botão Parar
        const val SYSTEM      = "system"       // serviço destruído pelo Android (retoma no próximo start)
        const val AFTER_ERROR = "after_error"  // Parar depois de a conexão cair e não voltar
    }

    /** Fazenda trocada pelo seletor ou resolvida sozinha pela ativação. */
    object FarmSource {
        const val SELECTOR = "selector"
        const val AUTO     = "auto"
    }

    /**
     * Preferências que viram `Setting Changed`. Lista fechada de propósito: o
     * mesmo arquivo guarda estado interno (captura em andamento, último leitor,
     * tokens), que não é escolha de ninguém e só faria ruído.
     */
    val TRACKED_SETTINGS: Set<String> = setOf(
        "auto_save_tags",
        "auto_save_minutes",
        "location_mode",
        "antenna_type",
        "winnix_ant_count",
        "winnix_power_dbm",
        "winnix_working_ms",
        "winnix_inventory_mode",
        "royalray_ant_mask",
        "royalray_power_dbm",
        "royalray_mode",
        "filter_enabled",
        "filter_l1_enabled",
        "filter_l1_patterns",
        "filter_l2_enabled",
        "filter_l2_window_min",
        "filter_l2_sweep_min",
        // backend_prefs / smartbox: nomes prefixados em [settingName].
        "backend.enabled",
        "smartbox.auto_collect_enabled",
    )

    /** Nome do ajuste no evento: o arquivo de origem entra quando não é o do leitor. */
    fun settingName(prefsFile: String, key: String): String = when (prefsFile) {
        "backend_prefs" -> "backend.$key"
        "smartbox"      -> "smartbox.$key"
        else            -> key
    }

    fun isTrackedSetting(name: String): Boolean = name in TRACKED_SETTINGS

    /**
     * Nome estável da tela a partir da classe da Activity:
     * `SmartboxSearchActivity` → `smartbox-search`, `MainActivity` → `main`.
     * Nome de classe, não título: o título muda com o texto da tela, o nome não.
     */
    fun screenName(activityClassSimpleName: String): String {
        val base = activityClassSimpleName.removeSuffix("Activity").ifEmpty { activityClassSimpleName }
        return base
            .replace(Regex("([a-z0-9])([A-Z])"), "$1-$2")
            .replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1-$2")
            .lowercase()
    }

    fun screenViewed(screen: String, previous: String?): Map<String, Any?> = mapOf(
        "screen" to screen,
        "previous_screen" to previous,
    )

    fun appOpened(coldStart: Boolean): Map<String, Any?> = mapOf("cold_start" to coldStart)

    fun loginSuccess(): Map<String, Any?> = mapOf("method" to LOGIN_METHOD)

    fun loginFailed(reason: String): Map<String, Any?> = mapOf(
        "method" to LOGIN_METHOD,
        "reason" to reason,
    )

    /** Mesmo mapeamento de status do hand held (`loginFailureReason`). */
    fun loginFailureReason(status: Int?): String = when (status) {
        null, 0   -> LoginFailure.NETWORK
        400, 404  -> LoginFailure.INVALID_CREDENTIALS
        429       -> LoginFailure.RATE_LIMITED
        else      -> LoginFailure.SERVER_ERROR
    }

    /**
     * Super properties de contexto. Ids como String, igual ao hand held/web
     * (`current_farm_id` é texto lá), senão o mesmo filtro não casa nas três.
     */
    fun contextProperties(
        farmId: Int,
        farmName: String,
        deviceName: String,
        deviceAccount: String,
        activated: Boolean,
    ): Map<String, Any?> = mapOf(
        "current_farm_id" to if (farmId > 0) farmId.toString() else "",
        "current_farm_name" to if (farmId > 0) farmName else "",
        "device_mode" to "antenna",
        "device_name" to deviceName,
        "device_account" to deviceAccount,
        "activated" to activated,
    )

    /**
     * Perfil (Mixpanel People) do aparelho. A antena não tem operador: quem é
     * "usuário" é o APARELHO (distinct_id = reader_id), como o bastão
     * compartilhado do hand held.
     */
    fun peopleProfile(
        deviceName: String,
        deviceAccount: String,
        farms: List<Pair<Int, String>>,
        currentFarmName: String,
        appVersion: String,
    ): Map<String, Any?> = mapOf(
        "\$name" to deviceName.ifEmpty { null },
        "device_mode" to "antenna",
        "platform" to PLATFORM,
        "device_account" to deviceAccount.ifEmpty { null },
        "farms" to farms.map { it.second },
        "farms_count" to farms.size,
        "current_farm_name" to currentFarmName.ifEmpty { null },
        "app_version" to appVersion,
    )

    /**
     * Só troca DE uma fazenda PARA outra conta. A primeira fazenda do aparelho
     * (ativação) não é troca — mesma regra do hand held.
     */
    fun isFarmSwitch(previousFarmId: Int, currentFarmId: Int): Boolean =
        previousFarmId > 0 && currentFarmId > 0 && previousFarmId != currentFarmId

    fun farmSwitched(fromFarmId: Int, toFarmId: Int, toFarmName: String, source: String): Map<String, Any?> = mapOf(
        "from_farm_id" to fromFarmId.toString(),
        "to_farm_id" to toFarmId.toString(),
        "to_farm_name" to toFarmName,
        "source" to source,
    )

    fun settingChanged(setting: String, value: Any?): Map<String, Any?> = mapOf(
        "setting" to setting,
        "value" to when (value) {
            null -> null
            is Boolean, is Number -> value
            else -> ConnectionTelemetry.truncate(value.toString())
        },
    )

    fun captureStarted(
        transport: String,
        antennaType: String?,
        filterEnabled: Boolean,
        autoSaveTags: Int,
        autoSaveMinutes: Long,
        farmId: Int,
        backendEnabled: Boolean,
    ): Map<String, Any?> = mapOf(
        "transport" to transport,
        "antenna_type" to antennaType?.takeIf { it.isNotEmpty() },
        "filter_enabled" to filterEnabled,
        "auto_save_tags" to autoSaveTags,
        "auto_save_minutes" to autoSaveMinutes,
        "farm_id" to farmId.takeIf { it > 0 },
        "backend_enabled" to backendEnabled,
    )

    /** @param durationMs null quando a conexão nunca chegou a abrir nesta sessão. */
    fun captureFinished(
        reason: String,
        tagCount: Int,
        durationMs: Long?,
        transport: String?,
        antennaType: String?,
        fileSaved: Boolean,
    ): Map<String, Any?> = mapOf(
        "reason" to reason,
        "tag_count" to tagCount.coerceAtLeast(0),
        "duration_ms" to durationMs?.coerceAtLeast(0),
        "duration_min" to durationMs?.let { (it.coerceAtLeast(0) / 60_000L) },
        "transport" to transport,
        "antenna_type" to antennaType?.takeIf { it.isNotEmpty() },
        "file_saved" to fileSaved,
    )

    /** Uma captura (arquivo) terminou de subir e foi fechada no servidor. */
    fun captureUploaded(farmId: Int, readingLines: Int, lagMs: Long?): Map<String, Any?> = mapOf(
        "farm_id" to farmId,
        "reading_lines" to readingLines.coerceAtLeast(0),
        // Da última escrita no arquivo (fim da captura) até fechar no servidor:
        // quanto tempo o dado do campo demora para chegar à plataforma.
        "lag_ms" to lagMs?.coerceAtLeast(0),
    )

    /** Mesmo shape do `App Error` do hand held; `source` = `global` (handler do processo). */
    fun appError(errorName: String?, message: String?, fatal: Boolean, thread: String?): Map<String, Any?> = mapOf(
        "source" to "global",
        "fatal" to fatal,
        "error_name" to (errorName ?: "Throwable"),
        "message" to (ConnectionTelemetry.truncate(message) ?: "unknown"),
        "thread" to thread,
    )
}
