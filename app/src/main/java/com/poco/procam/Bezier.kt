package com.poco.procam

import android.graphics.PointF
import java.util.Locale

/** Kurva easing cubic-bezier seperti CSS: titik kontrol P1 (x1,y1) dan P2 (x2,y2). */
class Bezier(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {

    /** Titik pada kurva parametrik untuk t di 0..1. */
    fun pointAt(t: Float): PointF {
        val u = 1f - t
        val a = 3f * u * u * t
        val b = 3f * u * t * t
        val c = t * t * t
        return PointF(a * x1 + b * x2 + c, a * y1 + b * y2 + c)
    }

    /** Progres tereasing untuk progres waktu [p] (0..1). */
    fun ease(p: Float): Float {
        if (p <= 0f) return 0f
        if (p >= 1f) return 1f
        var lo = 0f
        var hi = 1f
        repeat(24) {
            val m = (lo + hi) / 2f
            if (pointAt(m).x < p) lo = m else hi = m
        }
        return pointAt((lo + hi) / 2f).y
    }

    /** Kemiringan kurva (kecepatan relatif) di [p]. */
    fun slope(p: Float): Float {
        val a = (p - 0.02f).coerceAtLeast(0f)
        val b = (p + 0.02f).coerceAtMost(1f)
        return (ease(b) - ease(a)) / (b - a)
    }

    fun sameAs(o: Bezier, eps: Float = 0.02f): Boolean =
        kotlin.math.abs(x1 - o.x1) < eps && kotlin.math.abs(y1 - o.y1) < eps &&
            kotlin.math.abs(x2 - o.x2) < eps && kotlin.math.abs(y2 - o.y2) < eps

    override fun toString(): String = String.format(Locale.US, "%.3f,%.3f,%.3f,%.3f", x1, y1, x2, y2)

    companion object {
        val DEFAULT = Bezier(0.45f, 0f, 0.55f, 1f)

        fun parse(s: String): Bezier = try {
            val p = s.split(",").map { it.trim().toFloat() }
            Bezier(p[0].coerceIn(0f, 1f), p[1].coerceIn(0f, 1f), p[2].coerceIn(0f, 1f), p[3].coerceIn(0f, 1f))
        } catch (_: Exception) {
            DEFAULT
        }
    }
}
