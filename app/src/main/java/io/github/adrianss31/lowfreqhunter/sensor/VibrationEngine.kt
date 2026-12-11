package io.github.adrianss31.lowfreqhunter.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stima spettrale a banda stretta (Goertzel con finestra di Hann) su segnali
 * accelerometrici 3-assi. Invariante all'orientamento del telefono (somma
 * energetica dei 3 assi X, Y, Z): riduce il noise floor MEMS di ~15–20 dB
 * sulle singole frequenze rispetto all'RMS broadband.
 *
 * Kotlin puro: testabile su JVM.
 */
object VibSpectrum {
    /**
     * Ritorna il livello in dB rel 1 g per ciascuna frequenza in [targets]
     * (id → Hz) rigorosamente sotto Nyquist (`sampleRateHz * 0.48`).
     */
    fun narrowbandDb(
        xs: DoubleArray,
        ys: DoubleArray,
        zs: DoubleArray,
        n: Int,
        sampleRateHz: Double,
        targets: Map<String, Double>,
    ): Map<String, Double> {
        if (n < 16 || sampleRateHz <= 0.0 || targets.isEmpty()) return emptyMap()
        val nyq = sampleRateHz * 0.48
        val out = HashMap<String, Double>(targets.size)
        // finestra di Hann (guadagno coerente 0.5)
        val win = DoubleArray(n) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1))) }
        val scale = 2.0 / (n * 0.5) // ampiezza picco sinusoide -> /sqrt(2) per RMS
        val rmsScaleSq = (scale * scale) / 2.0
        for ((id, freq) in targets) {
            if (freq <= 0.5 || freq >= nyq) continue
            val w = 2.0 * PI * freq / sampleRateHz
            val coeff = 2.0 * cos(w)
            val cosW = cos(w)
            val sinW = sin(w)
            val px = goertzelPower(xs, win, n, coeff, cosW, sinW)
            val py = goertzelPower(ys, win, n, coeff, cosW, sinW)
            val pz = goertzelPower(zs, win, n, coeff, cosW, sinW)
            val rmsSq = (px + py + pz) * rmsScaleSq
            out[id] = 10.0 * log10(rmsSq + 1e-14)
        }
        return out
    }

    private fun goertzelPower(
        data: DoubleArray,
        win: DoubleArray,
        n: Int,
        coeff: Double,
        cosW: Double,
        sinW: Double,
    ): Double {
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            val s0 = data[i] * win[i] + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val re = s1 - s2 * cosW
        val im = s2 * sinW
        return re * re + im * im
    }
}

/** Lettura di un secondo dal canale vibrazioni. */
data class VibReading(
    val broadbandDb: Double,
    val bandDb: Map<String, Double>,
    val sampleRateHz: Int,
) {
    /** Livello effettivo: picco sulle bande sintonizzate se richiesto e disponibile, altrimenti broadband. */
    fun effectiveDb(bandTuned: Boolean): Double =
        if (bandTuned && bandDb.isNotEmpty()) bandDb.values.max() else broadbandDb
}

/**
 * Canale vibrazioni "V": accelerometro alla massima frequenza disponibile,
 * high-pass per togliere gravità e inclinazione, RMS broadband + Goertzel
 * a banda stretta sulle frequenze target (dB rel 1 g).
 */
class VibrationEngine(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    val available: Boolean get() = sensor != null

    @Volatile var targetBands: Map<String, Double> = emptyMap()
    @Volatile var bandTuned: Boolean = true

    private var onLevel: ((Double) -> Unit)? = null
    private var onReading: ((VibReading) -> Unit)? = null

    // high-pass: media mobile esponenziale sottratta per asse
    private var emaX = 0.0
    private var emaY = 0.0
    private var emaZ = 0.0
    private var initialized = false
    private val alpha = 0.995

    // accumulo del secondo corrente (fino a 1024 campioni/s)
    private var bufX = DoubleArray(1024)
    private var bufY = DoubleArray(1024)
    private var bufZ = DoubleArray(1024)
    private var sumSq = 0.0
    private var count = 0
    private var curSec = -1L

    fun start(
        onLevel: (Double) -> Unit,
        targets: Map<String, Double> = emptyMap(),
        tuned: Boolean = true,
        onReading: ((VibReading) -> Unit)? = null,
    ): Boolean {
        val s = sensor ?: return false
        this.onLevel = onLevel
        this.onReading = onReading
        this.targetBands = targets
        this.bandTuned = tuned
        initialized = false
        sumSq = 0.0
        count = 0
        curSec = -1L
        return sm.registerListener(this, s, SensorManager.SENSOR_DELAY_FASTEST)
    }

    fun stop() {
        sm.unregisterListener(this)
        onLevel = null
        onReading = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0].toDouble()
        val y = event.values[1].toDouble()
        val z = event.values[2].toDouble()
        if (!initialized) {
            emaX = x; emaY = y; emaZ = z
            initialized = true
            return
        }
        emaX = alpha * emaX + (1 - alpha) * x
        emaY = alpha * emaY + (1 - alpha) * y
        emaZ = alpha * emaZ + (1 - alpha) * z
        val hx = (x - emaX) / SensorManager.GRAVITY_EARTH
        val hy = (y - emaY) / SensorManager.GRAVITY_EARTH
        val hz = (z - emaZ) / SensorManager.GRAVITY_EARTH
        val g2 = hx * hx + hy * hy + hz * hz
        sumSq += g2
        if (count >= bufX.size) {
            bufX = bufX.copyOf(bufX.size * 2)
            bufY = bufY.copyOf(bufY.size * 2)
            bufZ = bufZ.copyOf(bufZ.size * 2)
        }
        bufX[count] = hx
        bufY[count] = hy
        bufZ[count] = hz
        count++

        val sec = event.timestamp / 1_000_000_000L
        if (curSec == -1L) curSec = sec
        if (sec != curSec && count > 0) {
            val rms = sqrt(sumSq / count)
            val bb = 20.0 * log10(rms + 1e-7)
            val bands = VibSpectrum.narrowbandDb(bufX, bufY, bufZ, count, count.toDouble(), targetBands)
            val reading = VibReading(bb, bands, count)
            onReading?.invoke(reading)
            onLevel?.invoke(reading.effectiveDb(bandTuned))
            sumSq = 0.0
            count = 0
            curSec = sec
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
