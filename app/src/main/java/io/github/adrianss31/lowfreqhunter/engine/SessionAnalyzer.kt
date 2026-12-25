package io.github.adrianss31.lowfreqhunter.engine

import io.github.adrianss31.lowfreqhunter.dsp.ImpactDetector
import kotlinx.serialization.Serializable
import java.time.Instant
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Analisi automatica post-sessione sui campioni 1 Hz (indipendente dalle
 * soglie configurate dall'utente):
 *  - statistiche per banda (inclusa prominenza tonale p50/p95) e rilevamento
 *    bimodalità ON/OFF (soglia automatica),
 *  - segmentazione filtrata per prominenza tonale (quando disponibile) per
 *    evitare falsi positivi da rumore diurno a larga banda,
 *  - rilevamento di cicli periodici con pause/inversioni (es. 102 s ON ->
 *    4 s OFF -> 10 s ON -> 4 s OFF ogni 121 s),
 *  - estrazione di fasi continue, brevi interruzioni e treni di impulsi brevi
 *    con regressione lineare sui centroidi energetici (periodo, jitter, duty
 *    cycle, profilo phase-folded cross-banda),
 *  - rilevamento di baseline shift sincronizzati su bande secondarie,
 *  - clustering della frequenza dominante (armoniche di rete 50/100/150/200 Hz
 *    vs scorrimento motore bipolare vs rumore di fondo diffuso),
 *  - rivalutazione retroattiva di soglia/prominenza per la UI di revisione.
 *
 * Kotlin puro: testabile su JVM.
 */
object SessionAnalyzer {

    data class Sample(
        val t: Long,
        val lv: Map<String, Double>,
        val ref: Double,
        val domHz: Double,
        val vibDb: Double? = null,
        val prom: Map<String, Double> = emptyMap(),
        val subDb: Double? = null,
        val highDb: Double? = null,
        val crestDb: Double? = null,
    )

    @Serializable
    data class SteadyEpisode(
        val startUtc: String,
        val endUtc: String,
        val startT: Long,
        val endT: Long,
        val durationS: Long,
        val medianDb: Double,
        val peakDb: Double,
        val medianPromDb: Double? = null,
        val medianDomHz: Double? = null,
    )

    @Serializable
    data class PulseTrain(
        val startUtc: String,
        val endUtc: String,
        val startT: Long,
        val endT: Long,
        val spanS: Long,
        val pulseCount: Int,
        val exactPeriodS: Double,
        val periodJitterS: Double,
        val medianOnS: Double,
        val medianOffS: Double,
        val dutyCyclePct: Double,
        /** "clocked" (jitter < 0.35 s) | "quasi_periodic" (< 1.5 s) | "irregular" */
        val regularity: String,
        val onMedianDb: Double,
        val offMedianDb: Double,
        val onMedianPromDb: Double? = null,
        /** Differenza ON - OFF (dB) misurata in sincronia sugli impulsi per ogni banda. */
        val crossBandDeltaDb: Map<String, Double>,
    )

    /**
     * Ciclo periodico costituito da lunghe fasi ON (>= 20 s) interrotte a
     * intervalli regolari da brevi pause o sequenze di inversione
     * (es. 102 s ON -> 4 s OFF -> 10 s ON -> 4 s OFF, periodo 121 s).
     */
    @Serializable
    data class PeriodicCycle(
        val startUtc: String,
        val endUtc: String,
        val startT: Long,
        val endT: Long,
        val spanS: Long,
        val cycleCount: Int,
        val periodS: Double,
        val periodJitterS: Double,
        val medianLongOnS: Double,
        val medianPauseS: Double,
        val reversalPulseS: Double? = null,
        val regularity: String,
        val onMedianDb: Double,
        val offMedianDb: Double,
        val onMedianPromDb: Double? = null,
    )

    @Serializable
    data class Glitch(
        val startUtc: String,
        val endUtc: String,
        val startT: Long,
        val endT: Long,
        val durationS: Long,
        val description: String,
    )

    @Serializable
    data class BandAnalysis(
        val id: String,
        val label: String,
        val centerHz: Double,
        val widthHz: Double,
        val configuredThresholdDb: Double,
        val sampleCount: Int,
        val p10Db: Double,
        val p50Db: Double,
        val p90Db: Double,
        val p95Db: Double,
        val p99Db: Double,
        val maxDb: Double,
        val dynamicRangeDb: Double,
        val promP50Db: Double? = null,
        val promP95Db: Double? = null,
        val bimodal: Boolean,
        val offMedianDb: Double? = null,
        val onMedianDb: Double? = null,
        val separationDb: Double? = null,
        val autoThresholdDb: Double? = null,
        val steadyEpisodes: List<SteadyEpisode> = emptyList(),
        val periodicCycles: List<PeriodicCycle> = emptyList(),
        val pulseTrains: List<PulseTrain> = emptyList(),
        val glitches: List<Glitch> = emptyList(),
    )

    @Serializable
    data class BaselineShift(
        val bandId: String,
        val bandLabel: String,
        val triggerBandId: String,
        val triggerBandLabel: String,
        val transitionUtc: String,
        val transitionT: Long,
        val beforeMedianDb: Double,
        val afterMedianDb: Double,
        val deltaDb: Double,
    )

    @Serializable
    data class FreqCluster(
        val centerHz: Double,
        val meanHz: Double,
        val stdHz: Double,
        val count: Int,
        val pct: Double,
        /** Se agganciato a 50/100/150/200 Hz (|mean - k*50| <= 0.35 e std <= 0.25). */
        val mainsHarmonicHz: Int? = null,
        /** True se dispersione ampia (tipica del rumore di fondo, non di un tono stretto). */
        val diffuse: Boolean,
    )

    @Serializable
    data class ImpactHourSummary(
        val hourUtc: String,
        val startT: Long,
        val footstepWalks: Int,
        val totalWalkSteps: Int,
        val heavyImpacts: Int,
        val structuralThuds: Int,
        val scrapeDrags: Int,
        val inRoomNoises: Int,
        val slowRumbles: Int,
        val maxPeakSubDb: Double? = null,
    )

    @Serializable
    data class ImpactAnalysis(
        /** "realtime_20ms" (ImpactDetector sub-secondo) | "fallback_1hz" (sessioni storiche pre-v1.5). */
        val source: String,
        val totalDetected: Int,
        val footstepWalks: Int,
        val totalWalkSteps: Int,
        val inRoomWalks: Int,
        val heavyImpacts: Int,
        val structuralThuds: Int,
        val scrapeDrags: Int,
        val inRoomNoises: Int,
        val tonalSurgesFiltered: Int,
        val slowRumbles: Int,
        val estimatedSlabResonanceHz: Double? = null,
        val medianExternalSlabDeltaDb: Double? = null,
        val medianInRoomSlabDeltaDb: Double? = null,
        val hourlyBreakdown: List<ImpactHourSummary> = emptyList(),
        val topExternalEvents: List<ImpactDetector.ImpactEvent> = emptyList(),
    )

    @Serializable
    data class SessionAnalysis(
        val sampleCount: Int,
        val durationS: Long,
        val bands: List<BandAnalysis>,
        val baselineShifts: List<BaselineShift>,
        val dominantClusters: List<FreqCluster>,
        val summaryBullets: List<String>,
        val impactAnalysis: ImpactAnalysis? = null,
    )

    private const val MIN_TONAL_PROM_DB = 6.0
    private const val MAX_STEADY_PER_BAND = 24
    private const val MAX_CYCLES_PER_BAND = 8
    private const val MAX_TRAINS_PER_BAND = 12
    private const val MAX_GLITCHES_PER_BAND = 16
    private const val MAX_SHIFTS = 12
    private const val MAX_SUMMARY_BULLETS = 20

    private fun iso(t: Long) = Instant.ofEpochSecond(t).toString()
    private fun r1(v: Double) = (v * 10.0).roundToInt() / 10.0
    private fun r2(v: Double) = (v * 100.0).roundToInt() / 100.0

    private fun quantileSorted(s: DoubleArray, q: Double): Double {
        if (s.isEmpty()) return Double.NaN
        val pos = ((s.size - 1) * q).coerceIn(0.0, (s.size - 1).toDouble())
        val lo = pos.toInt()
        val hi = minOf(s.size - 1, lo + 1)
        val frac = pos - lo
        return s[lo] * (1.0 - frac) + s[hi] * frac
    }

    private fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return Double.NaN
        val a = xs.toDoubleArray()
        a.sort()
        return quantileSorted(a, 0.5)
    }

    /**
     * Soglia ottimale 1D (Otsu su istogramma a passo 0.5 dB) per rilevare stati
     * binari ON/OFF ben separati anche quando la soglia configurata è sbagliata.
     */
    private fun detectBimodal(sorted: DoubleArray): Triple<Double, Double, Double>? {
        if (sorted.size < 30) return null
        val lo = quantileSorted(sorted, 0.01)
        val hi = quantileSorted(sorted, 0.99)
        if (hi - lo < 6.0) return null
        val step = 0.5
        val nBins = ((hi - lo) / step).toInt().coerceIn(12, 200)
        val hist = IntArray(nBins)
        for (v in sorted) {
            val b = ((v - lo) / (hi - lo) * (nBins - 1)).toInt().coerceIn(0, nBins - 1)
            hist[b]++
        }
        val total = sorted.size.toDouble()
        var sumAll = 0.0
        for (i in 0 until nBins) sumAll += i * hist[i]
        var wB = 0.0
        var sumB = 0.0
        var bestVar = -1.0
        var bestBin = -1
        for (i in 0 until nBins - 1) {
            wB += hist[i]
            if (wB < maxOf(5.0, total * 0.03)) continue
            val wF = total - wB
            if (wF < maxOf(5.0, total * 0.03)) break
            sumB += i * hist[i]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > bestVar) {
                bestVar = between
                bestBin = i
            }
        }
        if (bestBin < 0) return null
        val thr = lo + (bestBin + 0.5) / nBins * (hi - lo)
        val lowList = ArrayList<Double>()
        val highList = ArrayList<Double>()
        for (v in sorted) if (v < thr) lowList.add(v) else highList.add(v)
        if (lowList.size < 5 || highList.size < 5) return null
        val offMed = median(lowList)
        val onMed = median(highList)
        val sep = onMed - offMed
        val lowArr = lowList.toDoubleArray().also { it.sort() }
        val highArr = highList.toDoubleArray().also { it.sort() }
        val lowIqr = quantileSorted(lowArr, 0.75) - quantileSorted(lowArr, 0.25)
        val highIqr = quantileSorted(highArr, 0.75) - quantileSorted(highArr, 0.25)
        if (sep < 6.0 || sep < 1.6 * (lowIqr + highIqr)) return null
        return Triple(offMed, onMed, (offMed + onMed) / 2.0)
    }

    private data class Seg(
        val isOn: Boolean,
        val startIdx: Int,
        val endIdx: Int, // inclusive
        val startT: Long,
        val endT: Long,
    ) {
        val durationS: Long get() = endT - startT + 1
    }

    fun analyze(
        samples: List<Sample>,
        cfg: EngineCfg,
        impacts: List<ImpactDetector.ImpactEvent> = emptyList(),
    ): SessionAnalysis {
        if (samples.isEmpty() && impacts.isEmpty()) {
            return SessionAnalysis(0, 0, emptyList(), emptyList(), emptyList(), emptyList(), null)
        }
        val durationS = if (samples.size >= 2) maxOf(0L, samples.last().t - samples.first().t) else 0L
        val bands = cfg.enabledBands()
        val bandResults = ArrayList<BandAnalysis>()
        val transitionCandidates = ArrayList<Triple<String, String, Long>>() // bandId, label, endT

        for (b in bands) {
            val vals = ArrayList<Double>(samples.size)
            val proms = ArrayList<Double>(samples.size)
            for (s in samples) {
                s.lv[b.id]?.takeIf { it.isFinite() }?.let { vals.add(it) }
                s.prom[b.id]?.takeIf { it.isFinite() }?.let { proms.add(it) }
            }
            if (vals.isEmpty()) continue
            val sorted = vals.toDoubleArray().also { it.sort() }
            val p10 = quantileSorted(sorted, 0.10)
            val p50 = quantileSorted(sorted, 0.50)
            val p90 = quantileSorted(sorted, 0.90)
            val p95 = quantileSorted(sorted, 0.95)
            val p99 = quantileSorted(sorted, 0.99)
            val maxV = sorted.last()
            val dyn = p95 - p10

            val hasProm = proms.size >= maxOf(10, vals.size / 3)
            val promSorted = if (hasProm) proms.toDoubleArray().also { it.sort() } else DoubleArray(0)
            val promP50 = if (hasProm) quantileSorted(promSorted, 0.50) else null
            val promP95 = if (hasProm) quantileSorted(promSorted, 0.95) else null

            // Se abbiamo la prominenza e la banda non è mai tonale (p95 < 6 dB), non è un tono
            val tonalBand = !hasProm || (promP95 != null && promP95 >= MIN_TONAL_PROM_DB)
            val bi = if (tonalBand) detectBimodal(sorted) else null

            // Soglia di segmentazione automatica: bimodale se trovata, altrimenti p10 + >=6 dB se banda tonale con dinamica netta
            val segThr: Double? = when {
                !tonalBand -> null
                bi != null -> bi.third
                p99 - p10 >= 9.0 -> p10 + maxOf(6.0, (p99 - p10) * 0.45)
                else -> null
            }

            val steady = ArrayList<SteadyEpisode>()
            val cycles = ArrayList<PeriodicCycle>()
            val trains = ArrayList<PulseTrain>()
            val glitches = ArrayList<Glitch>()

            if (segThr != null) {
                val segs = segmentByThreshold(samples, b.id, segThr, usePromGate = hasProm)
                extractPatterns(samples, b, bands, segs, bi?.first ?: p10, hasProm, steady, cycles, trains, glitches)
                for (st in steady) {
                    if (st.durationS >= 60) transitionCandidates.add(Triple(b.id, b.label, st.endT))
                }
                for (cy in cycles) {
                    transitionCandidates.add(Triple(b.id, b.label, cy.endT))
                }
                for (tr in trains) {
                    if (tr.regularity != "irregular" || tr.pulseCount >= 6) {
                        transitionCandidates.add(Triple(b.id, b.label, tr.endT))
                    }
                }
            }

            bandResults.add(
                BandAnalysis(
                    id = b.id,
                    label = b.label,
                    centerHz = b.center,
                    widthHz = b.width,
                    configuredThresholdDb = b.thr,
                    sampleCount = vals.size,
                    p10Db = r2(p10),
                    p50Db = r2(p50),
                    p90Db = r2(p90),
                    p95Db = r2(p95),
                    p99Db = r2(p99),
                    maxDb = r2(maxV),
                    dynamicRangeDb = r2(dyn),
                    promP50Db = promP50?.let(::r1),
                    promP95Db = promP95?.let(::r1),
                    bimodal = bi != null,
                    offMedianDb = bi?.first?.let(::r2),
                    onMedianDb = bi?.second?.let(::r2),
                    separationDb = bi?.let { r2(it.second - it.first) },
                    autoThresholdDb = bi?.third?.let(::r2),
                    steadyEpisodes = steady.sortedByDescending { it.durationS }.take(MAX_STEADY_PER_BAND).sortedBy { it.startT },
                    periodicCycles = cycles.sortedByDescending { it.cycleCount }.take(MAX_CYCLES_PER_BAND).sortedBy { it.startT },
                    pulseTrains = trains.sortedWith(
                        compareBy<PulseTrain> { regRank(it.regularity) }.thenByDescending { it.pulseCount },
                    ).take(MAX_TRAINS_PER_BAND).sortedBy { it.startT },
                    glitches = glitches.take(MAX_GLITCHES_PER_BAND),
                ),
            )
        }

        val shifts = detectBaselineShifts(samples, bands, bandResults, transitionCandidates)
            .sortedByDescending { abs(it.deltaDb) }
            .take(MAX_SHIFTS)
            .sortedBy { it.transitionT }
        val clusters = clusterDominantHz(samples)
        val impactAnalysis = buildImpactAnalysis(samples, impacts)
        val bullets = buildSummary(bandResults, shifts, clusters, impactAnalysis)

        return SessionAnalysis(
            sampleCount = samples.size,
            durationS = durationS,
            bands = bandResults,
            baselineShifts = shifts,
            dominantClusters = clusters,
            summaryBullets = bullets,
            impactAnalysis = impactAnalysis,
        )
    }

    private fun regRank(reg: String): Int = when (reg) {
        "clocked" -> 0
        "quasi_periodic" -> 1
        else -> 2
    }

    /**
     * Segmenta i campioni in ON/OFF con isteresi leggera (1.5 dB) e, quando
     * disponibile, gate di prominenza tonale (MIN_TONAL_PROM_DB per entrare,
     * isteresi -2 dB per restare ON) così il traffico/rumore diurno broadband
     * non genera falsi segmenti ON.
     */
    private fun segmentByThreshold(
        samples: List<Sample>,
        bandId: String,
        thr: Double,
        usePromGate: Boolean,
    ): List<Seg> {
        val out = ArrayList<Seg>()
        var curOn: Boolean? = null
        var startIdx = 0
        var prevIdx = -1
        for (i in samples.indices) {
            val v = samples[i].lv[bandId] ?: continue
            val pr = samples[i].prom[bandId]
            val gap = prevIdx >= 0 && samples[i].t - samples[prevIdx].t > 5
            val on = if (curOn == true && !gap) {
                v >= thr - 1.5 && (!usePromGate || pr == null || pr >= MIN_TONAL_PROM_DB - 2.0)
            } else {
                v >= thr && (!usePromGate || pr == null || pr >= MIN_TONAL_PROM_DB)
            }
            if (curOn == null) {
                curOn = on
                startIdx = i
            } else if (on != curOn || gap) {
                out.add(Seg(curOn, startIdx, prevIdx, samples[startIdx].t, samples[prevIdx].t))
                curOn = on
                startIdx = i
            }
            prevIdx = i
        }
        if (curOn != null && prevIdx >= startIdx) {
            out.add(Seg(curOn, startIdx, prevIdx, samples[startIdx].t, samples[prevIdx].t))
        }
        return out
    }

    private fun extractPatterns(
        samples: List<Sample>,
        band: BandCfg,
        allBands: List<BandCfg>,
        segs: List<Seg>,
        floorDb: Double,
        hasProm: Boolean,
        steadyOut: MutableList<SteadyEpisode>,
        cyclesOut: MutableList<PeriodicCycle>,
        trainsOut: MutableList<PulseTrain>,
        glitchesOut: MutableList<Glitch>,
    ) {
        val claimed = BooleanArray(segs.size)

        // 1. Cicli periodici di fasi lunghe ON (>= 20 s) con brevi pause o inversioni
        //    (es. 102 s ON -> 4 s OFF -> 10 s ON -> 4 s OFF, oppure 102 s ON -> 19 s OFF)
        detectPeriodicCycles(samples, band, segs, hasProm, claimed, cyclesOut)

        // 2. Treni di impulsi brevi (ON 1..12 s, separati da OFF 2..90 s, >= 3 impulsi)
        var i = 0
        while (i < segs.size) {
            val s = segs[i]
            if (!claimed[i] && s.isOn && s.durationS in 1..12) {
                val chain = ArrayList<Int>()
                chain.add(i)
                var j = i
                while (j + 2 < segs.size) {
                    val offSeg = segs[j + 1]
                    val nextOn = segs[j + 2]
                    if (!claimed[j + 1] && !claimed[j + 2] &&
                        !offSeg.isOn && offSeg.durationS in 2..90 &&
                        nextOn.isOn && nextOn.durationS in 1..12
                    ) {
                        chain.add(j + 2)
                        j += 2
                    } else break
                }
                if (chain.size >= 3) {
                    val tr = buildPulseTrain(samples, band, allBands, segs, chain, floorDb, hasProm)
                    if (tr != null) {
                        for (idx in chain) claimed[idx] = true
                        trainsOut.add(tr)
                    }
                    i = j + 1
                    continue
                }
            }
            i++
        }

        // 3. Brevi interruzioni/inversioni isolate tra due fasi continue non parte di un PeriodicCycle
        for (k in segs.indices) {
            if (claimed[k]) continue
            val s = segs[k]
            if (!s.isOn && s.durationS in 2..12) {
                val prevLong = k > 0 && !claimed[k - 1] && segs[k - 1].isOn && segs[k - 1].durationS >= 30
                val nextLong = k + 1 < segs.size && !claimed[k + 1] && segs[k + 1].isOn && segs[k + 1].durationS >= 30
                if (prevLong && nextLong) {
                    glitchesOut.add(
                        Glitch(iso(s.startT), iso(s.endT), s.startT, s.endT, s.durationS, "Breve pausa di ${s.durationS} s in fase continua"),
                    )
                }
                if (prevLong && k + 3 < segs.size &&
                    !claimed[k + 1] && segs[k + 1].isOn && segs[k + 1].durationS in 1..15 &&
                    !claimed[k + 2] && !segs[k + 2].isOn && segs[k + 2].durationS in 2..12 &&
                    !claimed[k + 3] && segs[k + 3].isOn && segs[k + 3].durationS >= 30
                ) {
                    val gStart = s.startT
                    val gEnd = segs[k + 2].endT
                    glitchesOut.add(
                        Glitch(
                            iso(gStart), iso(gEnd), gStart, gEnd, gEnd - gStart + 1,
                            "Interruzione/inversione: ${s.durationS}s OFF → ${segs[k + 1].durationS}s ON → ${segs[k + 2].durationS}s OFF",
                        ),
                    )
                    claimed[k + 1] = true
                }
            }
        }

        // 4. Fasi continue (>= 15 s), fondendo micro-buchi <= 2 s dovuti a rumore istantaneo
        var k = 0
        while (k < segs.size) {
            val s = segs[k]
            if (!s.isOn || claimed[k]) {
                k++
                continue
            }
            var endIdx = s.endIdx
            var endT = s.endT
            var m = k
            while (m + 2 < segs.size &&
                !claimed[m + 1] && !claimed[m + 2] &&
                !segs[m + 1].isOn && segs[m + 1].durationS <= 2 &&
                segs[m + 2].isOn &&
                segs[m + 2].startT - segs[m].endT <= 4
            ) {
                endIdx = segs[m + 2].endIdx
                endT = segs[m + 2].endT
                m += 2
            }
            val dur = endT - s.startT + 1
            if (dur >= 15) {
                val vs = ArrayList<Double>()
                val prs = ArrayList<Double>()
                val doms = ArrayList<Double>()
                for (idx in s.startIdx..endIdx) {
                    samples[idx].lv[band.id]?.let { vs.add(it) }
                    samples[idx].prom[band.id]?.let { prs.add(it) }
                    val d = samples[idx].domHz
                    if (d.isFinite() && d > 0.0) doms.add(d)
                }
                if (vs.isNotEmpty()) {
                    val medProm = if (prs.isNotEmpty()) median(prs) else null
                    // Scarta micro-episodi broadband diurni (< 60 s con prominenza bassa)
                    if (!hasProm || medProm == null || medProm >= MIN_TONAL_PROM_DB || dur >= 120) {
                        steadyOut.add(
                            SteadyEpisode(
                                startUtc = iso(s.startT),
                                endUtc = iso(endT),
                                startT = s.startT,
                                endT = endT,
                                durationS = dur,
                                medianDb = r2(median(vs)),
                                peakDb = r2(vs.max()),
                                medianPromDb = medProm?.let(::r1),
                                medianDomHz = if (doms.isNotEmpty()) r1(median(doms)) else null,
                            ),
                        )
                    }
                }
            }
            k = m + 1
        }
    }

    /**
     * Rileva sequenze di >= 3 fasi ON lunghe (>= 20 s) intervallate da brevi
     * pause (2..40 s) o inversioni (OFF 2..15 s -> ON 2..20 s -> OFF 2..15 s)
     * con periodo regolare.
     */
    private fun detectPeriodicCycles(
        samples: List<Sample>,
        band: BandCfg,
        segs: List<Seg>,
        hasProm: Boolean,
        claimed: BooleanArray,
        cyclesOut: MutableList<PeriodicCycle>,
    ) {
        data class Step(val nextLongIdx: Int, val pauseS: Long, val revPulseS: Long?, val consumed: List<Int>)

        fun matchBridge(longIdx: Int): Step? {
            // Caso 1: long ON -> OFF (2..40 s) -> long ON
            if (longIdx + 2 < segs.size &&
                !segs[longIdx + 1].isOn && segs[longIdx + 1].durationS in 2..40 &&
                segs[longIdx + 2].isOn && segs[longIdx + 2].durationS >= 20 &&
                segs[longIdx + 2].startT - segs[longIdx].endT <= 45
            ) {
                return Step(longIdx + 2, segs[longIdx + 1].durationS, null, listOf(longIdx + 1))
            }
            // Caso 2: long ON -> OFF (2..15 s) -> breve ON (2..20 s) -> OFF (2..15 s) -> long ON
            if (longIdx + 4 < segs.size &&
                !segs[longIdx + 1].isOn && segs[longIdx + 1].durationS in 2..15 &&
                segs[longIdx + 2].isOn && segs[longIdx + 2].durationS in 2..20 &&
                !segs[longIdx + 3].isOn && segs[longIdx + 3].durationS in 2..15 &&
                segs[longIdx + 4].isOn && segs[longIdx + 4].durationS >= 20
            ) {
                val totalPause = segs[longIdx + 3].endT - segs[longIdx + 1].startT + 1
                if (totalPause <= 45) {
                    return Step(
                        nextLongIdx = longIdx + 4,
                        pauseS = totalPause,
                        revPulseS = segs[longIdx + 2].durationS,
                        consumed = listOf(longIdx + 1, longIdx + 2, longIdx + 3),
                    )
                }
            }
            return null
        }

        var i = 0
        while (i < segs.size) {
            if (claimed[i] || !segs[i].isOn || segs[i].durationS < 20) {
                i++
                continue
            }
            val longIdxs = ArrayList<Int>().apply { add(i) }
            val pauseDurs = ArrayList<Double>()
            val revDurs = ArrayList<Double>()
            val bridgeIdxs = ArrayList<Int>()
            var cur = i
            while (true) {
                val st = matchBridge(cur) ?: break
                if (claimed[st.nextLongIdx] || st.consumed.any { claimed[it] }) break
                val prevT = segs[cur].startT
                val nextT = segs[st.nextLongIdx].startT
                val stepPeriod = (nextT - prevT).toDouble()
                // Verifica coerenza approssimativa col primo periodo (entro ±25%)
                if (longIdxs.size >= 2) {
                    val firstP = (segs[longIdxs[1]].startT - segs[longIdxs[0]].startT).toDouble()
                    if (abs(stepPeriod - firstP) > maxOf(12.0, firstP * 0.25)) break
                }
                longIdxs.add(st.nextLongIdx)
                pauseDurs.add(st.pauseS.toDouble())
                st.revPulseS?.let { revDurs.add(it.toDouble()) }
                bridgeIdxs.addAll(st.consumed)
                cur = st.nextLongIdx
            }

            if (longIdxs.size >= 3) {
                val n = longIdxs.size
                val starts = DoubleArray(n) { segs[longIdxs[it]].startT.toDouble() }
                val meanK = (n - 1) / 2.0
                val meanS = starts.average()
                var sxx = 0.0
                var sxy = 0.0
                for (k in 0 until n) {
                    val dk = k - meanK
                    sxx += dk * dk
                    sxy += dk * (starts[k] - meanS)
                }
                val period = if (sxx > 0.0) sxy / sxx else 0.0
                val intercept = meanS - period * meanK
                var resSq = 0.0
                for (k in 0 until n) {
                    val r = starts[k] - (period * k + intercept)
                    resSq += r * r
                }
                val jitter = sqrt(resSq / n)

                if (period >= 30.0 && jitter <= maxOf(4.0, period * 0.08)) {
                    val onVals = ArrayList<Double>()
                    val onProms = ArrayList<Double>()
                    val offVals = ArrayList<Double>()
                    for (idx in longIdxs) {
                        val sg = segs[idx]
                        for (k in sg.startIdx..sg.endIdx) {
                            samples[k].lv[band.id]?.let { onVals.add(it) }
                            samples[k].prom[band.id]?.let { onProms.add(it) }
                        }
                    }
                    for (idx in bridgeIdxs) {
                        val sg = segs[idx]
                        if (!sg.isOn) {
                            for (k in sg.startIdx..sg.endIdx) {
                                samples[k].lv[band.id]?.let { offVals.add(it) }
                            }
                        }
                    }
                    val medOn = median(onVals)
                    val medOff = if (offVals.isNotEmpty()) median(offVals) else Double.NaN
                    val medProm = if (onProms.isNotEmpty()) median(onProms) else null
                    val tonalOk = !hasProm || medProm == null || medProm >= MIN_TONAL_PROM_DB
                    if (tonalOk && medOn.isFinite() && (!medOff.isFinite() || medOn - medOff >= 4.0)) {
                        for (idx in longIdxs) claimed[idx] = true
                        for (idx in bridgeIdxs) claimed[idx] = true
                        val reg = when {
                            jitter < 1.0 -> "clocked"
                            jitter < 3.0 -> "quasi_periodic"
                            else -> "irregular"
                        }
                        val firstSeg = segs[longIdxs.first()]
                        val lastSeg = segs[longIdxs.last()]
                        cyclesOut.add(
                            PeriodicCycle(
                                startUtc = iso(firstSeg.startT),
                                endUtc = iso(lastSeg.endT),
                                startT = firstSeg.startT,
                                endT = lastSeg.endT,
                                spanS = lastSeg.endT - firstSeg.startT + 1,
                                cycleCount = n,
                                periodS = r2(period),
                                periodJitterS = r2(jitter),
                                medianLongOnS = r1(median(longIdxs.map { segs[it].durationS.toDouble() })),
                                medianPauseS = r1(median(pauseDurs)),
                                reversalPulseS = if (revDurs.size >= maxOf(1, pauseDurs.size / 2)) r1(median(revDurs)) else null,
                                regularity = reg,
                                onMedianDb = r2(medOn),
                                offMedianDb = if (medOff.isFinite()) r2(medOff) else r2(medOn),
                                onMedianPromDb = medProm?.let(::r1),
                            ),
                        )
                        i = cur + 1
                        continue
                    }
                }
            }
            i++
        }
    }

    private fun buildPulseTrain(
        samples: List<Sample>,
        band: BandCfg,
        allBands: List<BandCfg>,
        segs: List<Seg>,
        chain: List<Int>,
        floorDb: Double,
        hasProm: Boolean,
    ): PulseTrain? {
        if (chain.size < 3) return null
        val centroids = DoubleArray(chain.size)
        val onDurs = ArrayList<Double>(chain.size)
        val offDurs = ArrayList<Double>(chain.size)
        val onVals = HashMap<String, ArrayList<Double>>()
        val offVals = HashMap<String, ArrayList<Double>>()
        val onProms = ArrayList<Double>()

        for ((ci, segIdx) in chain.withIndex()) {
            val seg = segs[segIdx]
            onDurs.add(seg.durationS.toDouble())
            if (ci + 1 < chain.size) {
                val offSeg = segs[segIdx + 1]
                offDurs.add(offSeg.durationS.toDouble())
                val oStart = minOf(offSeg.endIdx, offSeg.startIdx + 2)
                val oEnd = maxOf(oStart, offSeg.endIdx - 1)
                for (k in oStart..oEnd) {
                    for (ab in allBands) samples[k].lv[ab.id]?.let { offVals.getOrPut(ab.id) { ArrayList() }.add(it) }
                }
            }
            val wLo = maxOf(0, seg.startIdx - 1)
            val wHi = minOf(samples.size - 1, seg.endIdx + 1)
            var num = 0.0
            var den = 0.0
            for (k in wLo..wHi) {
                val v = samples[k].lv[band.id] ?: continue
                val lin = maxOf(0.0, 10.0.pow((v - floorDb) / 10.0) - 1.0)
                num += samples[k].t * lin
                den += lin
            }
            centroids[ci] = if (den > 1e-9) num / den else 0.5 * (seg.startT + seg.endT)

            val iStart = if (seg.endIdx - seg.startIdx >= 2) seg.startIdx + 1 else seg.startIdx
            val iEnd = if (seg.endIdx - seg.startIdx >= 3) seg.endIdx - 1 else seg.endIdx
            for (k in iStart..iEnd) {
                for (ab in allBands) samples[k].lv[ab.id]?.let { onVals.getOrPut(ab.id) { ArrayList() }.add(it) }
                samples[k].prom[band.id]?.let { onProms.add(it) }
            }
        }

        val n = centroids.size
        val meanK = (n - 1) / 2.0
        val meanC = centroids.average()
        var sxx = 0.0
        var sxy = 0.0
        for (k in 0 until n) {
            val dk = k - meanK
            sxx += dk * dk
            sxy += dk * (centroids[k] - meanC)
        }
        val period = if (sxx > 0.0) sxy / sxx else 0.0
        if (period <= 0.0) return null
        val intercept = meanC - period * meanK
        var resSq = 0.0
        for (k in 0 until n) {
            val r = centroids[k] - (period * k + intercept)
            resSq += r * r
        }
        val jitter = sqrt(resSq / n)
        val medOn = median(onDurs)
        val medOff = if (offDurs.isEmpty()) maxOf(0.0, period - medOn) else median(offDurs)
        val duty = (medOn / period * 100.0).coerceIn(0.0, 100.0)
        val reg = when {
            jitter < 0.35 -> "clocked"
            jitter < 1.5 -> "quasi_periodic"
            else -> "irregular"
        }

        val onMed = median(onVals[band.id].orEmpty())
        val offMed = median(offVals[band.id].orEmpty())
        val delta = if (onMed.isFinite() && offMed.isFinite()) onMed - offMed else 0.0
        val medProm = if (onProms.isNotEmpty()) median(onProms) else null

        // Scarta falsi treni dovuti a rumore diurno broadband o 3 picchi casuali di 1-2 s (solo 1 grado di libertà)
        if (hasProm && medProm != null && medProm < MIN_TONAL_PROM_DB) return null
        if (delta < 4.5) return null
        if (n < 4 && (reg != "clocked" || medOn < 2.0 || delta < 7.0)) return null
        if (reg == "irregular") {
            if (n < 5 || jitter > period * 0.25 || delta < 6.0) return null
        }

        val cross = LinkedHashMap<String, Double>()
        for (ab in allBands) {
            val onL = onVals[ab.id]
            val offL = offVals[ab.id]
            if (!onL.isNullOrEmpty() && !offL.isNullOrEmpty()) {
                cross[ab.id] = r2(median(onL) - median(offL))
            }
        }

        val firstSeg = segs[chain.first()]
        val lastSeg = segs[chain.last()]
        return PulseTrain(
            startUtc = iso(firstSeg.startT),
            endUtc = iso(lastSeg.endT),
            startT = firstSeg.startT,
            endT = lastSeg.endT,
            spanS = lastSeg.endT - firstSeg.startT + 1,
            pulseCount = n,
            exactPeriodS = r2(period),
            periodJitterS = r2(jitter),
            medianOnS = r1(medOn),
            medianOffS = r1(medOff),
            dutyCyclePct = r1(duty),
            regularity = reg,
            onMedianDb = r2(onMed),
            offMedianDb = r2(offMed),
            onMedianPromDb = medProm?.let(::r1),
            crossBandDeltaDb = cross,
        )
    }

    /**
     * Cerca shift permanenti della mediana su bande secondarie in coincidenza
     * della chiusura di un episodio/ciclo/treno su un'altra banda.
     */
    private fun detectBaselineShifts(
        samples: List<Sample>,
        bands: List<BandCfg>,
        bandAnalyses: List<BandAnalysis>,
        transitions: List<Triple<String, String, Long>>,
    ): List<BaselineShift> {
        if (transitions.isEmpty() || bands.size < 2) return emptyList()
        val byId = bandAnalyses.associateBy { it.id }
        val shifts = ArrayList<BaselineShift>()
        val seen = HashSet<Pair<String, Long>>()

        for ((trigId, trigLabel, endT) in transitions) {
            val trigThr = byId[trigId]?.autoThresholdDb ?: byId[trigId]?.p90Db ?: continue
            val beforeAll = ArrayList<Sample>()
            val beforeOff = ArrayList<Sample>()
            val after = ArrayList<Sample>()
            for (s in samples) {
                when {
                    s.t in (endT - 600)..(endT - 10) -> {
                        beforeAll.add(s)
                        val tv = s.lv[trigId]
                        if (tv != null && tv < trigThr) beforeOff.add(s)
                    }
                    s.t in (endT + 10)..(endT + 600) -> after.add(s)
                }
            }
            val before = if (beforeOff.size >= 45) beforeOff else beforeAll
            if (before.size < 45 || after.size < 45) continue

            for (other in bands) {
                if (other.id == trigId) continue
                val key = other.id to (endT / 120)
                if (!seen.add(key)) continue
                val bVals = before.mapNotNull { it.lv[other.id] }.toDoubleArray().also { it.sort() }
                val aVals = after.mapNotNull { it.lv[other.id] }.toDoubleArray().also { it.sort() }
                if (bVals.size < 40 || aVals.size < 40) continue
                val bMed = quantileSorted(bVals, 0.5)
                val aMed = quantileSorted(aVals, 0.5)
                val delta = aMed - bMed
                val bIqr = quantileSorted(bVals, 0.75) - quantileSorted(bVals, 0.25)
                val aIqr = quantileSorted(aVals, 0.75) - quantileSorted(aVals, 0.25)
                val pooledScale = maxOf(0.5, 0.5 * (bIqr + aIqr))
                if (abs(delta) >= 1.3 && abs(delta) >= 0.75 * pooledScale) {
                    shifts.add(
                        BaselineShift(
                            bandId = other.id,
                            bandLabel = other.label,
                            triggerBandId = trigId,
                            triggerBandLabel = trigLabel,
                            transitionUtc = iso(endT),
                            transitionT = endT,
                            beforeMedianDb = r2(bMed),
                            afterMedianDb = r2(aMed),
                            deltaDb = r2(delta),
                        ),
                    )
                }
            }
        }
        return shifts
    }

    private fun clusterDominantHz(samples: List<Sample>): List<FreqCluster> {
        val hz = samples.map { it.domHz }.filter { it.isFinite() && it > 0.0 }
        if (hz.isEmpty()) return emptyList()
        val remaining = hz.toMutableList()
        val clusters = ArrayList<FreqCluster>()
        val total = hz.size.toDouble()
        repeat(5) {
            if (remaining.size < maxOf(3, (total * 0.02).toInt())) return@repeat
            val hist = HashMap<Int, Int>()
            for (f in remaining) {
                val k = f.roundToInt()
                hist[k] = (hist[k] ?: 0) + 1
            }
            val peak = hist.maxByOrNull { it.value }?.key ?: return@repeat
            val members = ArrayList<Double>()
            val rest = ArrayList<Double>()
            for (f in remaining) {
                if (abs(f - peak) <= 2.5) members.add(f) else rest.add(f)
            }
            if (members.size < maxOf(3, (total * 0.02).toInt())) return@repeat
            val mean = members.average()
            val std = sqrt(members.sumOf { (it - mean) * (it - mean) } / members.size)
            val mains = listOf(50, 100, 150, 200).firstOrNull { m -> abs(mean - m) <= 0.35 && std <= 0.25 }
            clusters.add(
                FreqCluster(
                    centerHz = peak.toDouble(),
                    meanHz = r2(mean),
                    stdHz = r2(std),
                    count = members.size,
                    pct = r1(members.size / total * 100.0),
                    mainsHarmonicHz = mains,
                    diffuse = std > 0.8,
                ),
            )
            remaining.clear()
            remaining.addAll(rest)
        }
        return clusters
    }

    private fun buildImpactAnalysis(
        samples: List<Sample>,
        impacts: List<ImpactDetector.ImpactEvent>,
    ): ImpactAnalysis? {
        if (impacts.isNotEmpty()) {
            return summarizeImpactEvents(impacts, source = "realtime_20ms")
        }
        if (samples.size < 60) return null
        // Fallback 1 Hz per sessioni storiche registrate prima della v1.5
        val byMin = samples.groupBy { it.t / 60 }
        val minRef = byMin.mapValues { (_, vs) -> median(vs.map { it.ref }) }
        val minHigh = byMin.mapValues { (_, vs) ->
            val hs = vs.mapNotNull { it.highDb }
            if (hs.size >= 5) median(hs) else Double.NaN
        }
        val detected = ArrayList<ImpactDetector.ImpactEvent>()
        var i = 0
        while (i < samples.size) {
            val s = samples[i]
            val baseRef = minRef[s.t / 60] ?: Double.NaN
            val dRef = if (baseRef.isFinite()) s.ref - baseRef else 0.0
            if (dRef >= 8.5 && s.ref >= -75.0) {
                var j = i
                var pkIdx = i
                var pkRef = s.ref
                while (j + 1 < samples.size && samples[j + 1].t - samples[j].t <= 3) {
                    val nxt = samples[j + 1]
                    val br = minRef[nxt.t / 60] ?: baseRef
                    if (nxt.ref - br >= 6.0) {
                        j++
                        if (nxt.ref > pkRef) {
                            pkRef = nxt.ref
                            pkIdx = j
                        }
                    } else break
                }
                val pk = samples[pkIdx]
                val pkDelta = pk.ref - (minRef[pk.t / 60] ?: baseRef)
                val maxProm = pk.prom.values.maxOrNull() ?: 0.0
                val dHigh = if (pk.highDb != null && (minHigh[pk.t / 60]?.isFinite() == true)) {
                    pk.highDb - minHigh[pk.t / 60]!!
                } else 0.0
                val isTonal = maxProm >= 16.0 && (pk.domHz in 45.0..54.0 || pk.domHz in 96.0..104.0)
                val isInRoom = (dHigh >= 6.0 && pkDelta - dHigh < 3.5) || pk.domHz >= 125.0
                val cat = when {
                    isTonal -> ImpactDetector.CAT_TONAL_SURGE
                    isInRoom -> ImpactDetector.CAT_IN_ROOM_NOISE
                    pkDelta >= 12.0 -> ImpactDetector.CAT_HEAVY_IMPACT
                    else -> ImpactDetector.CAT_STRUCTURAL_THUD
                }
                detected.add(
                    ImpactDetector.ImpactEvent(
                        startMs = samples[i].t * 1000L,
                        endMs = samples[j].t * 1000L + 1000L,
                        durationMs = maxOf(1000L, (samples[j].t - samples[i].t + 1) * 1000L),
                        category = cat,
                        confidencePct = if (isTonal || isInRoom) 65 else 55,
                        likelyExternal = !isTonal && !isInRoom,
                        peakSubDb = r2(pk.subDb ?: pk.ref),
                        deltaSubDb = r1(pkDelta),
                        deltaMidDb = 0.0,
                        deltaHighDb = r1(dHigh),
                        slabDeltaDb = r1(pkDelta - dHigh),
                        slabRatioDb = r1((pk.subDb ?: pk.ref) - (pk.highDb ?: -100.0)),
                        attackMs = 500,
                        decayMs = 500,
                        peakHz = r1(pk.domHz),
                        centroidHz = r1(pk.domHz),
                        tonalityDb = r1(maxProm),
                        flatness = 0.3,
                        subEnergyPct = if (isInRoom) 35.0 else 70.0,
                        stepCount = 1,
                        vibPeakDb = pk.vibDb,
                    ),
                )
                i = j + 1
            } else {
                i++
            }
        }
        return if (detected.isEmpty()) null else summarizeImpactEvents(detected, source = "fallback_1hz")
    }

    private fun summarizeImpactEvents(
        impacts: List<ImpactDetector.ImpactEvent>,
        source: String,
    ): ImpactAnalysis {
        var walks = 0
        var walkSteps = 0
        var inRoomWalks = 0
        var heavy = 0
        var thuds = 0
        var drags = 0
        var inRoom = 0
        var tonal = 0
        var rumbles = 0

        val extPeakHz = ArrayList<Double>()
        val extSlabDelta = ArrayList<Double>()
        val inRoomSlabDelta = ArrayList<Double>()
        val byHour = sortedMapOf<Long, ArrayList<ImpactDetector.ImpactEvent>>()

        for (e in impacts) {
            when (e.category) {
                ImpactDetector.CAT_FOOTSTEP_WALK -> { walks++; walkSteps += e.stepCount }
                ImpactDetector.CAT_IN_ROOM_WALK -> inRoomWalks++
                ImpactDetector.CAT_HEAVY_IMPACT -> heavy++
                ImpactDetector.CAT_STRUCTURAL_THUD -> thuds++
                ImpactDetector.CAT_SCRAPE_DRAG -> drags++
                ImpactDetector.CAT_IN_ROOM_NOISE -> inRoom++
                ImpactDetector.CAT_TONAL_SURGE -> tonal++
                ImpactDetector.CAT_SLOW_RUMBLE -> rumbles++
            }
            if (e.likelyExternal && e.category in setOf(ImpactDetector.CAT_FOOTSTEP_WALK, ImpactDetector.CAT_HEAVY_IMPACT, ImpactDetector.CAT_STRUCTURAL_THUD)) {
                if (e.peakHz in 20.0..150.0) extPeakHz.add(e.peakHz)
                extSlabDelta.add(e.slabDeltaDb)
            } else if (e.category == ImpactDetector.CAT_IN_ROOM_NOISE || e.category == ImpactDetector.CAT_IN_ROOM_WALK) {
                inRoomSlabDelta.add(e.slabDeltaDb)
            }
            val hrT = (e.startMs / 1000L) / 3600L * 3600L
            byHour.getOrPut(hrT) { ArrayList() }.add(e)
        }

        val hourly = byHour.map { (hrT, list) ->
            val extSubPeaks = list.filter { it.likelyExternal }.map { it.peakSubDb }
            ImpactHourSummary(
                hourUtc = iso(hrT),
                startT = hrT,
                footstepWalks = list.count { it.category == ImpactDetector.CAT_FOOTSTEP_WALK },
                totalWalkSteps = list.filter { it.category == ImpactDetector.CAT_FOOTSTEP_WALK }.sumOf { it.stepCount },
                heavyImpacts = list.count { it.category == ImpactDetector.CAT_HEAVY_IMPACT },
                structuralThuds = list.count { it.category == ImpactDetector.CAT_STRUCTURAL_THUD },
                scrapeDrags = list.count { it.category == ImpactDetector.CAT_SCRAPE_DRAG },
                inRoomNoises = list.count { it.category == ImpactDetector.CAT_IN_ROOM_NOISE || it.category == ImpactDetector.CAT_IN_ROOM_WALK },
                slowRumbles = list.count { it.category == ImpactDetector.CAT_SLOW_RUMBLE },
                maxPeakSubDb = extSubPeaks.maxOrNull()?.let(::r1),
            )
        }

        val topExt = impacts
            .filter {
                it.likelyExternal && it.category in setOf(
                    ImpactDetector.CAT_FOOTSTEP_WALK,
                    ImpactDetector.CAT_HEAVY_IMPACT,
                    ImpactDetector.CAT_SCRAPE_DRAG,
                    ImpactDetector.CAT_STRUCTURAL_THUD,
                )
            }
            .sortedWith(
                compareByDescending<ImpactDetector.ImpactEvent> {
                    when (it.category) {
                        ImpactDetector.CAT_FOOTSTEP_WALK -> 3
                        ImpactDetector.CAT_HEAVY_IMPACT -> 2
                        ImpactDetector.CAT_SCRAPE_DRAG -> 1
                        else -> 0
                    }
                }.thenByDescending { it.deltaSubDb },
            )
            .take(25)
            .sortedBy { it.startMs }

        return ImpactAnalysis(
            source = source,
            totalDetected = impacts.size,
            footstepWalks = walks,
            totalWalkSteps = walkSteps,
            inRoomWalks = inRoomWalks,
            heavyImpacts = heavy,
            structuralThuds = thuds,
            scrapeDrags = drags,
            inRoomNoises = inRoom,
            tonalSurgesFiltered = tonal,
            slowRumbles = rumbles,
            estimatedSlabResonanceHz = if (extPeakHz.size >= 3) r1(median(extPeakHz)) else null,
            medianExternalSlabDeltaDb = if (extSlabDelta.isNotEmpty()) r1(median(extSlabDelta)) else null,
            medianInRoomSlabDeltaDb = if (inRoomSlabDelta.isNotEmpty()) r1(median(inRoomSlabDelta)) else null,
            hourlyBreakdown = hourly,
            topExternalEvents = topExt,
        )
    }

    private fun buildSummary(
        bands: List<BandAnalysis>,
        shifts: List<BaselineShift>,
        clusters: List<FreqCluster>,
        impacts: ImpactAnalysis?,
    ): List<String> {
        val out = ArrayList<String>()
        // 1. Segnali ON/OFF netti, cicli periodici e grandi episodi continui (>= 30 min)
        for (b in bands) {
            if (b.bimodal && b.offMedianDb != null && b.onMedianDb != null) {
                val promTxt = b.promP95Db?.let { " · SNR p95 +${it} dB" } ?: ""
                out.add("${b.label}: segnale ON/OFF netto (${b.offMedianDb} → ${b.onMedianDb} dBFS, Δ +${b.separationDb} dB$promTxt)")
            }
            for (cy in b.periodicCycles.take(2)) {
                val regTxt = when (cy.regularity) {
                    "clocked" -> "quarzato"
                    "quasi_periodic" -> "quasi periodico"
                    else -> "irregolare"
                }
                val revTxt = cy.reversalPulseS?.let { " con inversione ${it} s" } ?: ""
                out.add(
                    "${b.label}: ciclo periodico di ${cy.cycleCount} ripetizioni ($regTxt · periodo ${cy.periodS} s ±${cy.periodJitterS} s · ON ${cy.medianLongOnS} s, pausa ${cy.medianPauseS} s$revTxt)",
                )
            }
            val longSteady = b.steadyEpisodes.filter { it.durationS >= 1800 }
            if (longSteady.isNotEmpty()) {
                val totMin = longSteady.sumOf { it.durationS } / 60
                val promTxt = longSteady.mapNotNull { it.medianPromDb }.takeIf { it.isNotEmpty() }?.let { " · SNR +${r1(median(it))} dB" } ?: ""
                out.add("${b.label}: ${longSteady.size} ${if (longSteady.size == 1) "fase continua" else "fasi continue"} >= 30 min (totale ${totMin} min$promTxt)")
            }
        }
        // 2. Treni di impulsi brevi (priorità a quelli più lunghi e regolari)
        val topTrains = bands.flatMap { b -> b.pulseTrains.map { b to it } }
            .sortedWith(compareBy<Pair<BandAnalysis, PulseTrain>> { regRank(it.second.regularity) }.thenByDescending { it.second.pulseCount })
            .take(5)
        for ((b, tr) in topTrains) {
            val regTxt = when (tr.regularity) {
                "clocked" -> "quarzato"
                "quasi_periodic" -> "quasi periodico"
                else -> "irregolare"
            }
            out.add(
                "${b.label}: treno di ${tr.pulseCount} impulsi ($regTxt · periodo ${tr.exactPeriodS} s ±${tr.periodJitterS} s · ON ${tr.medianOnS} s, duty ${tr.dutyCyclePct}%)",
            )
        }
        // 3. Shift sincronizzati cross-banda e toni dominanti stretti
        for (sh in shifts.take(3)) {
            val dir = if (sh.deltaDb < 0) "cala" else "sale"
            out.add("${sh.bandLabel}: baseline $dir di ${sh.deltaDb} dB in sincrono con fine ${sh.triggerBandLabel}")
        }
        for (c in clusters.filter { !it.diffuse }.take(2)) {
            if (c.mainsHarmonicHz != null) {
                out.add("Tono agganciato a rete ${c.mainsHarmonicHz} Hz (${c.meanHz} ±${c.stdHz} Hz · ${c.pct}% campioni)")
            } else {
                out.add("Tono stretto dominante ${c.meanHz} ±${c.stdHz} Hz (${c.pct}% campioni)")
            }
        }
        // 4. Brevi interruzioni/inversioni isolate
        for (b in bands) {
            for (g in b.glitches.filter { it.description.contains("inversione") }.take(2)) {
                out.add("${b.label}: ${g.description}")
            }
        }
        // 5. Impatti strutturali e camminate (zero WAV)
        if (impacts != null && (impacts.footstepWalks > 0 || impacts.heavyImpacts > 0 || impacts.scrapeDrags > 0)) {
            val parts = ArrayList<String>()
            if (impacts.footstepWalks > 0) parts.add("${impacts.footstepWalks} camminate da solaio (${impacts.totalWalkSteps} passi)")
            if (impacts.heavyImpacts > 0) parts.add("${impacts.heavyImpacts} botti/porte forti")
            if (impacts.scrapeDrags > 0) parts.add("${impacts.scrapeDrags} trascinamenti")
            val resTxt = impacts.estimatedSlabResonanceHz?.let { " · risonanza solaio ~${it} Hz" } ?: ""
            val filtTxt = buildList {
                if (impacts.inRoomNoises + impacts.inRoomWalks > 0) add("${impacts.inRoomNoises + impacts.inRoomWalks} in stanza")
                if (impacts.tonalSurgesFiltered > 0) add("${impacts.tonalSurgesFiltered} spunti motore")
            }.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { " · scartati: $it" } ?: ""
            val tag = if (impacts.source == "realtime_20ms") "Impatti/Passi" else "Impatti (stima 1 Hz)"
            out.add("$tag: ${parts.joinToString(", ")}$resTxt$filtTxt")
        }
        return out.take(MAX_SUMMARY_BULLETS)
    }

    /**
     * Ri-esegue la macchina a stati (e impulsi brevi) su una sessione già
     * registrata con una soglia di revisione [thresholdDb] per [bandId].
     */
    fun reevaluateBand(
        samples: List<Sample>,
        cfg: EngineCfg,
        bandId: String,
        thresholdDb: Double,
        minPromDb: Double = cfg.minProminenceDb,
    ): List<EventData> {
        val sm = EventStateMachine(bandId)
        val pd = PulseDetector(bandId, cfg.minOnS.toDouble())
        val out = ArrayList<EventData>()
        var lastT = Long.MIN_VALUE
        for (s in samples) {
            if (lastT != Long.MIN_VALUE && s.t - lastT > NightEngine.GAP_S) {
                sm.forceClose(lastT)?.let { out.add(it) }
                if (cfg.pulseEnabled) pd.flush()?.let { out.add(it) }
            }
            lastT = s.t
            val v = if (bandId == Channels.VIB) s.vibDb else s.lv[bandId]
            if (v == null || !v.isFinite()) continue
            val pr = if (bandId == Channels.VIB) Double.POSITIVE_INFINITY else (s.prom[bandId] ?: Double.POSITIVE_INFINITY)
            sm.step(v, thresholdDb, cfg.hystDb, cfg.minOnS, cfg.minOffS, s.t, prominenceDb = pr, minPromDb = minPromDb)
                ?.let { out.add(it) }
            if (cfg.pulseEnabled && bandId != Channels.VIB) {
                pd.step(v, thresholdDb, cfg.hystDb, s.t.toDouble(), prominenceDb = pr, minPromDb = minPromDb)
                    ?.let { out.add(it) }
            }
        }
        if (lastT != Long.MIN_VALUE) {
            sm.forceClose(lastT)?.let { out.add(it) }
            if (cfg.pulseEnabled) pd.flush()?.let { out.add(it) }
        }
        return out.sortedBy { it.startT }
    }
}
