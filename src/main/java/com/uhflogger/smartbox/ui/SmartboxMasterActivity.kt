package com.uhflogger.smartbox.ui

import android.os.Bundle
import android.view.MenuItem
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.uhflogger.R
import com.uhflogger.analytics.Analytics
import com.uhflogger.backend.BackendSettings
import com.uhflogger.smartbox.ConfigTemplates
import com.uhflogger.smartbox.ble.SmartboxScanner
import com.uhflogger.smartbox.ble.displayName
import com.uhflogger.smartbox.collect.SmartboxCollector
import com.uhflogger.smartbox.data.SmartboxDatabase
import com.uhflogger.smartbox.domain.ConfigForm
import com.uhflogger.smartbox.domain.ConfigForms
import com.uhflogger.smartbox.domain.Envio
import com.uhflogger.smartbox.domain.FarmLabel
import com.uhflogger.smartbox.domain.TemplateParseException
import com.uhflogger.smartbox.master.MasterBoxRecord
import com.uhflogger.smartbox.master.MasterRules
import com.uhflogger.smartbox.master.MasterSnapshot
import com.uhflogger.smartbox.master.MasterTelemetry
import com.uhflogger.smartbox.master.RoomMasterStore
import com.uhflogger.ui.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tela de técnico "Configuração master" (pedido §3.1). Edita a master da
 * fazenda selecionada, sem conectar em nenhuma smartbox (não pausa a coleta).
 * Quem envia é a coleta automática, com o interruptor ligado.
 */
class SmartboxMasterActivity : AppCompatActivity() {

    private val kit by lazy { FormKit(this) }
    private val readerWindow by lazy { ReaderWindowFields(kit, { form }, { form = it }, { refreshSave() }) }

    private var farmId = 0L
    private var form: ConfigForm = MasterRules.factoryMaster()
    private var snap: MasterSnapshot = MasterSnapshot.EMPTY
    private var registered: List<String> = emptyList()
    private var notice: Pair<String, Boolean>? = null
    private var lastPhase: SmartboxCollector.Phase? = null

    private lateinit var top: LinearLayout
    private lateinit var formBox: LinearLayout
    private lateinit var autoBox: LinearLayout
    private lateinit var listBox: LinearLayout
    private var saveButton: android.widget.Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Configuração master"
        val scroll = ScrollView(this).apply { setBackgroundColor(Brand.color(this@SmartboxMasterActivity, R.color.sv_background)) }
        val root = kit.vertical().apply {
            val pad = kit.dp(16)
            setPadding(pad, pad, pad, pad)
        }
        top = kit.vertical()
        formBox = kit.vertical()
        autoBox = kit.vertical()
        listBox = kit.vertical()
        root.addView(top); root.addView(formBox); root.addView(autoBox); root.addView(listBox)
        scroll.addView(root)
        setContentView(Brand.withTopBar(this, scroll))

        farmId = BackendSettings.getFarmId(this).toLong()
        if (farmId <= 0) {
            top.addView(kit.card("Selecione a fazenda do aparelho para montar a configuração master.", error = true))
            return
        }
        lifecycleScope.launch {
            reload()
            // Primeira vez: padrões de fábrica e envio = 1.
            form = snap.master(farmId)?.form ?: MasterRules.factoryMaster()
            renderTop(); buildForm(); renderAuto(); renderList()
        }
        // A lista acompanha a coleta ("Enviando a master…", desfechos novos).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SmartboxCollector.state.collect { s ->
                    if (s.phase != lastPhase) {
                        lastPhase = s.phase
                        if (::listBox.isInitialized && farmId > 0) { reload(); renderList() }
                    }
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    private suspend fun reload() {
        val farm = farmId
        val (s, r) = withContext(Dispatchers.IO) {
            val s = try { RoomMasterStore.get(applicationContext).snapshot() } catch (_: Exception) { snap }
            val r = try { SmartboxDatabase.get(applicationContext).dao().modulesRegisteredIn(farm) } catch (_: Exception) { emptyList() }
            s to r
        }
        snap = s
        registered = r
    }

    // ── Cabeçalho ───────────────────────────────────────────────────────────

    private fun renderTop() {
        top.removeAllViews()
        top.addView(kit.text(FarmLabel.of(farmId, BackendSettings.getFarms(this)).title, 18f, kit.ink, bold = true))
        top.addView(kit.text(
            if (snap.master(farmId) == null) "Esta fazenda ainda não tem configuração master." else "Configuração master desta fazenda (só neste aparelho).",
            13f, kit.muted,
        ))
        notice?.let { (m, err) -> top.addView(kit.card(m, err)) }
    }

