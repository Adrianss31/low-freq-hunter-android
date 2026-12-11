package io.github.adrianss31.lowfreqhunter.dsp

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Port di bandDb/dominantHz da js/audio.js della PWA. */
object Bands {

    /** Potenza integrata di banda in dBFS (somma delle potenze lineari dei bin). */
    fun bandDb(spec: FloatArray, binHz: Double, lo: Double, hi: Double): Double {
        val i0 = max(0, (lo / binHz).roundToInt())
        val i1 = min(spec.size - 1, (hi / binHz).roundToInt())
        var p = 0.0
        for (i in i0..i1) p += 10.0.pow(spec[i] / 10.0)
        return 10.0 * log10(p + 1e-12)
    }

    /**
     * Prominenza tonale della banda (dB): picco del bin più forte in `lo..hi`
     * meno la mediana dei bin nelle due spalle laterali.
     *
     * Un tono puro stretto (es. 100 Hz) ottiene prominenza alta (+10…+25 dB);
     * un rumore broadband (auto, passi, vento) alza banda e spalle insieme
     * restando vicino a 0…3 dB.
     */
    fun bandProminenceDb(spec: FloatArray, binHz: Double, lo: Double, hi: Double): Double {
        if (spec.isEmpty() || binHz <= 0.0) return 0.0
        val i0 = max(1, (lo / binHz).roundToInt())
        val i1 = min(spec.size - 1, (hi / binHz).roundToInt())
        if (i0 > i1) return 0.0
        var peak = Double.NEGATIVE_INFINITY
        for (i in i0..i1) if (spec[i] > peak) peak = spec[i].toDouble()
        if (!peak.isFinite()) return 0.0

        val guardBins = max(2, (2.0 / binHz).roundToInt())
        val spanBins = max(4, ((hi - lo) / binHz).roundToInt())
        val lEnd = i0 - guardBins
        val lStart = max(1, lEnd - spanBins + 1)
        val rStart = i1 + guardBins
        val rEnd = min(spec.size - 1, rStart + spanBins - 1)

        val shoulders = ArrayList<Double>(spanBins * 2)
        if (lStart <= lEnd) for (i in lStart..lEnd) shoulders.add(spec[i].toDouble())
        if (rStart <= rEnd) for (i in rStart..rEnd) shoulders.add(spec[i].toDouble())
        if (shoulders.isEmpty()) return 0.0
        shoulders.sort()
        val m = shoulders.size / 2
        val med = if (shoulders.size % 2 == 1) shoulders[m] else 0.5 * (shoulders[m - 1] + shoulders[m])
        return (peak - med).coerceAtLeast(0.0)
    }

    /** Bin più forte nell'intervallo: ritorna (frequenza Hz, livello dB). */
    fun dominantHz(spec: FloatArray, binHz: Double, lo: Double, hi: Double): Pair<Double, Double> {
        val i0 = max(1, (lo / binHz).roundToInt())
        val i1 = min(spec.size - 1, (hi / binHz).roundToInt())
        var maxV = Double.NEGATIVE_INFINITY
        var maxI = i0
        for (i in i0..i1) {
            if (spec[i] > maxV) {
                maxV = spec[i].toDouble()
                maxI = i
            }
        }
        // interpolazione parabolica sui dB dei bin adiacenti: senza, la stima
        // procede a gradini di binHz anche quando il tono è fermo tra due bin
        var freq = maxI * binHz
        if (maxI in (i0 + 1) until i1) {
            val a = spec[maxI - 1].toDouble()
            val c = spec[maxI + 1].toDouble()
            val denom = a - 2.0 * maxV + c
            if (kotlin.math.abs(denom) > 1e-9) {
                val delta = (0.5 * (a - c) / denom).coerceIn(-0.5, 0.5)
                freq = (maxI + delta) * binHz
            }
        }
        return Pair(freq, maxV)
    }
}
