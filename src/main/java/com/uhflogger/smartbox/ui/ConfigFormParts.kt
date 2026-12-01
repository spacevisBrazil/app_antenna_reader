package com.uhflogger.smartbox.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.uhflogger.R
import com.uhflogger.smartbox.domain.ConfigForm
import com.uhflogger.smartbox.domain.ConfigForms
import com.uhflogger.ui.Brand

/**
 * Peças de layout das telas de técnico da smartbox (Configurar e
 * Configuração master). Layout DT50: botões na largura toda ou lado a lado
 * SEMPRE com peso (nunca estouram a largura), erros em card.
 *
 * [suppress] é compartilhado por todos os campos da tela: enquanto true, as
 * mudanças vindas de setText/setChecked não voltam como edição do usuário.
 */
class FormKit(private val ctx: Context) {
    // Tokens SpaceVis (res/values/colors.xml).
    val ink = Brand.color(ctx, R.color.sv_foreground)
    val muted = Brand.color(ctx, R.color.sv_muted_foreground)
    val red = Brand.color(ctx, R.color.sv_error)

    var suppress = false

    fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(2), 0, dp(2))
    }

    fun label(t: String) = text(t, 12f, muted).apply { setPadding(0, dp(8), 0, 0) }

    fun section(t: String) = text(t, 11f, muted, bold = true).apply {
        letterSpacing = 0.08f
        setPadding(0, dp(20), 0, dp(4))
    }

    fun card(t: String, error: Boolean) = TextView(ctx).apply {
        text = t
        textSize = 14f
        setTextColor(ink)
        val pad = dp(12)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            setColor(Brand.color(ctx, if (error) R.color.sv_error_soft else R.color.sv_warning_soft))
            setStroke(dp(1), Brand.color(ctx, if (error) R.color.sv_error else R.color.sv_warning))
            cornerRadius = dp(10).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4); bottomMargin = dp(8) }
    }

    fun button(
        label: String,
        enabled: Boolean = true,
        kind: Brand.ButtonKind = Brand.ButtonKind.SECONDARY,
        onClick: () -> Unit,
    ) = Button(ctx).apply {
        text = label
        isEnabled = enabled
        Brand.styleButton(this, kind)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(6) }
    }

    /** Lado a lado DENTRO da largura: peso > 0 divide; peso 0 = largura fixa de 56 dp. */
    fun row(vararg items: Pair<View, Float>) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        items.forEach { (v, weight) ->
            v.layoutParams = if (weight > 0f) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            else LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(v)
        }
    }

    fun edit(value: String, type: Int) = EditText(ctx).apply {
        setText(value)
        inputType = type
        setSingleLine()
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    fun onChange(field: EditText, cb: (String) -> Unit) = field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) { if (!suppress) cb(s?.toString().orEmpty()) }
    })

    fun check(label: String, value: Boolean, cb: (Boolean) -> Unit) = CheckBox(ctx).apply {
        text = label
        isChecked = value
        setOnCheckedChangeListener { _, v -> if (!suppress) cb(v) }
    }

    fun vertical() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
}

/**
 * Grupos "Leitor RFID" e "Modo Window" da tela Configurar (§12.2): mesmos
 * campos, rótulos, ajudas e ordem. Usado pela tela Configurar e pelo editor da
 * Configuração master (reaproveitado, não copiado).
 *
 * O formulário mora em quem usa ([get]/[set]); [onChanged] avisa para a tela
 * atualizar o que depende dele (contador do Salvar etc.).
 */
