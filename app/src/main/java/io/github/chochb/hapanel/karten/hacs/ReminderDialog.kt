package io.github.chochb.hapanel

import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/**
 * Dialog der apple-hasync-reminders-card (ReminderDialog in apple-hasync-reminders-card.js), ab 3.4.6rc4: HaDialog wie
 * [TodoListCard.editDialog] mit Titel „Erinnerung bearbeiten“/„Neue Erinnerung“ und dem Listennamen darunter; Felder
 * Titel, Notizen, Fällig am + Uhrzeit (nebeneinander), bei Apple-Listen Priorität (Auswahl) und Link, darunter was nur
 * Apple Erinnerungen ändern kann (Trenner, 12 sekundär, Zeilen 32 mit Symbol 20). Fehler oben als ha-alert.
 * Speichern erst nach einer Änderung; dann schließt Tippen daneben nicht mehr. Löschen (links, Warnfarbe) mit Rückfrage.
 */
object ReminderDialog {
    fun show(p: Panel, src: TaskSource, task: TaskList.Task?) {
        val ctx = p.act
        fun t(k: String, vararg a: Pair<String, Any>) = AppleHasyncRemindersCard.t(ctx, k, *a)
        val zone = HaTime.serverZone()
        val apple = task?.extended ?: src.apple
        val start = TaskList.draftOf(task, zone)
        var d = start
        var sending = false
        val dlg = HaDialog(ctx, t(if (task != null) "edit" else "new"), src.name)
        val box = dlg.content.apply { setPadding(ctx.space(6), ctx.space(4), ctx.space(6), ctx.space(2)) }

        // ha-alert (Fehler): Fläche Fehlerfarbe 12 %, Radius 4, Symbol links
        val err = AppleHasyncRemindersCard.ERROR
        val alertText = TextView(ctx).apply { setTextColor(C.TEXT); haFont("m", 14f) }
        val alert = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            setPadding(ctx.dpi(8), ctx.dpi(8), ctx.dpi(12), ctx.dpi(8)); background = GradientDrawable().apply { cornerRadius = ctx.dpf(4f); setColor(HaUi.alpha(err, 0.12f)) }
            addView(IconView(ctx, 24, false).apply { set("mdi:alert-circle-outline", err, false) }, LinearLayout.LayoutParams(ctx.dpi(24), ctx.dpi(24)).apply { marginEnd = ctx.dpi(8) })
            addView(alertText, LinearLayout.LayoutParams(0, -2, 1f)) }
        box.addView(alert, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dpi(16) })
        fun error(msg: String?) { alertText.text = msg.orEmpty(); alert.visibility = if (msg.isNullOrEmpty()) View.GONE else View.VISIBLE }

        lateinit var save: TextView
        fun update() {
            val changed = TaskList.changes(d, task, TaskList.Style.HA, zone) != null
            save.isEnabled = !sending && changed; save.alpha = if (save.isEnabled) 1f else 0.5f
            dlg.dialog.setCanceledOnTouchOutside(!changed)
        }
        fun set(n: TaskList.Draft) { d = n; update() }

        fun labeled(label: String, v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(-1, -2)) = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(ctx).apply { text = label; setTextColor(C.DIM); haFont("s", 12f); setPadding(ctx.dpi(16), 0, ctx.dpi(16), ctx.dpi(2)) })
            addView(v, LinearLayout.LayoutParams(-1, -2))
            layoutParams = lp.apply { topMargin = ctx.dpi(if (box.childCount > 1) 16 else 0) }
        }
        fun text(value: String, multi: Boolean = false, onText: (String) -> Unit) = HaDialog.fieldOf(ctx).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
            if (multi) { minLines = 2; maxLines = 8 } else isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { onText(s?.toString().orEmpty()) } })
        }
        /** Feld wie ha-selector (Fläche, Linie), Tippen öffnet die Auswahl; × leert. */
        fun select(show: () -> String, onTap: (View) -> Unit, onClear: (() -> Unit)?): FrameLayout {
            val f = HaDialog.fieldOf(ctx)
            val tv = TextView(ctx).apply { setTextColor(C.TEXT); haFont("l", 16f); gravity = Gravity.CENTER_VERTICAL; background = f.background
                setPadding(ctx.space(4), ctx.space(3), ctx.dpi(44), ctx.space(3)); minHeight = ctx.dpi(56) }
            val x = IconView(ctx, 20, false).apply { gravity = Gravity.CENTER; set(if (onClear != null) "mdi:close" else "mdi:menu-down", C.DIM, false) }
            val fr = FrameLayout(ctx).apply { isClickable = true; setOnClickListener { onTap(this) }
                addView(tv, FrameLayout.LayoutParams(-1, -2)); addView(x, FrameLayout.LayoutParams(ctx.dpi(44), ctx.dpi(56), Gravity.END)) }
            fun refresh() { val s = show(); tv.text = s.ifEmpty { "" }; if (onClear != null) x.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
            if (onClear != null) x.setOnClickListener { onClear(); refresh() }
            fr.tag = Runnable { refresh() }; refresh()
            return fr
        }

        val summary = text(d.summary) { set(d.copy(summary = it)) }
        box.addView(labeled(t("summary") + " *", summary))
        if (src.supports(TaskList.F_DESCRIPTION)) box.addView(labeled(t("notes"), text(d.notes, true) { set(d.copy(notes = it)) }))
        val withTime = src.supports(TaskList.F_DUE_DATETIME)
        if (withTime || src.supports(TaskList.F_DUE_DATE)) {
            val grid = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            lateinit var date: FrameLayout; var time: FrameLayout? = null
            fun refresh() { (date.tag as Runnable).run(); (time?.tag as? Runnable)?.run() }
            date = select({ d.date.takeIf { it.isNotEmpty() }?.let { HaTime.dateNumeric(LocalDate.parse(it).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone) }.orEmpty() },
                { HaPickers.date(ctx, d.date.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) }, true) { day -> set(d.copy(date = day?.toString().orEmpty())); refresh() } },
                { set(d.copy(date = "")) })
            grid.addView(labeled(t("due_date"), date, LinearLayout.LayoutParams(0, -2, 1f)))
            if (withTime) {
                time = select({ d.time.takeIf { it.isNotEmpty() }?.let { HaTime.time(LocalTime.parse(it).atDate(LocalDate.now(zone)).atZone(zone).toInstant().toEpochMilli(), zone) }.orEmpty() },
                    { val hm = d.time.split(':').takeIf { it.size == 2 }?.map { it.toInt() } ?: listOf(9, 0)
                      HaPickers.time(ctx, hm[0], hm[1], I18n.is24(ctx)) { h, m -> set(d.copy(time = String.format(java.util.Locale.ROOT, "%02d:%02d", h, m))); refresh() } },
                    { set(d.copy(time = "")) })
                grid.addView(labeled(t("due_time"), time, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.space(2) }))
            }
            (grid.getChildAt(0).layoutParams as LinearLayout.LayoutParams).topMargin = 0
            grid.getChildAt(1)?.let { (it.layoutParams as LinearLayout.LayoutParams).topMargin = 0 }
            box.addView(grid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dpi(16) })
        }
        if (apple) {
            val opts = listOf("none", "low", "medium", "high")
            lateinit var prio: FrameLayout
            prio = select({ t(d.priority.ifEmpty { "none" }) }, { anchor ->
                PopupMenu(ctx, anchor).apply { opts.forEachIndexed { i, o -> menu.add(0, i, i, t(o)) }
                    setOnMenuItemClickListener { mi -> set(d.copy(priority = opts[mi.itemId].takeIf { it != "none" }.orEmpty())); (prio.tag as Runnable).run(); true }; show() } }, null)
            box.addView(labeled(t("priority") + " *", prio))
            box.addView(labeled(t("url"), text(d.link) { set(d.copy(link = it)) }.apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }))
        }
        // Nur in Apple Erinnerungen änderbar
        if (task?.extended == true) {
            val lines = ArrayList<Pair<String, String>>()
            if (task.urgent) lines += "mdi:alarm" to t("urgent")
            if (task.flagged) lines += "mdi:flag" to t("flagged")
            AppleHasyncRemindersCard.repeatText(ctx, task.repeat)?.let { lines += "mdi:repeat" to "${t("repeats")}: $it" }
            AppleHasyncRemindersCard.placeText(ctx, task)?.let { lines += "mdi:map-marker-outline" to "${t("place")}: $it" }
            if (task.tags.isNotEmpty()) lines += "mdi:tag-outline" to "${t("tags")}: ${task.tags.joinToString(", ")}"
            if (lines.isNotEmpty()) {
                box.addView(View(ctx).apply { setBackgroundColor(Theme.color("divider-color", HaUi.alpha(C.TEXT, 0.12f))) }, LinearLayout.LayoutParams(-1, ctx.dpi(1)).apply { topMargin = ctx.dpi(24) })
                box.addView(TextView(ctx).apply { text = t("only_apple"); setTextColor(C.DIM); haFont("s", 12f) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dpi(16); bottomMargin = ctx.dpi(8) })
                for ((icon, label) in lines) box.addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dpi(32)
                    addView(IconView(ctx, 20, false).apply { set(icon, C.DIM, false) }, LinearLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20)).apply { marginEnd = ctx.dpi(12) })
                    addView(TextView(ctx).apply { text = label; setTextColor(C.TEXT); haFont("m", 14f) }, LinearLayout.LayoutParams(0, -2, 1f)) })
            }
        }

        fun run(service: String, data: JSONObject) {
            if (sending) return
            sending = true; error(null); update()
            src.call(service, data) { e ->
                sending = false
                if (e == null) dlg.dismiss() else { error(e); update() }
            }
        }
        if (task != null && src.supports(TaskList.F_DELETE)) dlg.footerAction(t("delete"), false, danger = true, start = true) {
            HaDialog.confirm(ctx, t("delete"), t("delete_text", "name" to task.summary), t("delete"), danger = true, dismissText = t("cancel")) {
                run("remove_item", JSONObject().put("item", task.uid)) }
        }
        save = dlg.footerAction(t(if (task != null) "save" else "create"), true) {
            if (!save.isEnabled) return@footerAction
            when (TaskList.problem(d, start)) {
                TaskList.Problem.TITLE -> { error(t("need_title")); return@footerAction }
                TaskList.Problem.DATE -> { error(t("need_date")); return@footerAction }
                TaskList.Problem.LINK -> { error(t("bad_url")); return@footerAction }
                null -> {}
            }
            val ch = TaskList.changes(if (apple) d else d.copy(priority = start.priority, link = start.link), task, TaskList.Style.HA, zone) ?: return@footerAction
            if (task != null) ch.put("item", task.uid) else ch.put("item", d.summary.trim())
            run(if (task != null) "update_item" else "add_item", ch)
        }
        update()
        dlg.show()
        if (task == null) summary.post { summary.requestFocus()
            (ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(summary, 0) }
    }
}
