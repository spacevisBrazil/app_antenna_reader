package com.uhflogger

import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.uhflogger.ui.Brand

class SettingsActivity : AppCompatActivity() {

    // Tokens SpaceVis (res/values/colors.xml). Lazy: o Context só existe
    // depois do attach, não na construção da Activity.
    private val BG     by lazy { Brand.color(this, R.color.sv_background) }
    private val CARD   by lazy { Brand.color(this, R.color.sv_card) }
    private val TEXT   by lazy { Brand.color(this, R.color.sv_foreground) }
    private val MUTED  by lazy { Brand.color(this, R.color.sv_muted_foreground) }
    private val LABEL  by lazy { Brand.color(this, R.color.sv_muted_foreground) }

    private lateinit var root: LinearLayout
    private lateinit var winnixSection: LinearLayout
    private lateinit var royalraySection: LinearLayout
    private lateinit var filterContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Configurações"

        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(BG)
        }
        scroll.addView(root)
        setContentView(Brand.withTopBar(this, scroll))

        // --- AUTO-SAVE --------------------------------------------------
        buildSectionLabel(root, "AUTO-SAVE")
        buildRow(root, "Por quantidade de tags",
            "A cada ${SettingsManager.getAutoSaveTags(this)} tags",
            ROW_TAGS) {
            showNumberDialog("Auto-save por quantidade",
                "Entre 1.000 e 100.000 tags",
                SettingsManager.getAutoSaveTags(this).toString(),
                1_000, 100_000) { v ->
                SettingsManager.setAutoSaveTags(this, v)
                updateRowValue(root, ROW_TAGS, "A cada $v tags")
                toast("Salvo")
            }
        }
        buildRow(root, "Por tempo",
            "A cada ${SettingsManager.getAutoSaveMinutes(this)} min",
            ROW_MINUTES) {
            showNumberDialog("Auto-save por tempo",
                "Entre 1 e 1440 minutos (1440 = 24h)",
                SettingsManager.getAutoSaveMinutes(this).toString(),
                1, 1440) { v ->
                SettingsManager.setAutoSaveMinutes(this, v)
                updateRowValue(root, ROW_MINUTES, "A cada $v min")
                toast("Salvo")
            }
        }

        // --- LOCALIZAÇÃO ------------------------------------------------
        root.addView(spacer(16))
        buildSectionLabel(root, "LOCALIZAÇÃO")
        val locLabel = if (SettingsManager.getLocationMode(this) == SettingsManager.LOCATION_MODE_GNSS)
            "Somente GNSS" else "GNSS + Rede"
        buildRow(root, "Modo de localização", locLabel, ROW_LOCATION) {
            showLocationDialog(root)
        }

        // --- ANTENA -----------------------------------------------------
        root.addView(spacer(16))
        buildSectionLabel(root, "ANTENA")

        val currentType  = SettingsManager.getAntennaType(this)
        val antennaLabel = SettingsManager.antennaTypeLabel(currentType)
        buildRow(root, "Tipo de antena", antennaLabel, ROW_ANTENNA_TYPE) {
            showAntennaTypeDialog(root)
        }

        // Seção Winnix — visível apenas quando Winnix estiver selecionado
        winnixSection = buildWinnixSection()
        root.addView(winnixSection)
        // Seção RoyalRay — idem
        royalraySection = buildRoyalraySection()
        root.addView(royalraySection)
        updateAntennaSections(currentType)

        // --- FILTRO -------------------------------------------------------
        // Reduz o volume salvo/enviado antes mesmo dos dados chegarem no CSV
        // — por isso vem logo após a configuração de captura, antes do Drive
        // e do servidor SpaceVis (que só enxergam o CSV já filtrado).
        root.addView(spacer(16))
        buildSectionLabel(root, "FILTRO DE TAGS")
        filterContainer = buildFilterContainer()
        root.addView(filterContainer)

        // --- RESTAURAR --------------------------------------------------
        root.addView(spacer(24))
        // --- GOOGLE DRIVE SYNC -----------------------------------------
        root.addView(spacer(16))
        buildSectionLabel(root, "GOOGLE DRIVE SYNC")

        val driveAccount = com.uhflogger.drive.DriveHelper.getSignedInAccount(this)
        val driveStatus  = if (driveAccount != null) driveAccount.email ?: "Conectado" else "Não conectado"
        buildRow(root, "Conta Google", driveStatus, ROW_DRIVE_ACCOUNT) {
            startActivity(android.content.Intent(this,
                com.uhflogger.drive.GoogleSignInActivity::class.java))
        }

        // --- SERVIDOR SPACEVIS -----------------------------------------
        // Destino ADICIONAL ao Drive, não substituto: o aparelho pode enviar
        // pros dois, pra um só, ou pra nenhum.
        root.addView(spacer(16))
        buildSectionLabel(root, "SERVIDOR SPACEVIS")
        buildRow(root, "Envio ao servidor", backendStatusLabel(), ROW_BACKEND) {
            startActivity(android.content.Intent(this,
                com.uhflogger.backend.BackendSettingsActivity::class.java))
        }

        // --- SMARTBOX (técnico) ------------------------------------------
        // Fora do caminho do operador: a coleta da smartbox é automática.
        // Aqui ficam só as ferramentas de técnico (buscar, cadastrar).
        root.addView(spacer(16))
        buildSectionLabel(root, "SMARTBOX (TÉCNICO)")
        buildRow(root, "Buscar e cadastrar smartboxes",
            if (com.uhflogger.smartbox.ble.FieldKey.isConfigured) "Bebedouros por perto" else "Não configurada neste build",
            ROW_SMARTBOX) {
            startActivity(android.content.Intent(this,
                com.uhflogger.smartbox.ui.SmartboxSearchActivity::class.java))
        }
        // Master: uma configuração por fazenda que a coleta automática aplica nas smartboxes.
        buildRow(root, "Configuração master",
            if (com.uhflogger.smartbox.ble.FieldKey.isConfigured) "Configuração padrão das smartboxes" else "Não configurada neste build",
            ROW_SMARTBOX_MASTER) {
            startActivity(android.content.Intent(this,
                com.uhflogger.smartbox.ui.SmartboxMasterActivity::class.java))
        }
        // Ligada por padrão; desligar é coisa de suporte (o operador não decide).
        buildRow(root, "Coleta automática",
            if (com.uhflogger.smartbox.SmartboxPrefs.isAutoEnabled(this)) "Ligada" else "Desligada",
            ROW_SMARTBOX_AUTO) {
            val on = !com.uhflogger.smartbox.SmartboxPrefs.isAutoEnabled(this)
            com.uhflogger.smartbox.SmartboxPrefs.setAutoEnabled(this, on)
            updateRowValue(root, ROW_SMARTBOX_AUTO, if (on) "Ligada" else "Desligada")
            if (on) com.uhflogger.smartbox.collect.SmartboxCollectService.startIfEnabled(this)
            else com.uhflogger.smartbox.collect.SmartboxCollectService.stop(this)
            toast("Salvo")
        }

        buildRestoreButton(root)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    override fun onResume() {
        super.onResume()
        // Atualiza o status da conta Drive ao voltar da GoogleSignInActivity
        val account = com.uhflogger.drive.DriveHelper.getSignedInAccount(this)
        val status  = if (account != null) account.email ?: "Conectado" else "Não conectado"
        root.findViewById<android.widget.TextView>(ROW_DRIVE_ACCOUNT)?.text = status
        root.findViewById<android.widget.TextView>(ROW_BACKEND)?.text = backendStatusLabel()
    }

    private fun backendStatusLabel(): String = when {
        com.uhflogger.backend.BackendSettings.isEnabled(this) -> "Ativado"
        com.uhflogger.backend.BackendSettings.getAccessToken(this).isNotEmpty() -> "Desligado"
        else -> "Não configurado"
    }

    // ─── Seção Winnix ───

    private fun buildWinnixSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        section.addView(spacer(8))
        buildSectionLabel(section, "CONFIGURAÇÃO WINNIX")

        val antCount = SettingsManager.getWinnixAntCount(this)
        buildRow(section, "Número de antenas",
            "$antCount antena${if (antCount > 1) "s" else ""}",
            ROW_WINNIX_ANT_COUNT) {
            showWinnixAntCountDialog(section)
        }

        val power = SettingsManager.getWinnixPowerDbm(this)
        buildRow(section, "Potência",
            "$power dBm",
            ROW_WINNIX_POWER) {
            showNumberDialog("Potência Winnix",
                "Entre 5 e 33 dBm",
                SettingsManager.getWinnixPowerDbm(this).toString(),
                5, 33) { v ->
                SettingsManager.setWinnixPowerDbm(this, v)
                updateRowValue(section, ROW_WINNIX_POWER, "$v dBm")
                toast("Salvo")
            }
        }

        val workMs = SettingsManager.getWinnixWorkingMs(this)
        buildRow(section, "Tempo por antena",
            "${workMs}ms",
            ROW_WINNIX_WORKING) {
            showNumberDialog("Tempo por antena (ms)",
                "Entre 10 e 65535ms (padrão: 100ms)",
                SettingsManager.getWinnixWorkingMs(this).toString(),
                10, 65535) { v ->
                SettingsManager.setWinnixWorkingMs(this, v)
                updateRowValue(section, ROW_WINNIX_WORKING, "${v}ms")
                toast("Salvo")
            }
        }

        val invMode = SettingsManager.getWinnixInventoryMode(this)
        buildRow(section, "Modo de inventário",
            SettingsManager.winnixInventoryModeLabel(invMode),
            ROW_WINNIX_INV_MODE) {
            showWinnixInventoryModeDialog(section)
        }

        return section
    }

    private fun updateAntennaSections(type: String) {
        winnixSection.visibility = if (type == SettingsManager.ANTENNA_TYPE_WINNIX) View.VISIBLE else View.GONE
        royalraySection.visibility = if (type == SettingsManager.ANTENNA_TYPE_ROYALRAY) View.VISIBLE else View.GONE
    }

    // ─── Seção RoyalRay ───
    // Três parâmetros, mandados inteiros ao leitor a cada conexão (o ESP32 não
    // grava config de forma permanente). Mudança vale na próxima conexão.

    private fun buildRoyalraySection(): LinearLayout {
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        section.addView(spacer(8))
        buildSectionLabel(section, "CONFIGURAÇÃO ROYALRAY")

        buildRow(section, "Portas de antena",
            royalrayPortsLabel(SettingsManager.getRoyalrayAntMask(this)),
            ROW_ROYALRAY_PORTS) {
            showRoyalrayPortsDialog(section)
        }

        buildRow(section, "Potência",
            "${SettingsManager.getRoyalrayPowerDbm(this)} dBm",
            ROW_ROYALRAY_POWER) {
            showNumberDialog("Potência RoyalRay",
                "Entre ${SettingsManager.ROYALRAY_POWER_MIN_DBM} e ${SettingsManager.ROYALRAY_POWER_MAX_DBM} dBm " +
                    "(padrão: ${SettingsManager.DEFAULT_ROYALRAY_POWER_DBM} dBm)",
                SettingsManager.getRoyalrayPowerDbm(this).toString(),
                SettingsManager.ROYALRAY_POWER_MIN_DBM, SettingsManager.ROYALRAY_POWER_MAX_DBM) { v ->
                SettingsManager.setRoyalrayPowerDbm(this, v)
                updateRowValue(section, ROW_ROYALRAY_POWER, "$v dBm")
                toast("Salvo")
            }
        }

        buildRow(section, "Modo de leitura",
            SettingsManager.royalrayModeLabel(SettingsManager.getRoyalrayMode(this)),
            ROW_ROYALRAY_MODE) {
            showRoyalrayModeDialog(section)
        }
        return section
    }

    private fun royalrayPortsLabel(mask: Int): String =
        com.uhflogger.spacevis.SpacevisProtocol.portsLabel(mask)

    private fun dialogWrapper(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(CARD)
        val p = dp(20)
        setPadding(p, dp(8), p, dp(8))
    }

    private fun showRoyalrayPortsDialog(parent: LinearLayout) {
        val current = SettingsManager.getRoyalrayAntMask(this)
        // Escolha por porta, não por quantidade: a antena pode estar só na porta 2.
        val wrapper = dialogWrapper()
        val boxes = (1..4).map { port ->
            CheckBox(this).apply {
                text      = "Porta $port"
                setTextColor(TEXT)
                textSize  = 14f
                isChecked = current and (1 shl (port - 1)) != 0
            }.also { wrapper.addView(it) }
        }
        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Portas de antena (RoyalRay)")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val mask = boxes.withIndex().filter { it.value.isChecked }.fold(0) { acc, b -> acc or (1 shl b.index) }
                if (mask == 0) {
                    toast("Escolha pelo menos uma porta — nada foi alterado")
                    return@setPositiveButton
                }
                SettingsManager.setRoyalrayAntMask(this, mask)
                updateRowValue(parent, ROW_ROYALRAY_PORTS, royalrayPortsLabel(mask))
                toast("Salvo: ${royalrayPortsLabel(mask)}")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showRoyalrayModeDialog(parent: LinearLayout) {
        val current = SettingsManager.getRoyalrayMode(this)
        val wrapper = dialogWrapper()
        val radioGroup = RadioGroup(this)
        val rbAdaptive = RadioButton(this).apply {
            id        = 50
            text      = "Adaptativo — recomendado: vigia + rajada com tag nova, com proteção térmica"
            setTextColor(TEXT)
            textSize  = 13f
            isChecked = current == SettingsManager.ROYALRAY_MODE_ADAPTIVE
        }
        val rbContinuous = RadioButton(this).apply {
            id        = 51
            text      = "Contínuo — lê sem parar; esquenta bem mais o módulo"
            setTextColor(TEXT)
            textSize  = 13f
            isChecked = current == SettingsManager.ROYALRAY_MODE_CONTINUOUS
        }
        radioGroup.addView(rbAdaptive)
        radioGroup.addView(rbContinuous)
        wrapper.addView(radioGroup)
        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Modo de leitura (RoyalRay)")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val mode = if (radioGroup.checkedRadioButtonId == 51)
                    SettingsManager.ROYALRAY_MODE_CONTINUOUS else SettingsManager.ROYALRAY_MODE_ADAPTIVE
                SettingsManager.setRoyalrayMode(this, mode)
                updateRowValue(parent, ROW_ROYALRAY_MODE, SettingsManager.royalrayModeLabel(mode))
                toast("Salvo: ${SettingsManager.royalrayModeLabel(mode)}")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ─── Seção Filtro ───
    // Camadas 1 e 2 usam checkbox inline: marcar já revela o campo de
    // configuração no lugar, sem diálogo — o usuário pediu explicitamente
    // para eliminar o fluxo "clicar pra abrir diálogo, clicar de novo pra
    // configurar". Não existe UI para a Camada 3 (persistência SIGKILL-safe):
    // ela é automática sempre que a Camada 2 está ativa, ver TagFilterEngine —
    // não há cenário em que o usuário queira consolidar em memória e aceitar
    // perder esse progresso num crash de propósito.

    private fun buildFilterContainer(): LinearLayout {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(spacer(8))

        val filterEnabled = SettingsManager.isFilterEnabled(this)
        val configLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility  = if (filterEnabled) View.VISIBLE else View.GONE
        }

        buildCheckboxRow(container, "Filtro ativo", filterEnabled) { checked ->
            SettingsManager.setFilterEnabled(this, checked)
            configLayout.visibility = if (checked) View.VISIBLE else View.GONE
        }

        container.addView(configLayout)
        configLayout.addView(spacer(4))

        // Camada 1 — família de EPC
        val l1Enabled = SettingsManager.isFilterL1Enabled(this)
        val l1Field = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility  = if (l1Enabled) View.VISIBLE else View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        buildCheckboxRow(configLayout, "Camada 1 — Família de EPC", l1Enabled) { checked ->
            SettingsManager.setFilterL1Enabled(this, checked)
            l1Field.visibility = if (checked) View.VISIBLE else View.GONE
        }
        configLayout.addView(l1Field)
        buildInlineTextField(
            l1Field,
            "Padrões de EPC — Ex.: 0000100000000XXX,0076000000004XXX ('X' = qualquer dígito). Vazio = aceita tudo.",
            SettingsManager.getFilterL1Patterns(this)
        ) { v -> SettingsManager.setFilterL1Patterns(this, v); toast("Salvo") }

        configLayout.addView(spacer(4))

        // Camada 2 — consolidação por melhor RSSI dentro de uma janela
        val l2Enabled = SettingsManager.isFilterL2Enabled(this)
        val l2Field = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility  = if (l2Enabled) View.VISIBLE else View.GONE
        }
        buildCheckboxRow(configLayout, "Camada 2 — Consolidação por EPC (melhor RSSI)", l2Enabled) { checked ->
            SettingsManager.setFilterL2Enabled(this, checked)
            l2Field.visibility = if (checked) View.VISIBLE else View.GONE
        }
        configLayout.addView(l2Field)
        buildInlineNumberField(
            l2Field, "Janela de consolidação (min)",
            getCurrent = { SettingsManager.getFilterL2WindowMin(this) },
            min = 1, max = 1440,
            validate = { v ->
                val sweep = SettingsManager.getFilterL2SweepMin(this)
                if (v <= sweep) "A janela deve ser maior que o sweep ($sweep min)" else null
            }
        ) { v -> SettingsManager.setFilterL2WindowMin(this, v) }
        buildInlineNumberField(
            l2Field, "Intervalo de sweep (min)",
            getCurrent = { SettingsManager.getFilterL2SweepMin(this) },
            min = 1, max = 1440,
            validate = { v ->
                val window = SettingsManager.getFilterL2WindowMin(this)
                if (v >= window) "O sweep deve ser menor que a janela ($window min)" else null
            }
        ) { v -> SettingsManager.setFilterL2SweepMin(this, v) }

        return container
    }

    // ─── Diálogos ───

    private fun showAntennaTypeDialog(parent: LinearLayout) {
        val current = SettingsManager.getAntennaType(this)

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(20)
            setPadding(p, dp(8), p, dp(8))
        }

        val radioGroup = RadioGroup(this)
        val rbJietong = RadioButton(this).apply {
            text      = "Jietong"
            id        = 20
            setTextColor(TEXT)
            textSize  = 14f
            isChecked = current == SettingsManager.ANTENNA_TYPE_JIETONG
        }
        val rbWinnix = RadioButton(this).apply {
            text      = "Winnix HYM750E"
            id        = 21
            setTextColor(TEXT)
            textSize  = 14f
            isChecked = current == SettingsManager.ANTENNA_TYPE_WINNIX
        }
        val rbRoyalray = RadioButton(this).apply {
            text      = SettingsManager.antennaTypeLabel(SettingsManager.ANTENNA_TYPE_ROYALRAY)
            id        = 22
            setTextColor(TEXT)
            textSize  = 14f
            isChecked = current == SettingsManager.ANTENNA_TYPE_ROYALRAY
        }
        radioGroup.addView(rbJietong)
        radioGroup.addView(rbWinnix)
        radioGroup.addView(rbRoyalray)
        wrapper.addView(radioGroup)

        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Tipo de antena")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val type = when (radioGroup.checkedRadioButtonId) {
                    21   -> SettingsManager.ANTENNA_TYPE_WINNIX
                    22   -> SettingsManager.ANTENNA_TYPE_ROYALRAY
                    else -> SettingsManager.ANTENNA_TYPE_JIETONG
                }
                SettingsManager.setAntennaType(this, type)
                val label = SettingsManager.antennaTypeLabel(type)
                updateRowValue(parent, ROW_ANTENNA_TYPE, label)
                updateAntennaSections(type)
                toast("Salvo: $label")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showWinnixInventoryModeDialog(parent: LinearLayout) {
        val current = SettingsManager.getWinnixInventoryMode(this)

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(20)
            setPadding(p, dp(8), p, dp(8))
        }

        data class ModeOption(val id: Int, val mode: Int, val label: String, val desc: String)
        val options = listOf(
            ModeOption(40, SettingsManager.WINNIX_INV_MODE_MULTITAG,
                "Multi-tag", "Alta precisão para grande quantidade de tags"),
            ModeOption(41, SettingsManager.WINNIX_INV_MODE_FAST,
                "Fast read", "Máxima velocidade de leitura — ideal para tags em movimento"),
            ModeOption(42, SettingsManager.WINNIX_INV_MODE_ADAPTIVE,
                "Adaptive", "Modo adaptativo — recomendado para a maioria dos cenários")
        )

        val radioGroup = RadioGroup(this)
        for (opt in options) {
            val rb = RadioButton(this).apply {
                id        = opt.id
                text      = "${opt.label} — ${opt.desc}"
                setTextColor(TEXT)
                textSize  = 13f
                isChecked = current == opt.mode
            }
            radioGroup.addView(rb)
        }
        wrapper.addView(radioGroup)

        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Modo de inventário (Winnix)")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val selected = options.firstOrNull { it.id == radioGroup.checkedRadioButtonId }
                    ?: options[1] // default Fast read
                SettingsManager.setWinnixInventoryMode(this, selected.mode)
                updateRowValue(parent, ROW_WINNIX_INV_MODE, selected.label)
                toast("Salvo: ${selected.label}")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showWinnixAntCountDialog(parent: LinearLayout) {
        val current = SettingsManager.getWinnixAntCount(this)

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(20)
            setPadding(p, dp(8), p, dp(8))
        }

        val radioGroup = RadioGroup(this)
        for (i in 1..4) {
            val rb = RadioButton(this).apply {
                text      = "$i antena${if (i > 1) "s" else ""}"
                id        = 30 + i
                setTextColor(TEXT)
                textSize  = 14f
                isChecked = current == i
            }
            radioGroup.addView(rb)
        }
        wrapper.addView(radioGroup)

        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Número de antenas (Winnix)")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val checked = radioGroup.checkedRadioButtonId
                val count   = if (checked in 31..34) checked - 30 else 1
                SettingsManager.setWinnixAntCount(this, count)
                updateRowValue(parent, ROW_WINNIX_ANT_COUNT,
                    "$count antena${if (count > 1) "s" else ""}")
                toast("Salvo: $count antenas")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showNumberDialog(title: String, hint: String, current: String,
                                 min: Int, max: Int, onSave: (Int) -> Unit) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(20)
            setPadding(p, dp(8), p, 0)
        }
        val tvHint = TextView(this).apply {
            text     = hint
            textSize = 12f
            setTextColor(MUTED)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(12)
            layoutParams = lp
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current)
            textSize = 18f
            gravity  = Gravity.CENTER
            setTextColor(TEXT)
            setBackgroundColor(CARD)
            selectAll()
        }
        wrapper.addView(tvHint)
        wrapper.addView(input)

        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle(title)
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val v = input.text.toString().toIntOrNull()
                when {
                    v == null -> toast("Valor inválido")
                    v < min   -> toast("Mínimo: $min")
                    v > max   -> toast("Máximo: $max")
                    else      -> onSave(v)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showLocationDialog(parent: LinearLayout) {
        val current = SettingsManager.getLocationMode(this)

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(20)
            setPadding(p, dp(8), p, dp(8))
        }

        val radioGroup = RadioGroup(this)
        val rbHybrid = RadioButton(this).apply {
            text      = "GNSS + Rede  (satélites + Wi-Fi/4G)"
            id        = 10
            setTextColor(TEXT)
            textSize  = 14f
            isChecked = current == SettingsManager.LOCATION_MODE_HYBRID
        }
        val rbGnss = RadioButton(this).apply {
            text      = "Somente GNSS  (apenas satélites)"
            id        = 11
            setTextColor(TEXT)
            textSize  = 14f
            isChecked = current == SettingsManager.LOCATION_MODE_GNSS
        }
        radioGroup.addView(rbHybrid)
        radioGroup.addView(rbGnss)
        wrapper.addView(radioGroup)

        AlertDialog.Builder(this, Brand.DIALOG_THEME)
            .setTitle("Modo de localização")
            .setView(wrapper)
            .setPositiveButton("Salvar") { _, _ ->
                val mode = if (radioGroup.checkedRadioButtonId == 10)
                    SettingsManager.LOCATION_MODE_HYBRID else SettingsManager.LOCATION_MODE_GNSS
                SettingsManager.setLocationMode(this, mode)
                val label = if (mode == SettingsManager.LOCATION_MODE_GNSS)
                    "Somente GNSS" else "GNSS + Rede"
                updateRowValue(parent, ROW_LOCATION, label)
                toast("Salvo: $label")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ─── Restaurar padrões ───

    private fun buildRestoreButton(parent: LinearLayout) {
        val btn = Button(this).apply {
            text              = "Restaurar padrões"
            textSize          = 14f
            Brand.styleButton(this, Brand.ButtonKind.SECONDARY)
            setOnClickListener {
                AlertDialog.Builder(this@SettingsActivity,
                    Brand.DIALOG_THEME)
                    .setTitle("Restaurar padrões")
                    .setMessage("Deseja restaurar todas as configurações?")
                    .setPositiveButton("Restaurar") { _, _ ->
                        SettingsManager.setAutoSaveTags(this@SettingsActivity,
                            SettingsManager.DEFAULT_AUTO_SAVE_TAGS)
                        SettingsManager.setAutoSaveMinutes(this@SettingsActivity,
                            SettingsManager.DEFAULT_AUTO_SAVE_MINUTES)
                        SettingsManager.setLocationMode(this@SettingsActivity,
                            SettingsManager.DEFAULT_LOCATION_MODE)
                        SettingsManager.setAntennaType(this@SettingsActivity,
                            SettingsManager.DEFAULT_ANTENNA_TYPE)
                        SettingsManager.setWinnixAntCount(this@SettingsActivity,
                            SettingsManager.DEFAULT_WINNIX_ANT_COUNT)
                        SettingsManager.setWinnixPowerDbm(this@SettingsActivity,
                            SettingsManager.DEFAULT_WINNIX_POWER_DBM)
                        SettingsManager.setWinnixWorkingMs(this@SettingsActivity,
                            SettingsManager.DEFAULT_WINNIX_WORKING_MS)
                        SettingsManager.setWinnixInventoryMode(this@SettingsActivity,
                            SettingsManager.DEFAULT_WINNIX_INVENTORY_MODE)
                        SettingsManager.setRoyalrayAntMask(this@SettingsActivity,
                            SettingsManager.DEFAULT_ROYALRAY_ANT_MASK)
                        SettingsManager.setRoyalrayPowerDbm(this@SettingsActivity,
                            SettingsManager.DEFAULT_ROYALRAY_POWER_DBM)
                        SettingsManager.setRoyalrayMode(this@SettingsActivity,
                            SettingsManager.DEFAULT_ROYALRAY_MODE)
                        SettingsManager.setFilterEnabled(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_ENABLED)
                        SettingsManager.setFilterL1Enabled(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_L1_ENABLED)
                        SettingsManager.setFilterL1Patterns(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_L1_PATTERNS)
                        SettingsManager.setFilterL2Enabled(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_L2_ENABLED)
                        SettingsManager.setFilterL2WindowMin(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_L2_WINDOW_MIN)
                        SettingsManager.setFilterL2SweepMin(this@SettingsActivity,
                            SettingsManager.DEFAULT_FILTER_L2_SWEEP_MIN)

                        updateRowValue(parent, ROW_TAGS,
                            "A cada ${SettingsManager.DEFAULT_AUTO_SAVE_TAGS} tags")
                        updateRowValue(parent, ROW_MINUTES,
                            "A cada ${SettingsManager.DEFAULT_AUTO_SAVE_MINUTES} min")
                        updateRowValue(parent, ROW_LOCATION, "GNSS + Rede")
                        val defaultAntennaLabel = SettingsManager.antennaTypeLabel(SettingsManager.DEFAULT_ANTENNA_TYPE)
                        updateRowValue(parent, ROW_ANTENNA_TYPE, defaultAntennaLabel)
                        val defaultCount = SettingsManager.DEFAULT_WINNIX_ANT_COUNT
                        updateRowValue(winnixSection, ROW_WINNIX_ANT_COUNT,
                            "$defaultCount antena${if (defaultCount > 1) "s" else ""}")
                        updateRowValue(winnixSection, ROW_WINNIX_POWER,
                            "${SettingsManager.DEFAULT_WINNIX_POWER_DBM} dBm")
                        updateRowValue(winnixSection, ROW_WINNIX_WORKING,
                            "${SettingsManager.DEFAULT_WINNIX_WORKING_MS}ms")
                        updateRowValue(winnixSection, ROW_WINNIX_INV_MODE,
                            SettingsManager.winnixInventoryModeLabel(SettingsManager.DEFAULT_WINNIX_INVENTORY_MODE))
                        updateRowValue(royalraySection, ROW_ROYALRAY_PORTS,
                            royalrayPortsLabel(SettingsManager.DEFAULT_ROYALRAY_ANT_MASK))
                        updateRowValue(royalraySection, ROW_ROYALRAY_POWER,
                            "${SettingsManager.DEFAULT_ROYALRAY_POWER_DBM} dBm")
                        updateRowValue(royalraySection, ROW_ROYALRAY_MODE,
                            SettingsManager.royalrayModeLabel(SettingsManager.DEFAULT_ROYALRAY_MODE))
                        updateAntennaSections(SettingsManager.DEFAULT_ANTENNA_TYPE)

                        // Sem IDs para patchar (checkboxes + campos inline não
                        // têm um "valor" único como as linhas de diálogo) —
                        // mais simples reconstruir a subárvore inteira a
                        // partir dos defaults recém-gravados.
                        val filterIdx = parent.indexOfChild(filterContainer)
                        parent.removeView(filterContainer)
                        filterContainer = buildFilterContainer()
                        parent.addView(filterContainer, filterIdx)

                        toast("Configurações restauradas")
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
            layoutParams = lp
        }
        parent.addView(btn)
    }

    // ─── Utilitários de UI ───

    private fun buildSectionLabel(parent: LinearLayout, text: String) {
        val tv = TextView(this).apply {
            this.text     = text
            textSize      = 10f
            setTextColor(LABEL)
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.1f
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        parent.addView(tv)
    }

    private fun buildRow(
        parent : LinearLayout,
        title  : String,
        value  : String,
        valueId: Int,
        onClick: () -> Unit
    ) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity     = Gravity.CENTER_VERTICAL
            setBackgroundColor(CARD)
            background  = borderDrawable()
            val pad     = dp(14)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        val textCol = LinearLayout(this).apply {
            orientation  = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(this).apply {
            this.text = title
            textSize  = 14f
            setTextColor(TEXT)
            setTypeface(typeface, Typeface.NORMAL)
        }
        val tvValue = TextView(this).apply {
            this.text = value
            textSize  = 12f
            id        = valueId
            setTextColor(MUTED)
        }
        textCol.addView(tvTitle)
        textCol.addView(tvValue)
        val arrow = TextView(this).apply {
            text     = "›"
            textSize = 18f
            setTextColor(MUTED)
        }
        card.addView(textCol)
        card.addView(arrow)
        parent.addView(card)
    }

    private fun borderDrawable(): android.graphics.drawable.GradientDrawable = Brand.card(this)

    // Borda de input mais visível que borderDrawable() — usada nos campos
    // inline do filtro. borderDrawable() usa a borda clara de card (border)
    // pensada pra separar cards no fundo da tela; num EditText branco sobre fundo
    // branco isso ficava praticamente invisível (o problema relatado: "a
    // caixa de texto esta da mesma cor que todo o resto, sem borda").
    private fun fieldBorderDrawable(focused: Boolean = false): android.graphics.drawable.GradientDrawable =
        Brand.field(this, focused)

    // Linha com checkbox: toda a linha é clicável (idioma padrão do Android —
    // o toque no checkbox consome o evento antes de chegar no listener do
    // pai, então não dispara duas vezes). Usada pelas camadas 1/2 do filtro
    // no lugar do antigo padrão "linha abre diálogo".
    private fun buildCheckboxRow(
        parent : LinearLayout,
        title  : String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): CheckBox {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity     = Gravity.CENTER_VERTICAL
            setBackgroundColor(CARD)
            background  = borderDrawable()
            val pad     = dp(14)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        val tvTitle = TextView(this).apply {
            text     = title
            textSize = 14f
            setTextColor(TEXT)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val checkBox = CheckBox(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.setOnClickListener { checkBox.toggle() }
        row.addView(tvTitle)
        row.addView(checkBox)
        parent.addView(row)
        return checkBox
    }

    // Campo de texto inline (sem diálogo), com rótulo FORA da caixa — mesmo
    // padrão do buildInlineNumberField abaixo. Antes a explicação/exemplo
    // ficava dentro da caixa como `hint` do EditText, que só aparece quando o
    // campo está vazio e some assim que o usuário digita algo — ruim de ler e
    // some no primeiro toque. Salva ao perder o foco OU ao apertar Enter/Done
    // no teclado (setOnEditorActionListener): sem isso, o último campo focável
    // da tela não tem pra onde mover o foco ao apertar Enter, então o
    // setOnFocusChangeListener nunca dispara e o valor nunca é salvo.
    private fun buildInlineTextField(
        parent: LinearLayout,
        label : String,
        current: String,
        onSave: (String) -> Unit
    ): EditText {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        val tvLabel = TextView(this).apply {
            text     = label
            textSize = 12f
            setTextColor(MUTED)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(4)
            layoutParams = lp
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(current)
            textSize  = 14f
            setTextColor(TEXT)
            background = fieldBorderDrawable()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            setOnFocusChangeListener { v, hasFocus ->
                background = fieldBorderDrawable(focused = hasFocus)
                if (!hasFocus) onSave((v as EditText).text.toString().trim())
            }
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    v.clearFocus()
                    hideKeyboard(v)
                    true
                } else false
            }
        }
        row.addView(tvLabel)
        row.addView(input)
        parent.addView(row)
        return input
    }

    // Campo numérico inline com rótulo e validação cruzada (lê o valor atual
    // do campo irmão via getCurrent/validate, nunca uma closure velha) — usado
    // pela janela/sweep da Camada 2, onde um depende do outro (D6).
    private fun buildInlineNumberField(
        parent: LinearLayout,
        label : String,
        getCurrent: () -> Int,
        min: Int,
        max: Int,
        validate: (Int) -> String?,
        onSave: (Int) -> Unit
    ): EditText {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        val tvLabel = TextView(this).apply {
            text     = label
            textSize = 12f
            setTextColor(MUTED)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(4)
            layoutParams = lp
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getCurrent().toString())
            textSize = 14f
            setTextColor(TEXT)
            background = fieldBorderDrawable()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            setOnFocusChangeListener { v, hasFocus ->
                background = fieldBorderDrawable(focused = hasFocus)
                if (!hasFocus) {
                    val value = (v as EditText).text.toString().toIntOrNull()
                    val err = when {
                        value == null  -> "Valor inválido"
                        value < min    -> "Mínimo: $min"
                        value > max    -> "Máximo: $max"
                        else           -> validate(value)
                    }
                    if (err != null) {
                        toast(err)
                        setText(getCurrent().toString())
                    } else {
                        onSave(value!!)
                        toast("Salvo")
                    }
                }
            }
            // Sem isso, o último campo focável da tela ("Intervalo de sweep")
            // não tem pra onde mover o foco ao apertar Enter, e o
            // setOnFocusChangeListener acima nunca dispara — só salvava se o
            // usuário tocasse manualmente num campo anterior depois.
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    v.clearFocus()
                    hideKeyboard(v)
                    true
                } else false
            }
        }
        row.addView(tvLabel)
        row.addView(input)
        parent.addView(row)
        return input
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun updateRowValue(parent: LinearLayout, id: Int, text: String) {
        parent.findViewById<TextView>(id)?.text = text
    }

    private fun spacer(dpVal: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(dpVal))
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val ROW_TAGS            = 2001
        private const val ROW_MINUTES         = 2002
        private const val ROW_LOCATION        = 2003
        private const val ROW_ANTENNA_TYPE    = 2004
        private const val ROW_WINNIX_ANT_COUNT= 2005
        private const val ROW_WINNIX_POWER    = 2006
        private const val ROW_WINNIX_WORKING  = 2007
        private const val ROW_WINNIX_INV_MODE = 2008
        private const val ROW_DRIVE_ACCOUNT   = 2009
        private const val ROW_BACKEND         = 2011
        private const val ROW_SMARTBOX        = 2012
        private const val ROW_SMARTBOX_AUTO   = 2013
        private const val ROW_ROYALRAY_PORTS  = 2014
        private const val ROW_ROYALRAY_POWER  = 2015
        private const val ROW_SMARTBOX_MASTER = 2099
        private const val ROW_ROYALRAY_MODE   = 2016
    }
}