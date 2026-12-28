package io.github.chochb.hapanel

import android.animation.ValueAnimator
import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout

/**
 * ab 3.4.6rc2: pulsierender Bildschirmrand für Mitteilungen mit data.edge_glow (z. B. Ende eines Sprach-Timers),
 * gleiche Zeichnung wie der Leuchtrand des Sprachassistenten. Nicht antippbar; weg, sobald die Mitteilung weg ist.
 */
object EdgeAlert {
    private var root: FrameLayout? = null
    private var edge: VoiceOverlay.EdgeView? = null
    private var anim: ValueAnimator? = null
    private var color = 0

    fun show(a: Activity, c: Int) {
        val r = root?.takeIf { it.context === a } ?: run {
            root?.let { (it.parent as? ViewGroup)?.removeView(it) }
            FrameLayout(a).apply { isClickable = false; isFocusable = false }.also { f ->
                val e = VoiceOverlay.EdgeView(a)
                f.addView(e, FrameLayout.LayoutParams(-1, -1))
                (a.window.decorView as ViewGroup).addView(f, FrameLayout.LayoutParams(-1, -1))
                root = f; edge = e; anim?.cancel(); anim = null
                Probe.mark(f, "notify.edge")
            }
        }
        (r.parent as? ViewGroup)?.let { p -> if (p.indexOfChild(r) != p.childCount - 1) r.bringToFront() }
        r.visibility = View.VISIBLE
        if (c != color) { color = c; edge?.set(VoiceOverlay.Phase.LISTEN, c) }
        if (anim == null) anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { v -> edge?.tick(v.animatedValue as Float) }
            start()
        }
    }

    fun hide() {
        anim?.cancel(); anim = null; color = 0
        root?.visibility = View.GONE
    }
}
