package com.uhflogger.smartbox.master

import com.uhflogger.smartbox.domain.ConfigForm
import com.uhflogger.smartbox.domain.ConfigForms
import com.uhflogger.smartbox.domain.ConfigPayloadException
import com.uhflogger.smartbox.domain.Envio
import com.uhflogger.smartbox.domain.LoadedConfig
import com.uhflogger.smartbox.domain.TemplateForm

/** Estado da conferência de uma smartbox contra a master (pedido §4.2). */
enum class MasterState(val wire: String) {
    IGUAL("igual"),
    APLICANDO("aplicando"),
    APLICADA("aplicada"),
    RECUSADA("recusada"),
    NAO_FICOU("nao_ficou"),
    ERRO("erro"),
    FIRMWARE("firmware"),
    ;

    companion object {
        fun fromWire(v: String?): MasterState? = entries.firstOrNull { it.wire == v }
    }
}

/** Uma master por fazenda (D7), só no aparelho (D8). [form] já normalizado ([MasterRules.normalize]). */
data class MasterConfig(
    val farmId: Long,
    val form: ConfigForm,
    /** Serialização do salvar (§3.1 passo 2): diz se a PRÓPRIA master mudou. */
    val signature: String,
    /** Interruptor "Envio automático da configuração master". */
    val auto: Boolean,
    val updatedAt: Long,
)

/** Registro da conferência por smartbox (tabela config_master_box). */
data class MasterBoxRecord(
    val farmId: Long,
    val moduleId: String,
    val signature: String? = null,
    val state: MasterState? = null,
    /** `cfg` do anúncio quando foi conferida igual. */
    val cfgChecked: Int? = null,
    /** `cfg` do anúncio antes do SET_CONFIG (diagnóstico). */
    val cfgBefore: Int? = null,
    /** Instantes (ms) de cada SET_CONFIG automático enviado. */
    val applications: List<Long> = emptyList(),
    /** Falhas seguidas de conferência. */
    val errors: Int = 0,
    /** Não conferir antes disto (ms), em erro. */
    val next: Long? = null,
    /** Texto do firmware / motivo. */
    val text: String? = null,
    /** D6: "Não aplicar a master nesta smartbox". */
    val exception: Boolean = false,
    /** Último desfecho (ms). */
    val at: Long? = null,
)

/**
 * Regras puras da configuração master (pedido "Configuração master", §4–§5).
 * Reaproveita o formulário da tela Configurar ([ConfigForms]): validação,
 * resumo de mudanças (a comparação "igual" é o resumo vazio) e serialização.
 */
object MasterRules {
    /** D5: no máximo 2 envios automáticos por smartbox em 24 h. */
    const val MAX_AUTO_APPLIES = 2
    const val APPLY_WINDOW_MS = 24 * 60 * 60_000L
    const val ERROR_BASE_MS = 10 * 60_000L
    const val ERROR_MAX_MS = 2 * 60 * 60_000L

    const val TOO_BIG = "Configuração grande demais"

    /** A master é sempre Bluetooth, sem rede, senha, chave (D1). */
    fun normalize(form: ConfigForm): ConfigForm = form.copy(
        envio = Envio.BLUETOOTH,
        ssid = "",
        ssidEncoded = null,
        password = "",
        actCode = "",
        checks = form.checks + ("open_network" to false),
    )

    /** Primeira vez: padrões de fábrica com `envio = 1`. */
    fun factoryMaster(): ConfigForm = normalize(ConfigForms.factoryForm())

    /** Aplica um modelo salvo no editor: só leitor e Window; rede ignorada. */
    fun fromTemplate(tpl: TemplateForm): ConfigForm = normalize(ConfigForms.applyTemplate(tpl, null))

    private fun asLoaded(form: ConfigForm) = LoadedConfig(form, emptyList(), null, null)

    /** Mesmas regras e textos do §12.5 passo 1 (as de Wi-Fi não se aplicam: é Bluetooth). */
    fun validate(form: ConfigForm): String? {
        val f = normalize(form)
        return ConfigForms.validate(asLoaded(f), f)
    }

    /**
     * Assinatura: serialização com `envio=1`, sem extras e sem `farm_id`.
     * Lança [ConfigPayloadException] se passar de 1023 B (não deveria).
     */
    fun signature(form: ConfigForm): String {
        val f = normalize(form)
        return ConfigForms.serialize(asLoaded(f), f, null)
    }

