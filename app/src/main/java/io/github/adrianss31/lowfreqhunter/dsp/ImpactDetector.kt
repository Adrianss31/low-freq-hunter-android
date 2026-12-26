package io.github.adrianss31.lowfreqhunter.dsp

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Motore DSP real-time (zero WAV, 100% numerico) per rilevamento e
 * classificazione di passi pesanti sul solaio, porte sbattute, trascinamenti
 * di mobili e rumori interni alla stanza.
 *
 * Opera sul flusso PCM grezzo a finestre di 20 ms (50 Hz) con 3 banchi di
 * filtri Butterworth IIR del 2° ordine in cascata (20–120 Hz solaio,
 * 120–350 Hz medio-basse, 500–4000 Hz aereo/in-stanza), baseline adattiva
 * asimmetrica per banda, FFT breve 4096-pt (~85 ms) eseguita SOLO sui picchi
 * attivati (centroide spettrale, risonanza del solaio, tonalità, flatness,
 * % energia sub-bassa) e raggruppatore di cadenza di camminata (0.85–3.2 passi/s).
 *
 * Kotlin puro: nessuna dipendenza Android, testabile su JVM.
 */
class ImpactDetector(
    private val sampleRate: Int = 48000,
    private val onImpact: (ImpactEvent) -> Unit = {},
) {
    companion object {
        const val CAT_FOOTSTEP_WALK = "footstep_walk"
        const val CAT_IN_ROOM_WALK = "in_room_walk"
        const val CAT_HEAVY_IMPACT = "heavy_impact"
        const val CAT_STRUCTURAL_THUD = "structural_thud"
        const val CAT_SCRAPE_DRAG = "scrape_drag"
        const val CAT_IN_ROOM_NOISE = "in_room_noise"
        const val CAT_TONAL_SURGE = "tonal_surge"
        const val CAT_SLOW_RUMBLE = "slow_rumble"

        private const val FRAME_HZ = 50 // 20 ms
        private const val FRAME_MS = 20L
        private const val ENV_FRAMES = 3 // 60 ms sliding RMS (hop 20 ms): smorza oscillazioni 20–120 Hz
        private const val FLOOR_BLOCK_FRAMES = 10 // blocco da 200 ms per baseline
        private const val FLOOR_WINDOW_BLOCKS = 75 // 15 s di storico a blocchi da 200 ms (p30 reale)
        private const val WARMUP_FRAMES = 75 // 1.5 s
        private const val FFT_SIZE = 4096 // ~85.3 ms @ 48 kHz -> 11.7 Hz/bin
        private const val PRE_HIST_SIZE = 35 // 700 ms di storico 20 ms per stimare attackMs reale
        private const val REFRACTORY_MS = 240L
        private const val WALK_MIN_GAP_MS = 300L
        private const val WALK_MAX_GAP_MS = 1150L
        private const val WALK_FLUSH_MS = 1350L
        private const val TONAL_TAIL_WINDOW_MS = 4000L
    }

    /** Riepilogo 1 s per le nuove colonne di campioni.csv (sempre aggiornato). */
    data class SecondMetrics(
        val subDb: Double,    // 20–120 Hz potenza media sul secondo (dBFS)
        val highDb: Double,   // 500–4000 Hz potenza media sul secondo (dBFS)
        val crestDb: Double,  // picco 20 ms (20–120 Hz) − media 1 s (dB)
    )

    @Serializable
    data class ImpactEvent(
        val startMs: Long,
        val endMs: Long,
        val durationMs: Long,
        /**
         * footstep_walk | in_room_walk | heavy_impact | structural_thud |
         * scrape_drag | in_room_noise | tonal_surge | slow_rumble
         */
        val category: String,
        val confidencePct: Int,
        val likelyExternal: Boolean,
        val peakSubDb: Double,
        val deltaSubDb: Double,
        val deltaMidDb: Double,
        val deltaHighDb: Double,
        /** deltaSubDb - deltaHighDb: positivo alto = filtrato da muro/solaio. */
        val slabDeltaDb: Double,
        /** peakSubDb - peakHighDb: pendenza spettrale assoluta durante il picco. */
        val slabRatioDb: Double,
        val attackMs: Int,
        val decayMs: Int,
        val peakHz: Double,
        val centroidHz: Double,
        val tonalityDb: Double,
        val flatness: Double,
        val subEnergyPct: Double,
        val stepCount: Int = 1,
        val cadenceHz: Double? = null,
        val stepIntervalMs: Int? = null,
        val stepJitterMs: Int? = null,
        val vibPeakDb: Double? = null,
    )

    /** Livello vibrazione corrente (dB rel 1 g) iniettato dall'accelerometro, se attivo. */
    @Volatile var vibDb: Double? = null

    private val frameSamples = max(16, sampleRate / FRAME_HZ)

    // Banchi di filtri Butterworth del 2° ordine in cascata (bandpass 4° ordine)
    private val subHpf = Biquad.highPass(sampleRate, 20.0)
    private val subLpf = Biquad.lowPass(sampleRate, 120.0)
    private val midHpf = Biquad.highPass(sampleRate, 120.0)
    private val midLpf = Biquad.lowPass(sampleRate, 350.0)
    private val highHpf = Biquad.highPass(sampleRate, 500.0)
    private val highLpf = Biquad.lowPass(sampleRate, min(4000.0, sampleRate * 0.42))

    // Accumulatori del frame corrente da 20 ms
    private var framePos = 0
    private var sumSubSq = 0.0
    private var sumMidSq = 0.0
    private var sumHighSq = 0.0

    // Finestra scorrevole 60 ms (3 frame da 20 ms, hop 20 ms) per envelope stabile su 20–120 Hz
    private val envSubLin = DoubleArray(ENV_FRAMES)
    private val envMidLin = DoubleArray(ENV_FRAMES)
    private val envHighLin = DoubleArray(ENV_FRAMES)
    private var envIdx = 0
    private var envCount = 0

    // Ring buffer PCM già passato in HPF 20 Hz (niente DC / deriva sub-sonica < 20 Hz)
    private val pcmRing = FloatArray(FFT_SIZE)
    private var pcmRingPos = 0
    private var pcmRingFilled = 0
    private val hann = DoubleArray(FFT_SIZE) { 0.5 * (1.0 - cos(2.0 * PI * it / (FFT_SIZE - 1))) }
    private val fftRe = DoubleArray(FFT_SIZE)
    private val fftIm = DoubleArray(FFT_SIZE)
    private val fftNorm = 2.0 / (FFT_SIZE * 0.5)

    // Baseline reale: 30° percentile di blocchi da 200 ms sugli ultimi 15 s (75 blocchi).
    // Non insegue i buchi Rayleigh da 20 ms e resta stabile anche durante camminate di 5 s.
    private var blkSubLinSum = 0.0
    private var blkMidLinSum = 0.0
    private var blkHighLinSum = 0.0
    private var blkFrames = 0
    private val floorRingSub = DoubleArray(FLOOR_WINDOW_BLOCKS)
    private val floorRingMid = DoubleArray(FLOOR_WINDOW_BLOCKS)
    private val floorRingHigh = DoubleArray(FLOOR_WINDOW_BLOCKS)
    private val floorScratch = DoubleArray(FLOOR_WINDOW_BLOCKS)
    private var floorRingPos = 0
    private var floorRingCount = 0
    private var floorSub = -95.0
    private var floorMid = -98.0
    private var floorHigh = -100.0
    private var framesSeen = 0L

    // Storico breve 20 ms (envelope 60 ms) per onset/attack time
    private val preSub = DoubleArray(PRE_HIST_SIZE) { -110.0 }
    private val preMs = LongArray(PRE_HIST_SIZE)
    private var preIdx = 0

    // Accumulatori per metriche al secondo (lette dal NightEngine via consumeSecondMetrics)
    private val secLock = Any()
    private var secSubLinSum = 0.0
    private var secHighLinSum = 0.0
    private var secSubPeakDb = Double.NEGATIVE_INFINITY
    private var secFrameCount = 0

    // Stato impatto singolo in corso
    private data class ActiveImpact(
        val onsetMs: Long,
        var peakMs: Long,
        var lastAboveMs: Long,
        val baseSub: Double,
        val baseMid: Double,
        val baseHigh: Double,
        var peakSubDb: Double,
        var peakMidDb: Double,
        var peakHighDb: Double,
        var maxDeltaSub: Double,
        var maxDeltaMid: Double,
        var maxDeltaHigh: Double,
        var valleySincePeakDb: Double = peakSubDb,
        var valleyMs: Long = peakMs,
        var decayMs: Int = 0,
        var decayReached: Boolean = false,
        var belowFrames: Int = 0,
        var peakSpectral: SpectralFeatures? = null,
        var settledSpectral: Boolean = false,
        var vibPeakDb: Double? = null,
        val envMs: ArrayList<Long> = ArrayList(64),
        val envSub: ArrayList<Double> = ArrayList(64),
    )

    private data class SpectralFeatures(
        val peakHz: Double,
        val centroidHz: Double,
        val tonalityDb: Double,
        val flatness: Double,
        val subEnergyPct: Double,
    )

    private data class RawTransient(
        val onsetMs: Long,
        val peakMs: Long,
        val endMs: Long,
        val durationMs: Long,
        val peakSubDb: Double,
        val peakHighDb: Double,
        val deltaSubDb: Double,
        val deltaMidDb: Double,
        val deltaHighDb: Double,
        val attackMs: Int,
        val decayMs: Int,
        val spec: SpectralFeatures,
        val vibPeakDb: Double?,
    )

    private var active: ActiveImpact? = null
    private var lastTriggerMs = Long.MIN_VALUE
    private var lastTonalAnchorEndMs = Long.MIN_VALUE
    private var lastTonalAnchorHz = 0.0
    private val walkBuffer = ArrayList<RawTransient>()

    /** Elabora un blocco PCM consegnato da CaptureEngine terminante a [chunkEndMs]. */
    fun processPcm(pcm: FloatArray, count: Int, chunkEndMs: Long) {
        if (count <= 0) return
        val n = min(count, pcm.size)
        val chunkDurMs = (n * 1000.0 / sampleRate)
        val chunkStartMs = chunkEndMs - chunkDurMs

        for (i in 0 until n) {
            val x = pcm[i].toDouble()
            val yHp20 = subHpf.process(x)
            // Salva segnale già privato di DC e deriva < 20 Hz per evitare falsi picchi a 23.4 Hz nella FFT
            pcmRing[pcmRingPos] = yHp20.toFloat()
            pcmRingPos = (pcmRingPos + 1) and (FFT_SIZE - 1)
            if (pcmRingFilled < FFT_SIZE) pcmRingFilled++

            val ySub = subLpf.process(yHp20)
            val yMid = midLpf.process(midHpf.process(x))
            val yHigh = highLpf.process(highHpf.process(x))
            sumSubSq += ySub * ySub
            sumMidSq += yMid * yMid
            sumHighSq += yHigh * yHigh
            framePos++

            if (framePos >= frameSamples) {
                val frameEndMs = (chunkStartMs + (i + 1) * 1000.0 / sampleRate).toLong()
                val subLin = 2.0 * sumSubSq / framePos
                val midLin = 2.0 * sumMidSq / framePos
                val highLin = 2.0 * sumHighSq / framePos
                sumSubSq = 0.0
                sumMidSq = 0.0
                sumHighSq = 0.0
                framePos = 0
                onFrame(subLin, midLin, highLin, frameEndMs)
            }
        }
    }

    /** Restituisce e azzera le metriche 20 ms accumulate dall'ultima chiamata (tipicamente 1 Hz). */
    fun consumeSecondMetrics(): SecondMetrics? = synchronized(secLock) {
        if (secFrameCount <= 0) return null
        val subMean = 10.0 * log10(secSubLinSum / secFrameCount + 1e-12)
        val highMean = 10.0 * log10(secHighLinSum / secFrameCount + 1e-12)
        val crest = (secSubPeakDb - subMean).coerceAtLeast(0.0)
        secSubLinSum = 0.0
        secHighLinSum = 0.0
        secSubPeakDb = Double.NEGATIVE_INFINITY
        secFrameCount = 0
        SecondMetrics(r2(subMean), r2(highMean), r1(crest))
    }

    /** Chiude eventuali impatti o camminate pendenti (fine sessione o gap). */
    fun flush(nowMs: Long) {
        active?.let { closeActive(it, nowMs) }
        active = null
        flushWalkBuffer()
    }

    fun reset() {
        subHpf.reset(); subLpf.reset()
        midHpf.reset(); midLpf.reset()
        highHpf.reset(); highLpf.reset()
        framePos = 0; sumSubSq = 0.0; sumMidSq = 0.0; sumHighSq = 0.0
        envSubLin.fill(0.0); envMidLin.fill(0.0); envHighLin.fill(0.0); envIdx = 0; envCount = 0
        pcmRing.fill(0f); pcmRingPos = 0; pcmRingFilled = 0
        blkSubLinSum = 0.0; blkMidLinSum = 0.0; blkHighLinSum = 0.0; blkFrames = 0
        floorRingPos = 0; floorRingCount = 0
        framesSeen = 0L
        floorSub = -95.0; floorMid = -98.0; floorHigh = -100.0
        preSub.fill(-110.0); preMs.fill(0L); preIdx = 0
        active = null
        lastTriggerMs = Long.MIN_VALUE
        lastTonalAnchorEndMs = Long.MIN_VALUE
        lastTonalAnchorHz = 0.0
        walkBuffer.clear()
        synchronized(secLock) {
            secSubLinSum = 0.0; secHighLinSum = 0.0
            secSubPeakDb = Double.NEGATIVE_INFINITY; secFrameCount = 0
        }
    }

    private fun onFrame(subLin20: Double, midLin20: Double, highLin20: Double, nowMs: Long) {
        val rawSubDb20 = 10.0 * log10(subLin20 + 1e-12)

        // Aggiorna accumulatori del secondo corrente (mantiene picco 20 ms per impact_crest_db)
        synchronized(secLock) {
            secSubLinSum += subLin20
            secHighLinSum += highLin20
            if (rawSubDb20 > secSubPeakDb) secSubPeakDb = rawSubDb20
            secFrameCount++
        }

        // Envelope scorrevole 60 ms (3 frame da 20 ms) con step 20 ms
        envSubLin[envIdx] = subLin20
        envMidLin[envIdx] = midLin20
        envHighLin[envIdx] = highLin20
        envIdx = (envIdx + 1) % ENV_FRAMES
        if (envCount < ENV_FRAMES) envCount++
        var sSub = 0.0; var sMid = 0.0; var sHigh = 0.0
        for (k in 0 until envCount) {
            sSub += envSubLin[k]; sMid += envMidLin[k]; sHigh += envHighLin[k]
        }
        val subDb = 10.0 * log10(sSub / envCount + 1e-12)
        val midDb = 10.0 * log10(sMid / envCount + 1e-12)
        val highDb = 10.0 * log10(sHigh / envCount + 1e-12)

        // Aggiorna baseline a blocchi da 200 ms (p30 sugli ultimi 15 s)
        blkSubLinSum += subLin20
        blkMidLinSum += midLin20
        blkHighLinSum += highLin20
        blkFrames++
        if (blkFrames >= FLOOR_BLOCK_FRAMES) {
            floorRingSub[floorRingPos] = 10.0 * log10(blkSubLinSum / blkFrames + 1e-12)
            floorRingMid[floorRingPos] = 10.0 * log10(blkMidLinSum / blkFrames + 1e-12)
            floorRingHigh[floorRingPos] = 10.0 * log10(blkHighLinSum / blkFrames + 1e-12)
            floorRingPos = (floorRingPos + 1) % FLOOR_WINDOW_BLOCKS
            if (floorRingCount < FLOOR_WINDOW_BLOCKS) floorRingCount++
            floorSub = ringPercentile(floorRingSub, floorRingCount, 0.30)
            floorMid = ringPercentile(floorRingMid, floorRingCount, 0.30)
            floorHigh = ringPercentile(floorRingHigh, floorRingCount, 0.30)
            blkSubLinSum = 0.0; blkMidLinSum = 0.0; blkHighLinSum = 0.0; blkFrames = 0
        }

        framesSeen++
        if (floorRingCount == 0) {
            // Primi 200 ms: inizializza subito il fondo
            if (framesSeen == 1L) {
                floorSub = subDb; floorMid = midDb; floorHigh = highDb
            } else {
                floorSub = floorSub * 0.8 + subDb * 0.2
                floorMid = floorMid * 0.8 + midDb * 0.2
                floorHigh = floorHigh * 0.8 + highDb * 0.2
            }
        }

        // Flush camminata pendente se non arrivano nuovi passi entro WALK_FLUSH_MS
        if (walkBuffer.isNotEmpty() && nowMs - walkBuffer.last().peakMs > WALK_FLUSH_MS) {
            flushWalkBuffer()
        }

        val cur = active
        if (cur != null) {
            val dSub = subDb - cur.baseSub
            val dMid = midDb - cur.baseMid
            val dHigh = highDb - cur.baseHigh
            if (cur.envMs.size < 200) {
                cur.envMs.add(nowMs)
                cur.envSub.add(subDb)
            }
            if (subDb > cur.peakSubDb) {
                cur.peakSubDb = subDb
                cur.peakMs = nowMs
                cur.valleySincePeakDb = subDb
                cur.valleyMs = nowMs
                cur.decayReached = false
                cur.peakSpectral = extractSpectralFeatures()
                cur.settledSpectral = (nowMs - cur.onsetMs >= 90L)
            } else {
                if (subDb < cur.valleySincePeakDb) {
                    cur.valleySincePeakDb = subDb
                    cur.valleyMs = nowMs
                }
                if (!cur.settledSpectral && nowMs - cur.onsetMs >= 90L && subDb >= cur.peakSubDb - 3.0) {
                    // Finestra FFT 85 ms completamente riempita su segnali sostenuti (es. spunto frigo/motore)
                    cur.peakSpectral = extractSpectralFeatures()
                    cur.settledSpectral = true
                }
            }
            if (midDb > cur.peakMidDb) cur.peakMidDb = midDb
            if (highDb > cur.peakHighDb) cur.peakHighDb = highDb
            if (dSub > cur.maxDeltaSub) cur.maxDeltaSub = dSub
            if (dMid > cur.maxDeltaMid) cur.maxDeltaMid = dMid
            if (dHigh > cur.maxDeltaHigh) cur.maxDeltaHigh = dHigh
            vibDb?.takeIf { it.isFinite() }?.let { v ->
                if (cur.vibPeakDb == null || v > cur.vibPeakDb!!) cur.vibPeakDb = v
            }

            if (!cur.decayReached && nowMs > cur.peakMs && subDb <= cur.peakSubDb - 6.0) {
                cur.decayMs = (nowMs - cur.peakMs).toInt().coerceAtLeast(FRAME_MS.toInt())
                cur.decayReached = true
            }

            val subCloseThr = max(cur.baseSub + 5.0, cur.peakSubDb - 14.0)
            val highCloseThr = max(cur.baseHigh + 6.0, cur.peakHighDb - 14.0)
            val stillAbove = subDb >= subCloseThr || (cur.maxDeltaHigh >= 12.0 && highDb >= highCloseThr)

            // Re-onset: nuovo passo/colpo netto dopo una valle >= 7 dB sotto il picco precedente
            val reOnset = nowMs - cur.peakMs >= 260L &&
                cur.valleySincePeakDb <= cur.peakSubDb - 7.0 &&
                subDb - cur.valleySincePeakDb >= 5.0 &&
                subDb >= cur.baseSub + 8.5 &&
                subDb >= -78.5
            if (reOnset) {
                val splitEnd = max(cur.peakMs, cur.valleyMs)
                closeActive(cur, splitEnd)
                lastTriggerMs = nowMs
                active = ActiveImpact(
                    onsetMs = cur.valleyMs,
                    peakMs = nowMs,
                    lastAboveMs = nowMs,
                    baseSub = cur.baseSub,
                    baseMid = cur.baseMid,
                    baseHigh = cur.baseHigh,
                    peakSubDb = subDb,
                    peakMidDb = midDb,
                    peakHighDb = highDb,
                    maxDeltaSub = subDb - cur.baseSub,
                    maxDeltaMid = midDb - cur.baseMid,
                    maxDeltaHigh = highDb - cur.baseHigh,
                    peakSpectral = extractSpectralFeatures(),
                    vibPeakDb = vibDb?.takeIf { it.isFinite() },
                ).also {
                    it.envMs.add(nowMs)
                    it.envSub.add(subDb)
                }
            } else {
                if (stillAbove) {
                    cur.lastAboveMs = nowMs
                    cur.belowFrames = 0
                } else {
                    cur.belowFrames++
                }

                // Chiudi dopo 60 ms (3 frame) sotto soglia o durata massima 3.5 s
                if (cur.belowFrames >= 3 || nowMs - cur.onsetMs >= 3500L) {
                    closeActive(cur, nowMs)
                    active = null
                }
            }
        } else if (framesSeen > WARMUP_FRAMES) {
            val dSub = subDb - floorSub
            val dHigh = highDb - floorHigh
            val triggerSub = (dSub >= 9.0 && subDb >= -78.0) || (dSub >= 11.5 && subDb >= -81.0)
            val triggerInRoom = dHigh >= 14.0 && highDb >= -82.0 && dSub >= 5.0
            val refractoryOk = lastTriggerMs == Long.MIN_VALUE || nowMs - lastTriggerMs >= REFRACTORY_MS
            if ((triggerSub || triggerInRoom) && refractoryOk) {
                val onset = findOnsetMs(floorSub + 5.0, nowMs)
                lastTriggerMs = nowMs
                active = ActiveImpact(
                    onsetMs = onset,
                    peakMs = nowMs,
                    lastAboveMs = nowMs,
                    baseSub = floorSub,
                    baseMid = floorMid,
                    baseHigh = floorHigh,
                    peakSubDb = subDb,
                    peakMidDb = midDb,
                    peakHighDb = highDb,
                    maxDeltaSub = dSub,
                    maxDeltaMid = midDb - floorMid,
                    maxDeltaHigh = dHigh,
                    peakSpectral = extractSpectralFeatures(),
                    vibPeakDb = vibDb?.takeIf { it.isFinite() },
                ).also {
                    it.envMs.add(nowMs)
                    it.envSub.add(subDb)
                }
            }
        }

        preSub[preIdx] = subDb
        preMs[preIdx] = nowMs
        preIdx = (preIdx + 1) % PRE_HIST_SIZE
    }

    private fun ringPercentile(ring: DoubleArray, count: Int, q: Double): Double {
        if (count <= 0) return -95.0
        for (i in 0 until count) floorScratch[i] = ring[i]
        java.util.Arrays.sort(floorScratch, 0, count)
        val idx = ((count - 1) * q).roundToInt().coerceIn(0, count - 1)
        return floorScratch[idx]
    }

    private fun findOnsetMs(thrDb: Double, fallbackMs: Long): Long {
        var onset = fallbackMs - FRAME_MS
        for (back in 1 until PRE_HIST_SIZE) {
            val idx = (preIdx - back + PRE_HIST_SIZE) % PRE_HIST_SIZE
            val t = preMs[idx]
            if (t <= 0L) break
            if (preSub[idx] >= thrDb) {
                onset = t
            } else {
                break
            }
        }
        return min(onset, fallbackMs)
    }

    private fun closeActive(cur: ActiveImpact, nowMs: Long) {
        // Calcola onset ed end effettivi relativi al picco (-12 dB dal picco) così un lieve brusio
        // precedente/successivo non allunga falsamente attackMs e durationMs trasformando un botto in scrape_drag.
        val relThr = max(cur.baseSub + 5.0, cur.peakSubDb - 12.0)
        var effOnset = cur.onsetMs
        var effEnd = max(cur.lastAboveMs, cur.peakMs)
        if (cur.envMs.isNotEmpty()) {
            var peakIdx = cur.envMs.indexOfFirst { it >= cur.peakMs }
            if (peakIdx < 0) peakIdx = cur.envMs.lastIndex
            // Risali all'indietro dal picco finché il segnale resta sopra relThr
            var i = peakIdx
            while (i > 0 && cur.envSub[i - 1] >= relThr) i--
            effOnset = if (i == 0) cur.onsetMs else cur.envMs[i]
            // Avanza dal picco finché il segnale resta sopra relThr (per durata effettiva)
            var j = peakIdx
            while (j + 1 < cur.envMs.size && cur.envSub[j + 1] >= relThr) j++
            effEnd = max(cur.peakMs, cur.envMs[j])
        }
        effOnset = min(effOnset, cur.peakMs)
        effEnd = min(max(effEnd, cur.peakMs), max(nowMs, cur.peakMs))

        val durMs = max(FRAME_MS, effEnd - effOnset)
        val attackMs = max(FRAME_MS.toInt(), (cur.peakMs - effOnset).toInt())
        val decayMs = if (cur.decayReached) cur.decayMs else max(FRAME_MS.toInt(), (effEnd - cur.peakMs).toInt())
        val spec = cur.peakSpectral ?: extractSpectralFeatures()

        val tr = RawTransient(
            onsetMs = effOnset,
            peakMs = cur.peakMs,
            endMs = effEnd,
            durationMs = durMs,
            peakSubDb = cur.peakSubDb,
            peakHighDb = cur.peakHighDb,
            deltaSubDb = cur.maxDeltaSub,
            deltaMidDb = cur.maxDeltaMid,
            deltaHighDb = cur.maxDeltaHigh,
            attackMs = attackMs,
            decayMs = decayMs,
            spec = spec,
            vibPeakDb = cur.vibPeakDb,
        )

        // Candidato a far parte di una sequenza di passi?
        val isStrongTonal = isStrongTonalBurst(tr.spec)
        val isTonalTail = isTonalTailFragment(tr, isInRoomSingle(tr))
        val isTonalBurst = isStrongTonal || isTonalTail
        val isStepCandidate = tr.durationMs <= 680L &&
            tr.attackMs <= 180 &&
            tr.deltaSubDb >= 8.0 &&
            !isTonalBurst

        if (isStepCandidate) {
            if (walkBuffer.isNotEmpty()) {
                val gap = tr.peakMs - walkBuffer.last().peakMs
                if (gap in WALK_MIN_GAP_MS..WALK_MAX_GAP_MS) {
                    walkBuffer.add(tr)
                    return
                } else {
                    flushWalkBuffer()
                }
            }
            walkBuffer.add(tr)
        } else {
            flushWalkBuffer()
            onImpact(classifySingle(tr))
        }
    }

    private fun flushWalkBuffer() {
        if (walkBuffer.isEmpty()) return
        if (walkBuffer.size >= 3) {
            val walk = tryBuildWalk(walkBuffer)
            if (walk != null) {
                walkBuffer.clear()
                onImpact(walk)
                return
            }
        }
        for (tr in walkBuffer) {
            onImpact(classifySingle(tr))
        }
        walkBuffer.clear()
    }

    private fun tryBuildWalk(steps: List<RawTransient>): ImpactEvent? {
        val n = steps.size
        if (n < 3) return null
        val gaps = DoubleArray(n - 1) { (steps[it + 1].peakMs - steps[it].peakMs).toDouble() }
        val sortedGaps = gaps.copyOf().also { it.sort() }
        val medGap = sortedGaps[sortedGaps.size / 2]
        if (medGap < WALK_MIN_GAP_MS || medGap > WALK_MAX_GAP_MS) return null
        val cadence = 1000.0 / medGap
        if (cadence < 0.85 || cadence > 3.2) return null

        val meanGap = gaps.average()
        val jitter = sqrt(gaps.sumOf { (it - meanGap) * (it - meanGap) } / gaps.size)
        val cv = jitter / medGap
        // Passo umano reale: irregolarità moderata (CV <= 0.45)
        if (cv > 0.45 && jitter > 240.0) return null

        val medDeltaSub = medianOf(steps.map { it.deltaSubDb })
        val medDeltaMid = medianOf(steps.map { it.deltaMidDb })
        val medDeltaHigh = medianOf(steps.map { it.deltaHighDb })
        val slabDelta = medDeltaSub - medDeltaHigh
        val medPeakSub = medianOf(steps.map { it.peakSubDb })
        val medPeakHigh = medianOf(steps.map { it.peakHighDb })
        val medAttack = medianOf(steps.map { it.attackMs.toDouble() }).roundToInt()
        val medDecay = medianOf(steps.map { it.decayMs.toDouble() }).roundToInt()
        val medPeakHz = medianOf(steps.map { it.spec.peakHz })
        val medCentroid = medianOf(steps.map { it.spec.centroidHz })
        val medTonality = medianOf(steps.map { it.spec.tonalityDb })
        val medFlatness = medianOf(steps.map { it.spec.flatness })
        val medSubPct = medianOf(steps.map { it.spec.subEnergyPct })
        val vibPeak = steps.mapNotNull { it.vibPeakDb }.maxOrNull()

        // Distinzione critica: passi filtrati dal solaio/muro (vicini) vs passi nella tua stanza
        val closeMicHigh = medDeltaHigh >= 13.0 && medPeakHigh >= -84.0 && slabDelta < 10.0
        val isExternalSlab = !closeMicHigh && (
            (slabDelta >= 4.0 && medSubPct >= 52.0) ||
                (slabDelta >= 6.0 && medCentroid <= 210.0)
            )
        val category = if (isExternalSlab) CAT_FOOTSTEP_WALK else CAT_IN_ROOM_WALK

        // Scoring di confidenza trasparente (50..98)
        var score = 48.0
        if (n >= 4) score += 12.0
        if (n >= 6) score += 8.0
        if (cadence in 1.25..2.35) score += 10.0 else if (cadence in 1.0..2.7) score += 5.0
        if (cv <= 0.22) score += 10.0 else if (cv <= 0.35) score += 5.0
        if (isExternalSlab && slabDelta >= 8.0) score += 10.0
        else if (isExternalSlab && slabDelta >= 5.0) score += 5.0
        if (!isExternalSlab && medDeltaHigh >= 6.0) score += 8.0
        if (medTonality < 8.0) score += 4.0
        if (vibPeak != null && vibPeak > -60.0) score += 4.0
        val conf = score.roundToInt().coerceIn(45, 98)

        return ImpactEvent(
            startMs = steps.first().onsetMs,
            endMs = steps.last().endMs,
            durationMs = max(FRAME_MS, steps.last().endMs - steps.first().onsetMs),
            category = category,
            confidencePct = conf,
            likelyExternal = isExternalSlab,
            peakSubDb = r2(steps.maxOf { it.peakSubDb }),
            deltaSubDb = r1(medDeltaSub),
            deltaMidDb = r1(medDeltaMid),
            deltaHighDb = r1(medDeltaHigh),
            slabDeltaDb = r1(slabDelta),
            slabRatioDb = r1(medPeakSub - medPeakHigh),
            attackMs = medAttack,
            decayMs = medDecay,
            peakHz = r1(medPeakHz),
            centroidHz = r1(medCentroid),
            tonalityDb = r1(medTonality),
            flatness = r2(medFlatness),
            subEnergyPct = r1(medSubPct),
            stepCount = n,
            cadenceHz = r2(cadence),
            stepIntervalMs = medGap.roundToInt(),
            stepJitterMs = jitter.roundToInt(),
            vibPeakDb = vibPeak?.let(::r2),
        )
    }

    private fun isInRoomSingle(tr: RawTransient): Boolean {
        val slabDelta = tr.deltaSubDb - tr.deltaHighDb
        val sp = tr.spec
        // Colpi/sfregamenti su cuscino o materasso vicini al microfono: alta banda 500–4000 Hz
        // nonostante un forte sub locale, che attraverso un solaio in cemento verrebbe attenuata.
        val closeMicPillowHit = tr.deltaHighDb >= 14.0 && tr.peakHighDb >= -84.0 && slabDelta < 12.0
        return closeMicPillowHit ||
            (tr.deltaHighDb >= 6.0 && tr.peakHighDb >= -90.0 && slabDelta < 4.0) ||
            (sp.centroidHz >= 320.0 && sp.subEnergyPct < 45.0)
    }

    private fun isStrongTonalBurst(sp: SpectralFeatures): Boolean {
        // Richiede peakHz >= 32 Hz per escludere il bordo sub-sonico (~23 Hz)
        return sp.peakHz >= 32.0 && (
            (sp.tonalityDb >= 15.0 && sp.flatness < 0.09 && sp.subEnergyPct >= 60.0) ||
                (sp.tonalityDb >= 20.0 && sp.subEnergyPct >= 65.0)
            )
    }

    private fun isTonalTailFragment(tr: RawTransient, isInRoom: Boolean): Boolean {
        if (isInRoom || lastTonalAnchorEndMs == Long.MIN_VALUE) return false
        val dt = tr.onsetMs - lastTonalAnchorEndMs
        if (dt < -500L || dt > TONAL_TAIL_WINDOW_MS) return false
        val sp = tr.spec
        val slabDelta = tr.deltaSubDb - tr.deltaHighDb
        return sp.peakHz >= 32.0 &&
            abs(sp.peakHz - lastTonalAnchorHz) <= 18.0 &&
            sp.tonalityDb >= 11.5 &&
            sp.subEnergyPct >= 55.0 &&
            slabDelta >= 5.0
    }

    private fun classifySingle(tr: RawTransient): ImpactEvent {
        val slabDelta = tr.deltaSubDb - tr.deltaHighDb
        val slabRatio = tr.peakSubDb - tr.peakHighDb
        val sp = tr.spec

        val isInRoom = isInRoomSingle(tr)
        val isStrongTonal = !isInRoom && isStrongTonalBurst(sp)
        val isTonalTail = isTonalTailFragment(tr, isInRoom)
        val isTonal = isStrongTonal || isTonalTail
        if (isStrongTonal) {
            lastTonalAnchorEndMs = tr.endMs
            lastTonalAnchorHz = sp.peakHz
        }

        // Botti/porte forti reali: richiede picco assoluto >= -68 dBFS (o salto netto >= +16 dB)
        // così piccoli tonfi morbidi (-74/-78 dBFS) nel silenzio notturno restano structural_thud.
        val isHeavyImpact = tr.attackMs <= 140 && tr.durationMs <= 650 && slabDelta >= 5.0 && (
            (tr.peakSubDb >= -68.0 && tr.deltaSubDb >= 12.5) ||
                (tr.deltaSubDb >= 16.0 && tr.peakSubDb >= -73.0)
            )
        val isSlowRumble = tr.attackMs >= 220 && tr.durationMs >= 700 && tr.deltaSubDb < 16.0
        val isScrapeDrag = tr.durationMs >= 450 && tr.deltaMidDb >= 6.5 && slabDelta >= 0.5 &&
            (tr.attackMs >= 100 || tr.durationMs >= 650)

        val (category, likelyExternal, conf) = when {
            isInRoom -> Triple(CAT_IN_ROOM_NOISE, false, (60 + max(0.0, tr.deltaHighDb - 5.0) * 2.5 + if (sp.centroidHz > 450) 10 else 0).roundToInt().coerceIn(55, 95))
            isTonal -> Triple(CAT_TONAL_SURGE, false, (65 + max(0.0, sp.tonalityDb - 14.0) * 2.0).roundToInt().coerceIn(60, 96))
            isHeavyImpact -> Triple(
                CAT_HEAVY_IMPACT,
                true,
                (62 + min(18.0, (tr.deltaSubDb - 10.0) * 2.0) + min(14.0, (slabDelta - 4.0) * 1.5)).roundToInt().coerceIn(60, 96),
            )
            isSlowRumble -> Triple(CAT_SLOW_RUMBLE, true, (62 + min(20.0, tr.durationMs / 100.0)).roundToInt().coerceIn(55, 90))
            isScrapeDrag -> Triple(CAT_SCRAPE_DRAG, slabDelta >= 3.5, (58 + min(22.0, tr.deltaMidDb * 1.5)).roundToInt().coerceIn(52, 88))
            else -> Triple(
                CAT_STRUCTURAL_THUD,
                slabDelta >= 3.0 && sp.subEnergyPct >= 50.0,
                (52 + min(20.0, max(0.0, slabDelta) * 2.0)).roundToInt().coerceIn(45, 82),
            )
        }

        return ImpactEvent(
            startMs = tr.onsetMs,
            endMs = tr.endMs,
            durationMs = tr.durationMs,
            category = category,
            confidencePct = conf,
            likelyExternal = likelyExternal,
            peakSubDb = r2(tr.peakSubDb),
            deltaSubDb = r1(tr.deltaSubDb),
            deltaMidDb = r1(tr.deltaMidDb),
            deltaHighDb = r1(tr.deltaHighDb),
            slabDeltaDb = r1(slabDelta),
            slabRatioDb = r1(slabRatio),
            attackMs = tr.attackMs,
            decayMs = tr.decayMs,
            peakHz = r1(sp.peakHz),
            centroidHz = r1(sp.centroidHz),
            tonalityDb = r1(sp.tonalityDb),
            flatness = r2(sp.flatness),
            subEnergyPct = r1(sp.subEnergyPct),
            stepCount = 1,
            vibPeakDb = tr.vibPeakDb?.let(::r2),
        )
    }

    /** FFT breve 4096-pt (~85 ms) centrata sul picco appena catturato: zero costo a riposo. */
    private fun extractSpectralFeatures(): SpectralFeatures {
        if (pcmRingFilled < FFT_SIZE / 2) {
            return SpectralFeatures(60.0, 120.0, 4.0, 0.3, 60.0)
        }
        // Copia gli ultimi FFT_SIZE campioni (già HPF 20 Hz) rimuovendo eventuale offset DC residuo
        val start = pcmRingPos
        var dc = 0.0
        for (i in 0 until FFT_SIZE) dc += pcmRing[(start + i) and (FFT_SIZE - 1)].toDouble()
        dc /= FFT_SIZE
        for (i in 0 until FFT_SIZE) {
            val s = pcmRing[(start + i) and (FFT_SIZE - 1)].toDouble() - dc
            fftRe[i] = s * hann[i]
            fftIm[i] = 0.0
        }
        fftInPlace(fftRe, fftIm)

        val binHz = sampleRate.toDouble() / FFT_SIZE
        val b20 = max(1, (20.0 / binHz).roundToInt())
        val b120 = min(FFT_SIZE / 2 - 1, (120.0 / binHz).roundToInt())
        val b250 = min(FFT_SIZE / 2 - 1, (250.0 / binHz).roundToInt())
        val b4000 = min(FFT_SIZE / 2 - 1, (4000.0 / binHz).roundToInt())

        var maxMagSq = -1.0
        var maxIdx = b20
        val subDbs = ArrayList<Double>(b120 - b20 + 1)
        var logSum = 0.0
        var linSumSub = 0.0
        var countSub = 0

        var totalPow = 0.0
        var subPow = 0.0
        var weightedFreq = 0.0

        for (k in b20..b4000) {
            val mag = hypot(fftRe[k], fftIm[k]) * fftNorm
            val p = mag * mag + 1e-24
            totalPow += p
            weightedFreq += (k * binHz) * p
            if (k <= b120) {
                subPow += p
                val db = 10.0 * log10(p)
                subDbs.add(db)
                logSum += ln(p)
                linSumSub += p
                countSub++
            }
            if (k <= b250 && p > maxMagSq) {
                maxMagSq = p
                maxIdx = k
            }
        }

        // Interpolazione parabolica sul picco in 20–250 Hz
        var peakHz = maxIdx * binHz
        if (maxIdx in (b20 + 1) until b250) {
            val a = 10.0 * log10(magSq(maxIdx - 1))
            val b = 10.0 * log10(magSq(maxIdx))
            val c = 10.0 * log10(magSq(maxIdx + 1))
            val denom = a - 2.0 * b + c
            if (abs(denom) > 1e-9) {
                peakHz = (maxIdx + (0.5 * (a - c) / denom).coerceIn(-0.5, 0.5)) * binHz
            }
        }

        // Tonalità e flatness sulla banda strutturale 20–120 Hz (non inquinata dal rolloff 120–250 Hz)
        subDbs.sort()
        val medDb = if (subDbs.isEmpty()) -120.0 else subDbs[subDbs.size / 2]
        val peakDb = 10.0 * log10(max(1e-24, maxMagSq))
        val tonality = (peakDb - medDb).coerceAtLeast(0.0)

        // Spectral flatness (Wiener entropy) su 20–120 Hz
        val flatness = if (countSub > 0 && linSumSub > 1e-24) {
            (exp(logSum / countSub) / (linSumSub / countSub)).coerceIn(0.0, 1.0)
        } else 0.0

        val centroid = if (totalPow > 1e-24) (weightedFreq / totalPow).coerceIn(20.0, 4000.0) else 100.0
        val subPct = if (totalPow > 1e-24) (subPow / totalPow * 100.0).coerceIn(0.0, 100.0) else 0.0
        return SpectralFeatures(peakHz, centroid, tonality, flatness, subPct)
    }

    private fun magSq(k: Int): Double {
        val m = hypot(fftRe[k], fftIm[k]) * fftNorm
        return m * m + 1e-24
    }

    private fun medianOf(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val a = xs.toDoubleArray().also { it.sort() }
        val m = a.size / 2
        return if (a.size % 2 == 1) a[m] else 0.5 * (a[m - 1] + a[m])
    }

    private fun r1(v: Double) = (v * 10.0).roundToInt() / 10.0
    private fun r2(v: Double) = (v * 100.0).roundToInt() / 100.0

    private fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 0 until n - 1) {
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
            var m = n shr 1
            while (j >= m && m > 0) { j -= m; m = m shr 1 }
            j += m
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wRe = cos(ang); val wIm = sin(ang)
            var i = 0
            while (i < n) {
                var curRe = 1.0; var curIm = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val i1 = i + k; val i2 = i + k + half
                    val bRe = re[i2] * curRe - im[i2] * curIm
                    val bIm = re[i2] * curIm + im[i2] * curRe
                    re[i2] = re[i1] - bRe; im[i2] = im[i1] - bIm
                    re[i1] += bRe; im[i1] += bIm
                    val nRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Filtro Butterworth del 2° ordine (Direct Form II Transposed in Double). */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() { z1 = 0.0; z2 = 0.0 }

        companion object {
            private val SQRT2 = sqrt(2.0)

            fun lowPass(fs: Int, fc: Double): Biquad {
                val k = tan(PI * fc / fs)
                val kk = k * k
                val norm = 1.0 / (1.0 + SQRT2 * k + kk)
                val b0 = kk * norm
                return Biquad(b0, 2.0 * b0, b0, 2.0 * (kk - 1.0) * norm, (1.0 - SQRT2 * k + kk) * norm)
            }

            fun highPass(fs: Int, fc: Double): Biquad {
                val k = tan(PI * fc / fs)
                val kk = k * k
                val norm = 1.0 / (1.0 + SQRT2 * k + kk)
                return Biquad(norm, -2.0 * norm, norm, 2.0 * (kk - 1.0) * norm, (1.0 - SQRT2 * k + kk) * norm)
            }
        }
    }
}
