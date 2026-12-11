package io.github.adrianss31.lowfreqhunter.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import io.github.adrianss31.lowfreqhunter.data.SessionBundle
import io.github.adrianss31.lowfreqhunter.engine.Channels
import io.github.adrianss31.lowfreqhunter.engine.EventData
import io.github.adrianss31.lowfreqhunter.engine.Palette
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Timeline del foglio sessione come bitmap (disegnata una volta fuori dal
 * main thread): curve dei livelli per banda con auto-range verticale
 * (massimo per pixel, così i picchi brevi restano visibili), soglie
 * tratteggiate, interruzioni in arancio, corsie degli eventi sotto, note in
 * bianco.
 */
object SessionRender {

    private const val BG = 0xFF10100E.toInt()
    private const val PAPER = 0xFFEFECE3.toInt()
    private const val LANE = 0xFF1D1C19.toInt()
    private const val ORANGE = 0xFFFF5A1F.toInt()

    private fun alpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a * 255).toInt().coerceIn(0, 255) shl 24)

    /** Altezza (px) della zona corsie sotto il grafico. */
    fun lanesH(b: SessionBundle, d: Float) = b.channels.size * 8 * d + 4 * d

    /**
     * Calcola automaticamente un range verticale leggibile (dBFS) per i campioni
     * nella finestra `tLo..tHi`, così anche segnali deboli (−105…−80 dBFS) non
     * restano schiacciati in fondo al grafico.
     */
    fun autoRange(b: SessionBundle, tLo: Long, tHi: Long): Pair<Double, Double> {
        val bands = b.cfg.enabledBands().map { it.id }
        if (b.samples.isEmpty() || bands.isEmpty()) return Pair(-100.0, -50.0)
        val vals = ArrayList<Double>()
        var i = b.samples.binarySearchBy(tLo) { it.t }.let { if (it < 0) -it - 1 else it }
        i = i.coerceIn(0, b.samples.size)
        val stride = maxOf(1, b.samples.size / 1200)
        while (i < b.samples.size && b.samples[i].t <= tHi) {
            val lv = b.levels[i]
            for (id in bands) lv[id]?.takeIf { it.isFinite() }?.let { vals.add(it) }
            i += stride
        }
        if (vals.isEmpty()) return Pair(-100.0, -50.0)
        vals.sort()
        val p02 = vals[((vals.size - 1) * 0.02).toInt()]
        val p99 = vals[((vals.size - 1) * 0.99).toInt()]
        var lo = (floor((p02 - 4.0) / 5.0) * 5.0).coerceIn(-115.0, -35.0)
        var hi = (ceil((p99 + 4.0) / 5.0) * 5.0).coerceIn(-90.0, -5.0)
        if (hi - lo < 25.0) {
            val mid = (hi + lo) / 2.0
            lo = (floor((mid - 12.5) / 5.0) * 5.0).coerceIn(-115.0, -35.0)
            hi = (lo + 25.0).coerceAtMost(-5.0)
        }
        return Pair(lo, hi)
    }

    fun timeline(
        b: SessionBundle,
        wPx: Int,
        hPx: Int,
        d: Float,
        tLo: Long,
        tHi: Long,
        dbLo: Double = -80.0,
        dbHi: Double = -50.0,
        overrideBandEvents: Pair<String, List<EventData>>? = null,
        overrideThr: Pair<String, Double>? = null,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(wPx.coerceAtLeast(1), hPx.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(BG)
        val w = wPx.toFloat()
        val h = hPx.toFloat()
        val ph = h - lanesH(b, d)
        val span = maxOf(1L, tHi - tLo).toFloat()
        fun x(t: Long) = (t - tLo) / span * w
        fun y(v: Double) = (ph - (v.coerceIn(dbLo, dbHi) - dbLo) / (dbHi - dbLo) * ph).toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // griglia dinamica ogni 10 dB + etichette discrete sul lato sinistro
        val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = alpha(PAPER, 0.35f)
            textSize = 8.5f * d
            typeface = Typefaces.mono
        }
        var gv = ceil(dbLo / 10.0) * 10.0
        while (gv < dbHi) {
            if (gv > dbLo + 2.0 && gv < dbHi - 2.0) {
                val gy = y(gv)
                p.color = alpha(PAPER, 0.06f)
                c.drawRect(0f, gy, w, gy + 1f, p)
                c.drawText("${gv.toInt()}", 3f * d, gy - 2f * d, txtP)
            }
            gv += 10.0
        }

        // soglie tratteggiate
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f * d
        p.pathEffect = DashPathEffect(floatArrayOf(2 * d, 3 * d), 0f)
        for (band in b.cfg.enabledBands()) {
            val thr = if (overrideThr?.first == band.id) overrideThr.second else band.thr
            if (thr < dbLo || thr > dbHi) continue
            p.color = if (overrideThr?.first == band.id) alpha(ORANGE, 0.85f) else alpha(PAPER, 0.3f)
            c.drawLine(0f, y(thr), w, y(thr), p)
        }
        p.pathEffect = null
        p.style = Paint.Style.FILL

        // interruzioni
        p.color = alpha(ORANGE, 0.25f)
        for (g in b.gaps) {
            if (g.endT < tLo || g.startT > tHi) continue
            c.drawRect(x(g.startT), 0f, maxOf(x(g.startT) + 2f, x(g.endT)), ph, p)
        }

        // curve: massimo per pixel
        val n = wPx.coerceAtLeast(1)
        val samples = b.samples
        var i0 = samples.binarySearchBy(tLo) { it.t }.let { if (it < 0) -it - 1 else it }
        i0 = i0.coerceIn(0, maxOf(0, samples.size - 1))
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.2f * d
        p.strokeJoin = Paint.Join.ROUND
        val chans = b.cfg.enabledBands().map { it.id } + if (b.cfg.vib.enabled) listOf(Channels.VIB) else emptyList()
        for (ch in chans) {
            val mx = FloatArray(n) { Float.NaN }
            var i = i0
            while (i < samples.size && samples[i].t <= tHi) {
                val s = samples[i]
                val v = if (ch == Channels.VIB) s.vibDb else b.levels[i][ch]
                if (v != null && v.isFinite()) {
                    val px = x(s.t).toInt().coerceIn(0, n - 1)
                    val f = v.toFloat()
                    if (mx[px].isNaN() || f > mx[px]) mx[px] = f
                }
                i++
            }
            val path = Path()
            var started = false
            var lastPx = -10
            for (px in 0 until n) {
                val v = mx[px]
                if (v.isNaN()) continue
                val yy = y(v.toDouble())
                // un buco di più di qualche pixel resta un buco (niente
                // linee dritte attraverso le interruzioni)
                if (!started || px - lastPx > 4) path.moveTo(px.toFloat(), yy) else path.lineTo(px.toFloat(), yy)
                started = true
                lastPx = px
            }
            p.color = Palette.bandColorInt(ch)
            c.drawPath(path, p)
        }
        p.style = Paint.Style.FILL

        // corsie degli eventi (con supporto alla soglia di revisione)
        b.channels.forEachIndexed { li, ch ->
            val yy = ph + 6 * d + li * 8 * d
            p.color = LANE
            c.drawRect(0f, yy, w, yy + 5 * d, p)
            if (overrideBandEvents?.first == ch) {
                p.color = ORANGE
                for (e in overrideBandEvents.second) {
                    if (e.endT < tLo || e.startT > tHi) continue
                    c.drawRect(x(e.startT), yy, maxOf(x(e.startT) + 2f, x(e.endT)), yy + 5 * d, p)
                }
            } else {
                p.color = Palette.bandColorInt(ch)
                for (e in b.events) {
                    if (e.band != ch || e.endT < tLo || e.startT > tHi) continue
                    c.drawRect(x(e.startT), yy, maxOf(x(e.startT) + 2f, x(e.endT)), yy + 5 * d, p)
                }
            }
        }

        // note e marker
        p.color = 0xFFFFFFFF.toInt()
        for (m in b.markers) {
            if (m.t < tLo || m.t > tHi) continue
            c.drawRect(x(m.t), 0f, x(m.t) + 1.5f * d, ph, p)
        }
        return bmp
    }
}
