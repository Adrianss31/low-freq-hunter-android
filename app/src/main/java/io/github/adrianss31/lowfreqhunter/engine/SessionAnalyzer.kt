package io.github.adrianss31.lowfreqhunter.engine

import kotlinx.serialization.Serializable
import java.time.Instant
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Analisi automatica post-sessione sui campioni 1 Hz (indipendente dalle
 * soglie configurate dall'utente):
 *  - statistiche per banda e rilevamento bimodalità ON/OFF (soglia automatica),
 *  - segmentazione di fasi continue, brevi interruzioni/inversioni e treni di
 *    impulsi con regressione lineare sui centroidi energetici (periodo, jitter,
 *    duty cycle, profilo phase-folded cross-banda),
 *  - rilevamento di baseline shift sincronizzati su bande secondarie (es. una
 *    ventola che si spegne nello stesso istante in cui termina un ciclo),
 *  - clustering della frequenza dominante (distinzione tra armoniche agganciate
 *    alla rete 50 Hz e rumore di fondo diffuso),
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
        /** Differenza ON - OFF (dB) misurata in sincronia sugli impulsi per ogni banda. */
        val crossBandDeltaDb: Map<String, Double>,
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
        val bimodal: Boolean,
        val offMedianDb: Double? = null,
        val onMedianDb: Double? = null,
        val separationDb: Double? = null,
        val autoThresholdDb: Double? = null,
        val steadyEpisodes: List<SteadyEpisode> = emptyList(),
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
    data class SessionAnalysis(
        val sampleCount: Int,
        val durationS: Long,
        val bands: List<BandAnalysis>,
        val baselineShifts: List<BaselineShift>,
        val dominantClusters: List<FreqCluster>,
        val summaryBullets: List<String>,
    )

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
        // Verifica che la separazione sia netta rispetto alla dispersione dei due cluster
        val lowArr = lowList.toDoubleArray().also { it.sort() }
        val highArr = highList.toDoubleArray().also { it.sort() }
        val lowIqr = quantileSorted(lowArr, 0.75) - quantileSorted(lowArr, 0.25)
        val highIqr = quantileSorted(highArr, 0.75) - quantileSorted(highArr, 0.25)
        if (sep < 6.0 || sep < 2.2 * (lowIqr + highIqr)) return null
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

    fun analyze(samples: List<Sample>, cfg: EngineCfg): SessionAnalysis {
        if (samples.isEmpty()) {
            return SessionAnalysis(0, 0, emptyList(), emptyList(), emptyList(), emptyList())
        }
        val durationS = maxOf(0L, samples.last().t - samples.first().t)
        val bands = cfg.enabledBands()
        val bandResults = ArrayList<BandAnalysis>()
        val transitionCandidates = ArrayList<Triple<String, String, Long>>() // bandId, label, endT

        for (b in bands) {
            val vals = ArrayList<Double>(samples.size)
            for (s in samples) s.lv[b.id]?.takeIf { it.isFinite() }?.let { vals.add(it) }
            if (vals.isEmpty()) continue
            val sorted = vals.toDoubleArray().also { it.sort() }
            val p10 = quantileSorted(sorted, 0.10)
            val p50 = quantileSorted(sorted, 0.50)
            val p90 = quantileSorted(sorted, 0.90)
            val p95 = quantileSorted(sorted, 0.95)
            val p99 = quantileSorted(sorted, 0.99)
            val maxV = sorted.last()
            val dyn = p95 - p10
            val bi = detectBimodal(sorted)

            // Soglia di segmentazione automatica: bimodale se trovata, altrimenti p10 + 7 dB se c'è segnale netto
            val segThr: Double? = when {
                bi != null -> bi.third
                p99 - p10 >= 9.0 -> p10 + maxOf(6.0, (p99 - p10) * 0.45)
                else -> null
            }

            val steady = ArrayList<SteadyEpisode>()
            val trains = ArrayList<PulseTrain>()
            val glitches = ArrayList<Glitch>()

            if (segThr != null) {
                val segs = segmentByThreshold(samples, b.id, segThr)
                extractEpisodesAndTrains(samples, b, bands, segs, bi?.first ?: p10, steady, trains, glitches)
                for (st in steady) {
                    if (st.durationS >= 60) transitionCandidates.add(Triple(b.id, b.label, st.endT))
                }
                for (tr in trains) {
                    transitionCandidates.add(Triple(b.id, b.label, tr.endT))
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
                    bimodal = bi != null,
                    offMedianDb = bi?.first?.let(::r2),
                    onMedianDb = bi?.second?.let(::r2),
                    separationDb = bi?.let { r2(it.second - it.first) },
                    autoThresholdDb = bi?.third?.let(::r2),
                    steadyEpisodes = steady,
                    pulseTrains = trains,
                    glitches = glitches,
                ),
            )
        }

        val shifts = detectBaselineShifts(samples, bands, bandResults, transitionCandidates)
        val clusters = clusterDominantHz(samples)
        val bullets = buildSummary(bandResults, shifts, clusters)

        return SessionAnalysis(
            sampleCount = samples.size,
            durationS = durationS,
            bands = bandResults,
            baselineShifts = shifts,
            dominantClusters = clusters,
            summaryBullets = bullets,
        )
    }

    private fun segmentByThreshold(samples: List<Sample>, bandId: String, thr: Double): List<Seg> {
        val out = ArrayList<Seg>()
        var curOn: Boolean? = null
        var startIdx = 0
        for (i in samples.indices) {
            val v = samples[i].lv[bandId] ?: continue
            val on = v >= thr
            // Se c'è un gap > 5 s chiudi il segmento precedente
            val gap = i > 0 && samples[i].t - samples[i - 1].t > 5
            if (curOn == null) {
                curOn = on
                startIdx = i
            } else if (on != curOn || gap) {
                out.add(Seg(curOn, startIdx, i - 1, samples[startIdx].t, samples[i - 1].t))
                curOn = on
                startIdx = i
            }
        }
        if (curOn != null && startIdx < samples.size) {
            out.add(Seg(curOn, startIdx, samples.size - 1, samples[startIdx].t, samples.last().t))
        }
        return out
    }

    private fun extractEpisodesAndTrains(
        samples: List<Sample>,
        band: BandCfg,
        allBands: List<BandCfg>,
        segs: List<Seg>,
        floorDb: Double,
        steadyOut: MutableList<SteadyEpisode>,
        trainsOut: MutableList<PulseTrain>,
        glitchesOut: MutableList<Glitch>,
    ) {
        // 1. Individua treni di impulsi brevi (ON <= 12 s, separati da OFF <= 90 s, >= 3 impulsi)
        val usedAsPulse = BooleanArray(segs.size)
        var i = 0
        while (i < segs.size) {
            val s = segs[i]
            if (s.isOn && s.durationS in 1..12) {
                val chain = ArrayList<Int>()
                chain.add(i)
                var j = i
                while (j + 2 < segs.size) {
                    val offSeg = segs[j + 1]
                    val nextOn = segs[j + 2]
                    if (!offSeg.isOn && offSeg.durationS in 2..90 && nextOn.isOn && nextOn.durationS in 1..12) {
                        chain.add(j + 2)
                        j += 2
                    } else break
                }
                if (chain.size >= 3) {
                    for (idx in chain) usedAsPulse[idx] = true
                    buildPulseTrain(samples, band, allBands, segs, chain, floorDb)?.let { trainsOut.add(it) }
                    i = j + 1
                    continue
                }
            }
            i++
        }

        // 2. Individua brevi interruzioni/inversioni tra due fasi continue (es. 3s OFF -> 4s ON -> 3s OFF)
        for (k in segs.indices) {
            if (usedAsPulse[k]) continue
            val s = segs[k]
            if (!s.isOn && s.durationS in 1..12) {
                // Caso A: ON lunga -> breve OFF -> ON lunga
                val prevLong = k > 0 && segs[k - 1].isOn && segs[k - 1].durationS >= 30
                val nextLong = k + 1 < segs.size && segs[k + 1].isOn && segs[k + 1].durationS >= 30
                if (prevLong && nextLong) {
                    glitchesOut.add(
                        Glitch(iso(s.startT), iso(s.endT), s.startT, s.endT, s.durationS, "Breve pausa di ${s.durationS} s in fase continua"),
                    )
                }
                // Caso B: ON lunga -> breve OFF -> breve ON -> breve OFF -> ON lunga (firma inversione)
                if (prevLong && k + 3 < segs.size &&
                    segs[k + 1].isOn && segs[k + 1].durationS in 1..12 && !usedAsPulse[k + 1] &&
                    !segs[k + 2].isOn && segs[k + 2].durationS in 1..12 &&
                    segs[k + 3].isOn && segs[k + 3].durationS >= 30
                ) {
                    val gStart = s.startT
                    val gEnd = segs[k + 2].endT
                    glitchesOut.add(
                        Glitch(
                            iso(gStart), iso(gEnd), gStart, gEnd, gEnd - gStart + 1,
                            "Interruzione/inversione: ${s.durationS}s OFF → ${segs[k + 1].durationS}s ON → ${segs[k + 2].durationS}s OFF",
                        ),
                    )
                    usedAsPulse[k + 1] = true
                }
            }
        }

        // 3. Fasi continue (>= 15 s)
        for (k in segs.indices) {
            val s = segs[k]
            if (!s.isOn || usedAsPulse[k] || s.durationS < 15) continue
            val vs = (s.startIdx..s.endIdx).mapNotNull { samples[it].lv[band.id] }
            if (vs.isEmpty()) continue
            steadyOut.add(
                SteadyEpisode(
                    startUtc = iso(s.startT),
                    endUtc = iso(s.endT),
                    startT = s.startT,
                    endT = s.endT,
                    durationS = s.durationS,
                    medianDb = r2(median(vs)),
                    peakDb = r2(vs.max()),
                ),
            )
        }
    }

    private fun buildPulseTrain(
        samples: List<Sample>,
        band: BandCfg,
        allBands: List<BandCfg>,
        segs: List<Seg>,
        chain: List<Int>,
        floorDb: Double,
    ): PulseTrain? {
        if (chain.size < 3) return null
        // Centroidi energetici lineari di ciascun impulso per precisione sub-secondo
        val centroids = DoubleArray(chain.size)
        val onDurs = ArrayList<Double>(chain.size)
        val offDurs = ArrayList<Double>(chain.size)
        val onVals = HashMap<String, ArrayList<Double>>()
        val offVals = HashMap<String, ArrayList<Double>>()

        for ((ci, segIdx) in chain.withIndex()) {
            val seg = segs[segIdx]
            onDurs.add(seg.durationS.toDouble())
            if (ci + 1 < chain.size) {
                val offSeg = segs[segIdx + 1]
                offDurs.add(offSeg.durationS.toDouble())
                // Campioni OFF centrali (escludendo i 2 s di transizione ai bordi)
                val oStart = minOf(offSeg.endIdx, offSeg.startIdx + 2)
                val oEnd = maxOf(oStart, offSeg.endIdx - 1)
                for (k in oStart..oEnd) {
                    for (ab in allBands) samples[k].lv[ab.id]?.let { offVals.getOrPut(ab.id) { ArrayList() }.add(it) }
                }
            }
            // Centroide energetico sulla finestra [startIdx - 1 .. endIdx + 1]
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

            // Campioni ON (parte piena dell'impulso)
            val iStart = if (seg.endIdx - seg.startIdx >= 2) seg.startIdx + 1 else seg.startIdx
            val iEnd = if (seg.endIdx - seg.startIdx >= 3) seg.endIdx - 1 else seg.endIdx
            for (k in iStart..iEnd) {
                for (ab in allBands) samples[k].lv[ab.id]?.let { onVals.getOrPut(ab.id) { ArrayList() }.add(it) }
            }
        }

        // Regressione lineare centroids[k] ≈ slope * k + intercept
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
            onMedianDb = r2(median(onVals[band.id].orEmpty())),
            offMedianDb = r2(median(offVals[band.id].orEmpty())),
            crossBandDeltaDb = cross,
        )
    }

    /**
     * Cerca shift permanenti della mediana su bande secondarie in coincidenza
     * della chiusura di un episodio/treno di impulsi su un'altra banda.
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
            // Finestra 3..10 min prima (solo campioni dove la banda trigger è OFF, oppure tutto se continua) vs 3..10 min dopo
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
                val key = other.id to (endT / 60)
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
        // Istogramma a passi di 1 Hz per trovare i picchi locali, poi assegna entro ±2.5 Hz
        val counts = HashMap<Int, Int>()
        for (f in hz) {
            val k = f.roundToInt()
            counts[k] = (counts[k] ?: 0) + 1
        }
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

    private fun buildSummary(
        bands: List<BandAnalysis>,
        shifts: List<BaselineShift>,
        clusters: List<FreqCluster>,
    ): List<String> {
        val out = ArrayList<String>()
        for (b in bands) {
            if (b.bimodal && b.offMedianDb != null && b.onMedianDb != null) {
                out.add("${b.label}: segnale ON/OFF netto (${b.offMedianDb} → ${b.onMedianDb} dBFS, Δ +${b.separationDb} dB)")
            }
            for (tr in b.pulseTrains) {
                val regTxt = when (tr.regularity) {
                    "clocked" -> "quarzato"
                    "quasi_periodic" -> "quasi periodico"
                    else -> "irregolare"
                }
                out.add(
                    "${b.label}: treno di ${tr.pulseCount} impulsi ($regTxt · periodo ${tr.exactPeriodS} s ±${tr.periodJitterS} s · ON ${tr.medianOnS} s, duty ${tr.dutyCyclePct}%)",
                )
            }
            for (g in b.glitches.take(2)) {
                out.add("${b.label}: ${g.description}")
            }
        }
        for (sh in shifts.take(3)) {
            val dir = if (sh.deltaDb < 0) "cala" else "sale"
            out.add("${sh.bandLabel}: baseline $dir di ${sh.deltaDb} dB in sincrono con fine ${sh.triggerBandLabel}")
        }
        clusters.firstOrNull { it.mainsHarmonicHz != null }?.let { c ->
            out.add("Tono agganciato a rete ${c.mainsHarmonicHz} Hz (${c.meanHz} ±${c.stdHz} Hz · ${c.pct}% campioni)")
        }
        return out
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