    // ── Editor ──────────────────────────────────────────────────────────────

    private fun buildForm() {
        formBox.removeAllViews()
        kit.suppress = true

        // Atalhos do §12.4: só preenchem o formulário.
        formBox.addView(kit.section("COMEÇAR DE UM MODELO"))
        formBox.addView(kit.button("Padrão de fábrica") {
            form = MasterRules.normalize(ConfigForms.applyFactoryDefaults(form))
            notice = "Padrão de fábrica aplicado. Confira os campos e toque em Salvar master." to false
            renderTop(); buildForm()
        })
        ConfigTemplates.list(this).forEach { tpl ->
            formBox.addView(kit.button("Aplicar ${tpl.name}") { applyTemplate(tpl) })
        }

        // Envio: fixo em Bluetooth (D1). Os campos de rede não aparecem.
        formBox.addView(kit.section("ENVIO DAS LEITURAS"))
        formBox.addView(RadioButton(this).apply {
            text = "Bluetooth: aparelho coletor"
            isChecked = true
            isEnabled = false
        })
        formBox.addView(kit.text("A configuração master é sempre Bluetooth: em Wi-Fi a smartbox para de falar com o celular.", 13f, kit.muted))

        readerWindow.addTo(formBox)

        saveButton = kit.button("Salvar master", kind = Brand.ButtonKind.PRIMARY) { onSave() }
        formBox.addView(saveButton)
        kit.suppress = false
        readerWindow.refresh()
        refreshSave()
    }

    private fun refreshSave() {
        readerWindow.refresh()
        val current = snap.master(farmId) ?: return
        val n = MasterRules.changes(current.form, form).lines.size
        saveButton?.text = if (n == 0) "Salvar master" else "Salvar master ($n ${if (n == 1) "alteração" else "alterações"})"
    }

    private fun applyTemplate(tpl: ConfigTemplates.Stored) {
        try {
            val (t, _) = ConfigTemplates.load(this, tpl)
            form = MasterRules.fromTemplate(t)
            notice = (if (t.envio == Envio.WIFI) "Modelo ${tpl.name} aplicado (a parte de rede foi ignorada: a master é Bluetooth)."
            else "Modelo ${tpl.name} aplicado.") to false
            renderTop(); buildForm()
        } catch (_: TemplateParseException) {
            alert("Modelo estragado", "Não deu para ler este modelo. Apague e salve de novo.")
        }
    }

    // ── Salvar master ───────────────────────────────────────────────────────

    private fun onSave() {
        MasterRules.validate(form)?.let { alert("Corrija antes de salvar", it); return }
        val signature = try {
            MasterRules.signature(form)
        } catch (e: Exception) {
            alert("Corrija antes de salvar", e.message ?: "Configuração inválida.")
            return
        }
        val current = snap.master(farmId)
        if (current == null) { save(signature, emptyList(), first = true); return }
        val changes = MasterRules.changes(current.form, form)
        if (changes.lines.isEmpty() || current.signature == signature) { alert("Configuração master", "Nada mudou."); return }
        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Trocar a configuração master?")
            .setMessage(changes.lines.joinToString("\n"))
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Trocar") { _, _ -> save(signature, changes.fields, first = false) }
            .show()
    }