class ReaderWindowFields(
    private val kit: FormKit,
    private val get: () -> ConfigForm,
    private val set: (ConfigForm) -> Unit,
    private val onChanged: () -> Unit,
) {
    private lateinit var windowFields: LinearLayout
    private lateinit var windowHint: TextView

    private fun update(f: ConfigForm) { set(f); onChanged() }

    /** Monta os dois grupos em [parent] (chamar com [FormKit.suppress] = true). */
    fun addTo(parent: LinearLayout) {
        val form = get()
        // Leitor RFID.
        parent.addView(kit.section("LEITOR RFID"))
        for (i in 1..4) parent.addView(kit.check("Antena $i", form.check("ant$i")) { update(get().withCheck("ant$i", it)) })
        parent.addView(numField("Potência (5 a 33 dBm)", "power"))
        parent.addView(numField("Intervalo entre varreduras (10 a 3600 s)", "sweep_sec"))
        parent.addView(numField("Bloqueio da tag após envio (60 a 86400 s)", "valid_sec"))
        parent.addView(kit.check("Modo adaptativo com proteção térmica", form.check("adaptive")) { update(get().withCheck("adaptive", it)) })

        // Modo Window: some quando desligado, mas é validado e enviado (o firmware valida sempre).
        parent.addView(kit.section("MODO WINDOW"))
        parent.addView(kit.check("Ligado (horários em UTC = Brasília + 3 h)", form.check("w_enabled")) { update(get().withCheck("w_enabled", it)) })
        windowFields = kit.vertical()
        windowFields.addView(kit.label("Window 1 · Início (UTC): hora, min, s"))
        windowFields.addView(kit.row(numInput("w1_sh", 2) to 1f, numInput("w1_sm", 2) to 1f, numInput("w1_ss", 2) to 1f))
        windowFields.addView(kit.label("Window 1 · Fim (UTC): hora, min, s"))
        windowFields.addView(kit.row(numInput("w1_eh", 2) to 1f, numInput("w1_em", 2) to 1f, numInput("w1_es", 2) to 1f))
        windowHint = kit.text("", 13f, kit.muted)
        windowFields.addView(windowHint)
        windowFields.addView(numField("Window 1 · Tempo lendo (s)", "w1_on"))
        windowFields.addView(numField("Window 1 · Tempo parado (s)", "w1_off"))
        windowFields.addView(kit.check("Window 1 · Aplicar ciclos ao ESP32 também", form.check("w1_esp32")) { update(get().withCheck("w1_esp32", it)) })
        windowFields.addView(numField("Window 2 · Tempo lendo (s)", "w2_on"))
        windowFields.addView(numField("Window 2 · Tempo parado (s)", "w2_off"))
        windowFields.addView(kit.check("Window 2 · Aplicar ciclos ao ESP32 também", form.check("w2_esp32")) { update(get().withCheck("w2_esp32", it)) })
        parent.addView(windowFields)
    }

    /** Atualiza só o que depende do formulário, sem remontar (não tira o foco do campo). */
    fun refresh() {
        if (!::windowFields.isInitialized) return
        val form = get()
        windowFields.visibility = if (form.check("w_enabled")) View.VISIBLE else View.GONE
        val w = ConfigForms.windowTimes(form)
        val start = ConfigForms.brasiliaHint(form.num("w1_sh"), form.num("w1_sm"))
        val end = ConfigForms.brasiliaHint(form.num("w1_eh"), form.num("w1_em"))
        windowHint.text = buildString {
            if (start != null && end != null) append("Brasília: $start às $end")
            if (w.d1 != null && w.d2 != null) {
                if (isNotEmpty()) append(" · ")
                append("Window 1 dura ${ConfigForms.durationHint(w.d1)}, Window 2 ${ConfigForms.durationHint(w.d2)}")
            }
        }
    }

    private fun numInput(key: String, maxLen: Int = 6) = kit.edit(get().num(key), InputType.TYPE_CLASS_NUMBER).apply {
        filters = arrayOf(InputFilter.LengthFilter(maxLen))
        kit.onChange(this) { v -> update(get().withNum(key, v)) }
    }

    private fun numField(title: String, key: String) = kit.vertical().apply {
        addView(kit.label(title))
        addView(numInput(key))
    }
}