    fun toJson(form: ConfigForm): String = ConfigForms.templateToJson(ConfigForms.templateFromForm(normalize(form)))

    fun fromJson(json: String): ConfigForm = fromTemplate(ConfigForms.parseTemplate(json))

    /** Resumo antiga → nova, no formato do §12.5 passo 2 (confirmação "Trocar a configuração master?"). */
    fun changes(old: ConfigForm, new: ConfigForm): ConfigForms.ChangeSummary =
        ConfigForms.summarizeChanges(normalize(old), normalize(new))

    /**
     * Comparar (§5.3): parse do GET_CONFIG (farm_id/farm_src já ficam de fora),
     * só os campos da master, pela regra do resumo de mudanças. Extras não entram.
     * Lista vazia = igual.
     */
    fun compare(master: ConfigForm, box: LoadedConfig): ConfigForms.ChangeSummary =
        ConfigForms.summarizeChanges(box.form, normalize(master))

    /** Envios automáticos ainda dentro das 24 h. */
    fun recentApplications(rec: MasterBoxRecord?, now: Long): List<Long> =
        rec?.applications.orEmpty().filter { now - it < APPLY_WINDOW_MS }

    fun limitReached(rec: MasterBoxRecord?, now: Long): Boolean = recentApplications(rec, now).size >= MAX_AUTO_APPLIES

    /**
     * `precisaConferir` (§5.1). O limite de D5 NÃO entra aqui: barra só o envio.
     * [advCfg] = contador `cfg` do anúncio (só igualdade: dá a volta em 65535).
     */
    fun needsCheck(master: MasterConfig?, rec: MasterBoxRecord?, advCfg: Int, now: Long): Boolean {
        if (master == null || !master.auto) return false
        if (rec?.exception == true) return false
        if (rec == null || rec.signature != master.signature) return true
        return when (rec.state) {
            null -> true
            MasterState.IGUAL -> advCfg != rec.cfgChecked
            MasterState.APLICANDO, MasterState.APLICADA -> true
            MasterState.ERRO -> now >= (rec.next ?: 0L)
            MasterState.RECUSADA, MasterState.NAO_FICOU, MasterState.FIRMWARE -> false
        }
    }

    /** O que fazer depois do GET_CONFIG (§5.3 passos 4 e 5). */
    sealed class Decision {
        object Equal : Decision()
        /** 2 envios em 24 h: `nao_ficou`, sem SET_CONFIG. */
        data class LimitReached(val fields: List<String>) : Decision()
        /** Não passou na validação ou grande demais: `recusada` com o texto. */
        data class Invalid(val text: String) : Decision()
        data class Send(val payload: String, val fields: List<String>) : Decision()
    }

    fun decide(master: ConfigForm, box: LoadedConfig, rec: MasterBoxRecord?, now: Long): Decision {
        val diff = compare(master, box)
        if (diff.lines.isEmpty()) return Decision.Equal
        if (limitReached(rec, now)) return Decision.LimitReached(diff.fields)
        val form = normalize(master)
        // Validação com a base desta smartbox (mesmas regras do §12.5 passo 1).
        ConfigForms.validate(box, form)?.let { return Decision.Invalid(it) }
        return try {
            Decision.Send(sendPayload(form, box), diff.fields)
        } catch (e: ConfigPayloadException) {
            Decision.Invalid(if (e.message?.contains("grande demais") == true) TOO_BIG else e.message ?: TOO_BIG)
        }
    }

    /**
     * Formulário de envio: campos da master, `envio=1`, sem rede/senha/chave e
     * SEM `farm_id` (D4). Os extras do GET_CONFIG DESTA smartbox voltam iguais.
     */
    fun sendPayload(master: ConfigForm, box: LoadedConfig): String =
        ConfigForms.serialize(box, normalize(master), null)

    /** `proxima` depois de [errors] falhas seguidas: 10 min × 2^(erros−1), até 2 h. */
    fun errorNext(errors: Int, now: Long): Long {
        val shift = (errors - 1).coerceIn(0, 10)
        return now + minOf(ERROR_BASE_MS shl shift, ERROR_MAX_MS)
    }

    // ── Transições do registro (tudo vai para o banco) ──────────────────────

    private fun base(rec: MasterBoxRecord?, farmId: Long, moduleId: String, master: MasterConfig) =
        (rec ?: MasterBoxRecord(farmId, moduleId)).let {
            // Master nova: recusada/nao_ficou/firmware da antiga não valem mais; as aplicações (D5) sim.
            if (it.signature != master.signature) it.copy(signature = master.signature, state = null, text = null, errors = 0, next = null) else it
        }