    private fun save(signature: String, fields: List<String>, first: Boolean) {
        val json = MasterRules.toJson(form)
        val farm = farmId
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    RoomMasterStore.get(applicationContext).saveMaster(farm, json, signature, System.currentTimeMillis())
                    null
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            reload()
            notice = if (ok != null) {
                "Não salvou a configuração master: $ok" to true
            } else {
                Analytics.track(MasterTelemetry.EVENT_SAVED, MasterTelemetry.saved(farm, fields, first))
                val auto = snap.master(farm)?.auto == true
                ("Configuração master salva" + if (auto) "\nAs smartboxes desta fazenda vão receber a configuração nova quando a coleta automática passar por elas." else "") to false
            }
            renderTop(); refreshSave(); renderAuto(); renderList()
        }
    }

    // ── Envio automático ────────────────────────────────────────────────────

    private fun renderAuto() {
        autoBox.removeAllViews()
        autoBox.addView(kit.section("ENVIO AUTOMÁTICO"))
        val master = snap.master(farmId)
        val collectOn = SmartboxCollector.isEnabled(this)
        val switch = SwitchCompat(this).apply {
            text = "Envio automático da configuração master"
            isChecked = master?.auto == true
            isEnabled = master != null && collectOn
            setPadding(0, kit.dp(8), 0, kit.dp(8))
        }
        switch.setOnCheckedChangeListener { v, on ->
            if (on) {
                AlertDialog.Builder(this, Brand.DIALOG_THEME)
                    .setTitle("Ligar o envio automático?")
                    .setMessage(
                        "Toda smartbox desta fazenda que a coleta automática encontrar com a configuração diferente da " +
                            "master vai receber a master e reiniciar. Cada reinício perde as leituras da varredura em " +
                            "andamento (até o tempo de varredura configurado; 10 min no padrão).",
                    )
                    .setNegativeButton("Cancelar") { _, _ -> v.isChecked = false }
                    .setOnCancelListener { v.isChecked = false }
                    .setPositiveButton("Ligar") { _, _ -> setAuto(true) }
                    .show()
            } else {
                setAuto(false)
            }
        }
        autoBox.addView(switch)
        when {
            master == null -> autoBox.addView(kit.text("Salve uma configuração master primeiro.", 13f, kit.muted))
            !collectOn -> autoBox.addView(kit.text("Ligue a coleta automática para a master ser enviada sozinha.", 13f, kit.muted))
        }
        autoBox.addView(kit.text("Se outro aparelho também envia master nesta fazenda, use a mesma configuração nos dois.", 13f, kit.muted))
    }

    private fun setAuto(on: Boolean) {
        val farm = farmId
        lifecycleScope.launch {
            if (write { it.setAuto(farm, on) }) Analytics.track(MasterTelemetry.EVENT_AUTO, MasterTelemetry.auto(farm, on))
            reload()
            renderAuto(); renderList()
        }
    }

    // ── Situação por smartbox ───────────────────────────────────────────────

    private fun renderList() {
        listBox.removeAllViews()
        listBox.addView(kit.section("SITUAÇÃO POR SMARTBOX"))
        val master = snap.master(farmId)
        val records = snap.boxesOf(farmId).associateBy { it.moduleId }
        val nearby = SmartboxScanner.nearby.value.values.filter { it.adv.farmId == farmId }.map { it.adv.moduleId }
        val modules = (records.keys + registered + nearby).toSortedSet()
        if (modules.isEmpty()) {
            listBox.addView(kit.text("Nenhuma smartbox desta fazenda conhecida neste aparelho ainda.", 13f, kit.muted))
            return
        }
        val now = System.currentTimeMillis()
        val collector = SmartboxCollector.state.value
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))
        for (moduleId in modules) {
            val rec = records[moduleId]
            val sendingNow = collector.phase == SmartboxCollector.Phase.SENDING_MASTER && collector.moduleId == moduleId
            listBox.addView(kit.text(displayName(moduleId), 15f, kit.ink, bold = true).apply { setPadding(0, kit.dp(12), 0, 0) })
            rec?.at?.let { listBox.addView(kit.text("Conferida em ${fmt.format(Date(it))}", 12f, kit.muted)) }
            listBox.addView(kit.text(MasterRules.statusText(rec, master, now, sendingNow), 14f, kit.ink))
            val retry = if (MasterRules.canRetry(rec) && rec?.signature == master?.signature) {
                kit.button("Tentar de novo") { updateRecord(moduleId) { cur -> cur?.let(MasterRules::retry) ?: MasterBoxRecord(farmId, moduleId) } }
            } else null
            val exc = rec?.exception == true
            val exception = kit.button(if (exc) "Tirar exceção" else "Exceção") {
                updateRecord(moduleId) { cur -> (cur ?: MasterBoxRecord(farmId, moduleId)).copy(exception = !exc) }
            }
            listBox.addView(if (retry != null) kit.row(retry to 1f, exception to 1f) else exception)
        }
    }

    /** Muda só os campos desta ação, sobre o registro ATUAL do banco (a coleta pode ter gravado depois da tela ler). */
    private fun updateRecord(moduleId: String, transform: (MasterBoxRecord?) -> MasterBoxRecord) {
        val farm = farmId
        lifecycleScope.launch {
            write { it.updateBox(farm, moduleId, transform) }
            reload()
            renderList()
        }
    }

    private fun alert(title: String, msg: String) {
        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()
    }

    /** Grava no banco da master; erro vira aviso na tela (nunca some calado). */
    private suspend fun write(block: (RoomMasterStore) -> Unit): Boolean {
        val err = withContext(Dispatchers.IO) {
            try {
                block(RoomMasterStore.get(applicationContext))
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
        }
        if (err != null) {
            notice = "Não gravou: $err" to true
            renderTop()
        }
        return err == null
    }
}
