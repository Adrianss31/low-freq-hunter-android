package io.github.adrianss31.lowfreqhunter.engine

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Rileva rumori "pulsanti": raffiche brevi sopra soglia (qualche secondo o
 * frazione), irregolari o periodiche, troppo corte perché la macchina a stati
 * le registri (che richiede minOnS secondi continuativi).
 *
 * Lavora a rate spettro (~4/s) sui livelli istantanei, NON sulle medie al
 * secondo: una raffica da mezzo secondo diluita nella media rischia di non
 * superare mai la soglia.
 *
 * Oltre a durata, picco e media, memorizza in [EventData.metaJson] un
 * [PulseMeta] con conteggio raffiche, periodo mediano, jitter e duty cycle.
 *
 * Kotlin puro, testabile su JVM con clock finto.
 */
class PulseDetector(
    val band: String,
    private val maxBurstS: Double,
    private val minBursts: Int = MIN_BURSTS,
    private val windowS: Double = WINDOW_S,
    private val closeGapS: Double = CLOSE_GAP_S,
) {
    companion object {
        const val MIN_BURSTS = 3
        const val WINDOW_S = 90.0
        const val CLOSE_GAP_S = 45.0
        private val json = Json { encodeDefaults = false }
    }

    private class Burst(val start: Double) {
        var end = start
        var peak = Double.NEGATIVE_INFINITY
        var powerSum = 0.0
        var powerN = 0
    }

    // run sopra soglia in corso
    private var run: Burst? = null
    private var runLong = false            // già oltre maxBurstS: non è una raffica

    // raffiche recenti in attesa che l'episodio si apra (finestra scorrevole)
    private val bursts = ArrayDeque<Burst>()

    // episodio pulsante aperto
    private var epStart: Double? = null
    private var epPeak = Double.NEGATIVE_INFINITY
    private var epPowerSum = 0.0
    private var epPowerN = 0
    private var lastBurstEnd = 0.0
    private val epBurstStarts = ArrayList<Double>()
    private val epBurstDurs = ArrayList<Double>()

    /**
     * Avanza di un passo (un livello istantaneo). Ritorna l'evento pulsante
     * chiuso se questo passo lo chiude, altrimenti null.
     */
    fun step(
        level: Double,
        thrOn: Double,
        hystDb: Double,
        tS: Double,
        prominenceDb: Double = Double.POSITIVE_INFINITY,
        minPromDb: Double = 0.0,
    ): EventData? {
        val thrOff = thrOn - hystDb
        val promOn = minPromDb <= 0.0 || prominenceDb >= minPromDb
        val promKeep = minPromDb <= 0.0 || prominenceDb >= maxOf(0.0, minPromDb - minOf(1.5, hystDb))
        val r = run
        if (r == null) {
            if (level >= thrOn && promOn) {
                run = Burst(tS).also {
                    it.peak = level
                    it.powerSum = 10.0.pow(level / 10.0)
                    it.powerN = 1
                }
                runLong = false
            }
        } else if (level >= thrOff && promKeep) {
            r.end = tS
            if (level > r.peak) r.peak = level
            r.powerSum += 10.0.pow(level / 10.0)
            r.powerN++
            if (tS - r.start >= maxBurstS) runLong = true
        } else {
            if (!runLong) commitBurst(r)
            run = null
        }

        if (epStart == null) {
            // finestra scorrevole: le raffiche vecchie non contano più
            while (bursts.isNotEmpty() && bursts.first().end < tS - windowS) bursts.removeFirst()
            maybeOpen()
        }

        // chiusura: silenzio prolungato dopo l'ultima raffica
        if (epStart != null && run == null && tS - lastBurstEnd >= closeGapS) {
            return close()
        }
        return null
    }

    /** Chiusura forzata (stop sessione o gap di monitoraggio). */
    fun flush(): EventData? {
        run?.let { if (!runLong) commitBurst(it) }
        run = null
        if (epStart == null) maybeOpen()   // l'ultima raffica può completare il minimo
        val ev = if (epStart != null) close() else null
        reset()
        return ev
    }

    private fun maybeOpen() {
        if (bursts.size < minBursts) return
        epStart = bursts.first().start
        for (b in bursts) absorb(b)
        bursts.clear()
    }

    private fun commitBurst(b: Burst) {
        lastBurstEnd = b.end
        if (epStart != null) absorb(b) else bursts.addLast(b)
    }

    private fun absorb(b: Burst) {
        if (b.peak > epPeak) epPeak = b.peak
        epPowerSum += b.powerSum
        epPowerN += b.powerN
        epBurstStarts.add(b.start)
        // durata minima 0.25 s (un passo) per evitare 0.0 su singoli frame
        epBurstDurs.add(maxOf(0.25, b.end - b.start + 0.25))
    }

    private fun median(xs: List<Double>): Double? {
        if (xs.isEmpty()) return null
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else 0.5 * (s[m - 1] + s[m])
    }

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    private fun buildMeta(): String {
        val n = epBurstStarts.size
        if (n <= 0) return "{}"
        val intervals = if (n >= 2) (1 until n).map { epBurstStarts[it] - epBurstStarts[it - 1] } else emptyList()
        val medPeriod = median(intervals)
        val jitter = if (intervals.size >= 2) {
            val mean = intervals.average()
            sqrt(intervals.sumOf { (it - mean) * (it - mean) } / intervals.size)
        } else null
        val medOn = median(epBurstDurs)
        val duty = if (medOn != null && medPeriod != null && medPeriod > 0.0) {
            (medOn / medPeriod * 100.0).coerceIn(0.0, 100.0)
        } else null
        return json.encodeToString(
            PulseMeta(
                burstCount = n,
                medianPeriodS = medPeriod?.let(::round2),
                periodJitterS = jitter?.let(::round2),
                medianOnS = medOn?.let(::round2),
                dutyCyclePct = duty?.let { (it * 10.0).roundToInt() / 10.0 },
            ),
        )
    }

    private fun close(): EventData {
        val start = epStart ?: lastBurstEnd
        val avg = if (epPowerN > 0) 10.0 * log10(epPowerSum / epPowerN + 1e-12) else null
        val ev = EventData(
            band = band,
            startT = start.toLong(),
            endT = lastBurstEnd.toLong(),
            durationS = (lastBurstEnd - start).toLong(),
            peakDb = if (epPeak.isFinite()) epPeak else null,
            avgDb = avg,
            kind = EventKind.PULSE,
            metaJson = buildMeta(),
        )
        reset()
        return ev
    }

    private fun reset() {
        run = null
        runLong = false
        bursts.clear()
        epStart = null
        epPeak = Double.NEGATIVE_INFINITY
        epPowerSum = 0.0
        epPowerN = 0
        lastBurstEnd = 0.0
        epBurstStarts.clear()
        epBurstDurs.clear()
    }
}