    fun equal(rec: MasterBoxRecord?, farmId: Long, moduleId: String, master: MasterConfig, advCfg: Int, now: Long) =
        base(rec, farmId, moduleId, master).copy(state = MasterState.IGUAL, cfgChecked = advCfg, errors = 0, next = null, text = null, at = now)

    /** Gravado ANTES do SET_CONFIG: se o app morrer, sabe que pode ter recebido. */
    fun applying(rec: MasterBoxRecord?, farmId: Long, moduleId: String, master: MasterConfig, advCfg: Int, now: Long) =
        base(rec, farmId, moduleId, master).let {
            it.copy(
                state = MasterState.APLICANDO, cfgBefore = advCfg,
                applications = recentApplications(it, now) + now, errors = 0, next = null, text = null, at = now,
            )
        }

    fun withState(rec: MasterBoxRecord?, farmId: Long, moduleId: String, master: MasterConfig, state: MasterState, text: String?, now: Long) =
        base(rec, farmId, moduleId, master).copy(state = state, text = text, errors = 0, next = null, at = now)

    fun error(rec: MasterBoxRecord?, farmId: Long, moduleId: String, master: MasterConfig, reason: String, now: Long): MasterBoxRecord {
        val b = base(rec, farmId, moduleId, master)
        val errors = b.errors + 1
        return b.copy(state = MasterState.ERRO, errors = errors, next = errorNext(errors, now), text = reason, at = now)
    }

    /** Depois de um salvar manual na tela Configurar (§3.2): limpa a conferência, mantém exceção e aplicações. */
    fun clearCheck(rec: MasterBoxRecord): MasterBoxRecord = rec.copy(signature = null, state = null, cfgChecked = null)

    /** "Tentar de novo": zera tentativas e falhas. */
    fun retry(rec: MasterBoxRecord): MasterBoxRecord =
        rec.copy(signature = null, state = null, cfgChecked = null, applications = emptyList(), errors = 0, next = null, text = null)

    // ── Textos (§3.1 "Situação por smartbox") ──────────────────────────────

    /** [sendingNow] = a coleta está enviando a master nesta smartbox agora. */
    fun statusText(rec: MasterBoxRecord?, master: MasterConfig?, now: Long, sendingNow: Boolean = false): String {
        if (rec?.exception == true) return "Exceção: não recebe a master"
        if (rec == null || master == null || rec.signature != master.signature || rec.state == null) return "Ainda não conferida"
        return when (rec.state) {
            MasterState.IGUAL -> "Igual à master"
            MasterState.APLICANDO -> if (sendingNow) "Enviando a master…" else "Pode ter recebido: confere na próxima passada"
            MasterState.APLICADA -> "Master enviada: confere na próxima passada"
            MasterState.RECUSADA -> "A smartbox recusou: ${rec.text.orEmpty()}"
            MasterState.NAO_FICOU -> "Recebeu a master 2× e voltou diferente. Pode ser outro celular com outra master. Não vai tentar de novo sozinho."
            MasterState.ERRO -> {
                val min = (((rec.next ?: now) - now + 59_999) / 60_000).coerceAtLeast(0)
                "Não deu para conferir: ${rec.text.orEmpty()}. Tenta de novo em $min min."
            }
            MasterState.FIRMWARE -> "Firmware sem suporte a configuração por Bluetooth: atualize."
        }
    }

    /** "Tentar de novo" aparece em recusada, nao_ficou e erro. */
    fun canRetry(rec: MasterBoxRecord?): Boolean =
        rec?.state == MasterState.RECUSADA || rec?.state == MasterState.NAO_FICOU || rec?.state == MasterState.ERRO

    /** Linha do cabeçalho da tela Configurar: "Master: igual" / "diferente (N campos)" / "exceção". null = sem master. */
    fun headerLine(master: MasterConfig?, rec: MasterBoxRecord?, box: LoadedConfig): String? {
        if (master == null) return null
        if (rec?.exception == true) return "Master: exceção"
        val n = compare(master.form, box).lines.size
        return if (n == 0) "Master: igual" else "Master: diferente ($n ${if (n == 1) "campo" else "campos"})"
    }

    /** "(N campos: Potência, Intervalo entre varreduras)". */
    fun fieldsText(fields: List<String>): String =
        "${fields.size} ${if (fields.size == 1) "campo" else "campos"}: ${fields.joinToString(", ")}"
}
