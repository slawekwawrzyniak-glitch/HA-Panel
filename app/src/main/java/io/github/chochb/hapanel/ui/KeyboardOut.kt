package io.github.chochb.hapanel

import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText

/**
 * ab 2.29b8: Tastatur einklappen ohne Zurück-Taste (Kiosk). Tippen außerhalb des fokussierten Textfelds schließt die
 * Tastatur und nimmt den Fokus weg; „Fertig“ auf der Tastatur schließt sie ebenfalls (siehe [done]).
 */
object KeyboardOut {
    private val r = Rect()

    fun onTouch(win: Window?, ev: MotionEvent) {
        if (ev.actionMasked != MotionEvent.ACTION_DOWN || win == null) return
        val f = win.currentFocus as? EditText ?: return
        f.getGlobalVisibleRect(r)
        // etwas Rand: Cursor-Griffe und Feldrand zählen zum Feld
        r.inset(-f.context.dpi(8), -f.context.dpi(8))
        if (r.contains(ev.rawX.toInt(), ev.rawY.toInt())) return
        hide(f)
    }

    fun hide(f: EditText) {
        (f.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(f.windowToken, 0)
        f.clearFocus()
    }

    /**
     * ab 2.54 (HP-125): Fenster im Vollbild (FLAG_FULLSCREEN/LAYOUT_NO_LIMITS) bekommen von Android kein adjustResize –
     * die Tastatur legt sich über das Popup. Hier wird die Tastaturhöhe aus dem sichtbaren Fensterbereich gemessen und
     * als Abstand unten gesetzt; Inhalte mit Gravity CENTER/BOTTOM rücken dadurch über die Tastatur.
     */
    fun avoid(root: android.view.ViewGroup) {
        val vis = Rect()
        val base = root.paddingBottom
        fun apply(ime: Int) {
            val want = base + ime
            if (root.paddingBottom != want) {
                root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, want)
                root.post { Dictate.reposition() }
            }
        }
        // Android 11+: Tastaturhöhe aus den Fenster-Insets (der sichtbare Bereich schrumpft bei LAYOUT_NO_LIMITS nicht)
        if (android.os.Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { v, ins ->
            apply(ins.getInsets(android.view.WindowInsets.Type.ime()).bottom)
            v.onApplyWindowInsets(ins)
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) return
        // älter: sichtbarer Fensterbereich
        var probed = 0
        root.viewTreeObserver.addOnGlobalLayoutListener {
            if (!root.isAttachedToWindow) return@addOnGlobalLayoutListener
            root.getWindowVisibleDisplayFrame(vis)
            val full = root.rootView.height
            apply(maxOf(probed, (full - vis.bottom).takeIf { it > root.context.dpi(80) } ?: 0))
        }
        // ab 3.4.6rc4: Android 8–10 verkleinert den sichtbaren Bereich eines Vollbild-Dialogs nicht (X2: Tastatur lag über
        // dem Blatt). Die Messung über [probe] ergibt Tastatur und eingeblendete Navigationsleiste.
        root.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            var pw: android.widget.PopupWindow? = null
            override fun onViewAttachedToWindow(v: android.view.View) {
                pw = probe(v) { bottom -> val loc = IntArray(2); v.getLocationOnScreen(loc); probed = (loc[1] + v.height - bottom).coerceAtLeast(0); apply(probed) }
            }
            override fun onViewDetachedFromWindow(v: android.view.View) { runCatching { pw?.dismiss() }; pw = null }
        })
    }

    /**
     * ab 3.4.6rc4: Unterkante des Bereichs über der Tastatur (Bildschirmkoordinaten). Vollbildfenster werden von Android
     * nicht verkleinert und bekommen je nach Version keine Tastatur-Insets; ein unsichtbares Fenster ohne Breite mit
     * adjustResize wird dagegen verkleinert. Rückruf bei jeder Änderung; das Fenster schließt der Aufrufer.
     */
    private fun probe(anchor: android.view.View, onBottom: (Int) -> Unit): android.widget.PopupWindow {
        val v = android.view.View(anchor.context)
        val pw = android.widget.PopupWindow(v, 0, android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply {
            softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            inputMethodMode = android.widget.PopupWindow.INPUT_METHOD_NEEDED
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            isTouchable = false; isFocusable = false
        }
        val r = Rect()
        v.viewTreeObserver.addOnGlobalLayoutListener {
            if (!v.isAttachedToWindow || !anchor.isAttachedToWindow) return@addOnGlobalLayoutListener
            v.getWindowVisibleDisplayFrame(r); onBottom(r.bottom)
        }
        anchor.post { if (anchor.isAttachedToWindow && anchor.windowToken != null && !pw.isShowing) runCatching { pw.showAtLocation(anchor, android.view.Gravity.NO_GRAVITY, 0, 0) } }
        return pw
    }

    /**
     * ab 3.4.6rc4: Textfeld in einer Karte (nicht im Popup) über die Tastatur holen. Im Vollbild schiebt Android nichts
     * hoch; deshalb bekommt die nächste scrollbare Elternansicht unten Platz in Tastaturhöhe und rollt das Feld frei.
     * Mit dem Fokus verschwindet der Platz wieder. Aufruf aus dem Fokus-Rückruf des Felds.
     */
    private val padded = java.util.WeakHashMap<android.view.ViewGroup, Int>()
    private val probes = java.util.WeakHashMap<android.view.View, android.widget.PopupWindow>()

    fun reveal(f: android.view.View, has: Boolean) {
        val scroller = generateSequence(f.parent) { it.parent }.filterIsInstance<android.view.ViewGroup>()
            .firstOrNull { it is android.widget.ScrollView || it.canScrollVertically(1) || it.canScrollVertically(-1) }
            ?: return
        probes.remove(f)?.let { runCatching { it.dismiss() } }
        if (!has) {
            padded.remove(scroller)?.let { scroller.setPadding(scroller.paddingLeft, scroller.paddingTop, scroller.paddingRight, it) }
            return
        }
        val vis = Rect()
        var last = -1
        fun check(probeBottom: Int?) {
            if (!f.isAttachedToWindow || !f.hasFocus()) return
            val screenH = f.rootView.let { val l = IntArray(2); it.getLocationOnScreen(l); l[1] + it.height }
            val inset = if (android.os.Build.VERSION.SDK_INT >= 30) f.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
                else { f.getWindowVisibleDisplayFrame(vis); screenH - vis.bottom }
            val ime = maxOf(inset, probeBottom?.let { screenH - it } ?: 0).takeIf { it > f.context.dpi(80) } ?: 0
            if (ime == 0 || ime == last) return
            last = ime
            val base = padded.getOrPut(scroller) { scroller.clipToPadding = false; scroller.paddingBottom }
            scroller.setPadding(scroller.paddingLeft, scroller.paddingTop, scroller.paddingRight, base + ime)
            scroller.post {
                val loc = IntArray(2); f.getLocationOnScreen(loc)
                val over = loc[1] + f.height - (screenH - ime - f.context.dpi(12))
                if (over > 0) scroller.scrollBy(0, over)
                Dictate.reposition()
            }
        }
        probes[f] = probe(f) { check(it) }
        f.postDelayed({ check(null) }, 300)
    }

    /** IME-Aktion „Fertig“ (ohne eigene Behandlung): Tastatur schließen. true = verbraucht. */
    fun done(f: EditText, actionId: Int): Boolean {
        if (actionId != EditorInfo.IME_ACTION_DONE) return false
        hide(f); return true
    }
}
