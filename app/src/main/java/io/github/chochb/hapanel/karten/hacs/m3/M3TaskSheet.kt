package io.github.chochb.hapanel

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/**
 * Bearbeiten-Blatt der m3-tasks-card (src/shared/task-sheet.ts), ab 3.4.6rc4: Titel, Notizen, Fälligkeit und Uhrzeit, bei
 * Apple-Listen Priorität (vier Segmente) und Link; was nur Apple Erinnerungen ändern kann, steht darunter.
 * Kopf: Symbol 44/16, Titel 18/700, Liste 13, Schließen 34. Felder 48/16 mit Rand 1 (Text 22 %), Beschriftung 13, Abstand 14.
 * Speichern sendet nur Geändertes ([TaskList.changes]); bei einem Fehler bleibt das Blatt mit den Eingaben offen.
 * Blatt über [M3Sheet.present]: schmal von unten, ab 600 × 600 dp mittig; Zurück schließt nur das Blatt.
 */
object M3TaskSheet {
    fun open(p: Panel, card: JSONObject, src: TaskSource, task: TaskList.Task?, col: M3TasksCard.Colors) {
        val ctx = p.act
        fun t(k: String, vararg a: Pair<String, Any>) = M3.t(ctx, k, *a)
        val zone = ZoneId.systemDefault()
        val before = TaskList.draftOf(task, zone)
        var d = before
        var busy = false
        var handle: M3Sheet.Handle? = null
        val error = M3.text(ctx, 14f, 500, col.high, 6).apply { visibility = View.GONE }
        fun showError(msg: String?) { error.text = msg.orEmpty(); error.visibility = if (msg.isNullOrEmpty()) View.GONE else View.VISIBLE }
        fun set(change: TaskList.Draft) { d = change; showError(null) }

        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun gap(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(-1, -2)) { if (form.childCount > 0) lp.topMargin = ctx.dpi(14); form.addView(v, lp) }

        // Kopf
        form.addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(ctx).apply { background = M3.rounded(col.well, 16f, ctx)
                addView(IconView(ctx, 22, false).apply { gravity = Gravity.CENTER; set(if (task != null) "mdi:pencil-outline" else "mdi:plus", col.iconFg, false) }, FrameLayout.LayoutParams(-1, -1)) },
                LinearLayout.LayoutParams(ctx.dpi(44), ctx.dpi(44)).apply { marginEnd = ctx.dpi(12) })
            addView(LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL
                addView(M3.text(ctx, 18f, 700, C.TEXT, 2).apply { text = t(if (task != null) "tasks_edit" else "tasks_new") })
                addView(M3.text(ctx, 13f, 400, C.DIM).apply { text = M3.str(card, "name") ?: src.name }) }, LinearLayout.LayoutParams(0, -2, 1f))
            // Schließen: 34 sichtbar, 44 zum Tippen
            addView(FrameLayout(ctx).apply { contentDescription = t("tasks_close"); isClickable = true
                addView(FrameLayout(ctx).apply { background = M3.rounded(HaUi.alpha(C.TEXT, 0.10f), 17f, ctx)
                    addView(IconView(ctx, 18, false).apply { gravity = Gravity.CENTER; set("mdi:close", C.TEXT, false) }, FrameLayout.LayoutParams(-1, -1)) },
                    FrameLayout.LayoutParams(ctx.dpi(34), ctx.dpi(34), Gravity.CENTER))
                setOnClickListener { handle?.close?.invoke(null) } }, LinearLayout.LayoutParams(ctx.dpi(44), ctx.dpi(44)).apply { marginStart = ctx.dpi(2) }) })

        fun box(radius: Float = 16f) = GradientDrawable().apply { cornerRadius = ctx.dpf(radius); setColor(M3.tint(C.TEXT, 4f)); setStroke(ctx.dpi(1), HaUi.alpha(C.TEXT, 0.22f)) }
        fun field(label: String, inner: View, h: Int = 48): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL
            addView(M3.text(ctx, 13f, 400, C.DIM).apply { text = label })
            addView(inner, LinearLayout.LayoutParams(-1, if (h > 0) ctx.dpi(h) else -2).apply { topMargin = ctx.dpi(6) }) }
        fun edit(value: String, multi: Boolean = false, onText: (String) -> Unit) = EditText(ctx).apply {
            setText(value); setTextColor(C.TEXT); textSize = 16f; typeface = Theme.typeface(400); background = box()
            if (multi) { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 3; minHeight = ctx.dpi(88); gravity = Gravity.TOP; setPadding(ctx.dpi(14), ctx.dpi(12), ctx.dpi(14), ctx.dpi(12)) }
            else { setSingleLine(); setPadding(ctx.dpi(14), 0, ctx.dpi(14), 0); gravity = Gravity.CENTER_VERTICAL }
            Dictate.attach(this)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { onText(s?.toString().orEmpty()) } })
        }

        val summary = edit(d.summary) { set(d.copy(summary = it)) }.apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        gap(field(t("tasks_title"), summary))
        if (src.supports(TaskList.F_DESCRIPTION)) gap(field(t("tasks_notes"), edit(d.notes, true) { set(d.copy(notes = it)) }, 0))

        // Fälligkeit (Datum 3 : Uhrzeit 2), Tippen öffnet die Auswahl, × leert
        val withTime = src.supports(TaskList.F_DUE_DATETIME)
        if (withTime || src.supports(TaskList.F_DUE_DATE)) {
            fun picker(text: () -> String, onTap: () -> Unit, onClear: () -> Unit): FrameLayout {
                val tv = M3.text(ctx, 16f, 400).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dpi(14), 0, ctx.dpi(40), 0) }
                val x = IconView(ctx, 18, false).apply { gravity = Gravity.CENTER; set("mdi:close", C.DIM, false) }
                val fr = FrameLayout(ctx).apply { background = box(); isClickable = true; setOnClickListener { onTap() }
                    addView(tv, FrameLayout.LayoutParams(-1, -1)); addView(x, FrameLayout.LayoutParams(ctx.dpi(44), -1, Gravity.END)) }
                fun refresh() { val s = text(); tv.text = s.ifEmpty { "–" }; tv.setTextColor(if (s.isEmpty()) C.DIM else C.TEXT); x.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
                x.setOnClickListener { onClear(); refresh() }
                fr.tag = Runnable { refresh() }; refresh()
                return fr
            }
            lateinit var dateBox: FrameLayout; lateinit var timeBox: FrameLayout
            fun refreshAll() { (dateBox.tag as Runnable).run(); if (withTime) (timeBox.tag as Runnable).run() }
            dateBox = picker({ d.date.takeIf { it.isNotEmpty() }?.let { HaTime.dateNumeric(LocalDate.parse(it).atStartOfDay(zone).toInstant().toEpochMilli(), zone) }.orEmpty() },
                { HaPickers.date(ctx, d.date.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) }, true) { day -> set(d.copy(date = day?.toString().orEmpty())); refreshAll() } },
                { set(d.copy(date = "")) })
            val pair = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL
                addView(field(t("tasks_due"), dateBox), LinearLayout.LayoutParams(0, -2, 3f)) }
            if (withTime) {
                timeBox = picker({ d.time.takeIf { it.isNotEmpty() }?.let { M3.hm(java.time.LocalTime.parse(it).atDate(LocalDate.now()).atZone(zone).toInstant().toEpochMilli(), card, ctx) }.orEmpty() },
                    { val (h, m) = d.time.split(':').takeIf { it.size == 2 }?.let { it[0].toInt() to it[1].toInt() } ?: (9 to 0)
                      HaPickers.time(ctx, h, m, I18n.is24(ctx)) { hh, mm -> set(d.copy(time = String.format(java.util.Locale.ROOT, "%02d:%02d", hh, mm))); refreshAll() } },
                    { set(d.copy(time = "")) })
                pair.addView(field(t("tasks_time"), timeBox), LinearLayout.LayoutParams(0, -2, 2f).apply { marginStart = ctx.dpi(10) })
            }
            gap(pair)
        }

        // Priorität und Link (nur Listen, die sie kennen)
        val extended = task?.extended ?: src.apple
        if (extended) {
            val seg = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            fun paintSeg() { val opts = listOf("") + TaskList.PRIORITIES
                for (i in opts.indices) { val v = seg.getChildAt(i) as TextView; val on = d.priority == opts[i]
                    val r = ctx.dpf(8f); val e = ctx.dpf(22f)
                    v.background = GradientDrawable().apply { setColor(if (on) col.accent else col.wash)
                        cornerRadii = if (on) FloatArray(8) { ctx.dpf(999f) } else when (i) { 0 -> floatArrayOf(e, e, r, r, r, r, e, e); opts.size - 1 -> floatArrayOf(r, r, e, e, e, e, r, r); else -> FloatArray(8) { r } } }
                    v.setTextColor(if (on) col.ink else C.TEXT); v.isSelected = on } }
            (listOf("") + TaskList.PRIORITIES).forEachIndexed { i, pv ->
                seg.addView(M3.text(ctx, 14f, 600).apply { text = t("tasks_priority_" + pv.ifEmpty { "none" }); gravity = Gravity.CENTER; setPadding(ctx.dpi(4), 0, ctx.dpi(4), 0)
                    setOnClickListener { set(d.copy(priority = pv)); paintSeg() } }, LinearLayout.LayoutParams(0, ctx.dpi(44), 1f).apply { if (i > 0) marginStart = ctx.dpi(4) }) }
            paintSeg()
            gap(field(t("tasks_priority"), seg, 44))
            gap(field(t("tasks_link"), edit(d.link) { set(d.copy(link = it)) }.apply { hint = "https://"; setHintTextColor(C.DIM)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }))
        }

        // Nur in Apple Erinnerungen änderbar
        if (task != null) {
            val facts = ArrayList<Triple<String, String, String?>>()
            if (task.urgent) facts += Triple("mdi:alarm", t("tasks_urgent"), null)
            if (task.flagged) facts += Triple("mdi:flag", t("tasks_flagged"), null)
            M3TasksCard.repeatText(p, task.repeat)?.let { facts += Triple("mdi:repeat", t("tasks_repeat"), it) }
            M3TasksCard.placeText(p, task)?.let { facts += Triple("mdi:map-marker-outline", t("tasks_place"), it) }
            if (task.tags.isNotEmpty()) facts += Triple("mdi:tag-outline", t("tasks_tags"), task.tags.joinToString(", "))
            if (facts.isNotEmpty()) gap(field(t("tasks_source_only"), LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL
                facts.forEachIndexed { i, (icon, label, value) ->
                    val first = i == 0; val last = i == facts.size - 1; val r = ctx.dpf(8f); val big = ctx.dpf(18f)
                    addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dpi(44)
                        setPadding(ctx.dpi(14), ctx.dpi(4), ctx.dpi(14), ctx.dpi(4))
                        background = GradientDrawable().apply { setColor(col.wash); val tl = if (first) big else r; val bl = if (last) big else r
                            cornerRadii = floatArrayOf(tl, tl, tl, tl, bl, bl, bl, bl) }
                        addView(IconView(ctx, 18, false).apply { set(icon, C.TEXT, false) }, LinearLayout.LayoutParams(ctx.dpi(18), ctx.dpi(18)).apply { marginEnd = ctx.dpi(12) })
                        addView(M3.text(ctx, 14f, 400).apply { text = label })
                        if (value != null) addView(M3.text(ctx, 14f, 600, C.TEXT, 3).apply { text = value; gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dpi(12) })
                    }, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = ctx.dpi(3) })
                } }, 0))
        }

        gap(error)

        // Tasten: Löschen links (Umriss, Fehlerfarbe), Speichern / Hinzufügen gefüllt rechts
        fun button(text: String, filled: Boolean, icon: String? = null, fg: Int = C.TEXT, onClick: () -> Unit) = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(ctx.dpi(22), 0, ctx.dpi(22), 0)
            background = GradientDrawable().apply { cornerRadius = ctx.dpf(22f); if (filled) setColor(col.accent) else { setColor(Color.TRANSPARENT); setStroke(ctx.dpi(1), HaUi.alpha(C.TEXT, 0.18f)) } }
            if (icon != null) addView(IconView(ctx, 18, false).apply { set(icon, fg, false) }, LinearLayout.LayoutParams(ctx.dpi(18), ctx.dpi(18)).apply { marginEnd = ctx.dpi(8) })
            addView(M3.text(ctx, 14f, 600, if (filled) col.ink else fg).apply { this.text = text })
            setOnClickListener { if (!busy) onClick() }
        }
        val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun send(work: ((String?) -> Unit) -> Unit) {
            busy = true; actions.alpha = 0.5f; showError(null)
            work { err -> busy = false; actions.alpha = 1f; if (err == null) handle?.close?.invoke(null) else showError(err) }
        }
        if (task != null && src.supports(TaskList.F_DELETE)) actions.addView(button(t("tasks_delete"), false, "mdi:trash-can-outline", col.high) {
            val c = M3SheetDialog(p, card, t("tasks_delete_confirm"), "mdi:trash-can-outline", col.accent)
            c.content.addView(c.text(task.summary))
            c.footerAction(t("tasks_cancel"), false) { c.dismiss() }
            c.footerAction(t("tasks_delete"), true) { c.dismiss(); send { done -> src.call("remove_item", JSONObject().put("item", task.uid), done) } }
            c.show()
        }, LinearLayout.LayoutParams(-2, ctx.dpi(44)))
        actions.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(button(t(if (task != null) "tasks_save" else "todo_add"), true) {
            when (TaskList.problem(d, before)) {
                TaskList.Problem.TITLE -> { showError(t("tasks_need_title")); return@button }
                TaskList.Problem.DATE -> { showError(t("tasks_need_date")); return@button }
                TaskList.Problem.LINK -> { showError(t("tasks_need_link")); return@button }
                null -> {}
            }
            val ch = TaskList.changes(d, task, TaskList.Style.M3, zone)
            if (ch == null) { handle?.close?.invoke(null); return@button }
            if (task != null) ch.put("item", task.uid)
            send { done -> src.call(if (task != null) "update_item" else "add_item", ch, done) }
        }, LinearLayout.LayoutParams(-2, ctx.dpi(44)).apply { marginStart = ctx.dpi(8) })
        gap(actions)

        handle = M3Sheet.present(p, card, form, ArrayList())
        // Neue Aufgabe beginnt mit dem Titel
        if (task == null) summary.post { summary.requestFocus()
            (ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(summary, 0) }
    }
}
