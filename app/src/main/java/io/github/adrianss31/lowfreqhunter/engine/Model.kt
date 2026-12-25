package io.github.adrianss31.lowfreqhunter.engine

import kotlinx.serialization.Serializable

/** Banda di frequenza monitorata (port del modello dinamico della PWA). */
@Serializable
data class BandCfg(
    val id: String,
    val enabled: Boolean = true,
    val center: Double,
    val width: Double,
    val thr: Double,
) {
    val lo: Double get() = maxOf(1.0, center - width)
    val hi: Double get() = center + width
    val label: String get() = "${center.toInt()} Hz"
    val labelWide: String get() = "${center.toInt()} Hz ±${width.toInt()}"
}

/** Canale vibrazioni da accelerometro ("V"). Livelli in dB rel 1 g. */
@Serializable
data class VibCfg(
    val enabled: Boolean = false,
    val thr: Double = -55.0,
    /** Se true, filtra l'accelerometro (Goertzel) sulle stesse frequenze delle bande audio. */
    val bandTuned: Boolean = true,
)

@Serializable
data class EngineCfg(
    val bands: List<BandCfg> = listOf(
        BandCfg("A", center = 50.0, width = 5.0, thr = -55.0),
        BandCfg("B", center = 100.0, width = 5.0, thr = -55.0),
    ),
    val minOnS: Int = 10,
    val minOffS: Int = 15,
    val hystDb: Double = 3.0,
    /**
     * Prominenza tonale minima (dB sopra le spalle laterali) per aprire un evento.
     * 0 = disattivato (solo soglia assoluta dBFS). Valori tipici: 4–8 dB per
     * ignorare rumori broadband (traffico, porte) tenendo i ronzii tonali deboli.
     */
    val minProminenceDb: Double = 0.0,
    val fftSize: Int = 32768,
    val smoothNight: Double = 0.3,
    val smoothLive: Double = 0.5,
    val vib: VibCfg = VibCfg(),
    val pulseEnabled: Boolean = true,
    val clipsEnabled: Boolean = false,
    val clipSeconds: Int = 20,
    val clipsMax: Int = 12,
) {
    fun band(id: String): BandCfg? = bands.find { it.id == id }
    fun enabledBands(): List<BandCfg> = bands.filter { it.enabled }

    // Nome visibile di un canale (banda audio, vibrazioni o gap): mai la
    // lettera interna — sempre la frequenza. Vale anche per gli id salvati
    // nelle sessioni vecchie, risolti sulla cfg snapshot della sessione.
    fun channelLabel(id: String): String = when (id) {
        Channels.VIB -> "Vibraz."
        Channels.GAP -> "gap"
        else -> band(id)?.let { "${it.center.toInt()} Hz" } ?: id
    }

    /** Versione compatta per spazi stretti (widget, assi): solo il numero. */
    fun channelShort(id: String): String = when (id) {
        Channels.VIB -> "VIB"
        Channels.GAP -> "gap"
        else -> band(id)?.let { "${it.center.toInt()}" } ?: id
    }

    /** Ordina i canali per frequenza crescente; vibrazioni in fondo. */
    fun channelSortKey(id: String): Double = when (id) {
        Channels.VIB -> Double.MAX_VALUE
        Channels.GAP -> Double.MAX_VALUE - 1
        else -> band(id)?.center ?: 1e8
    }
}

/** Id speciali usati nel campo band degli eventi. */
object Channels {
    const val VIB = "V"
    const val GAP = "gap"
}

/** Tipo di evento: continuo (macchina a stati) o pulsante (raffiche brevi). */
object EventKind {
    const val STEADY = "steady"
    const val PULSE = "pulse"
}

data class SampleData(
    val t: Long,                    // epoch secondi
    val lv: Map<String, Double>,    // livello per banda (dBFS)
    val ref: Double,                // broadband 20–500 Hz (dBFS)
    val domHz: Double,              // frequenza dominante 20–200 Hz
    val vibDb: Double?,             // canale V (dB rel 1 g), null se disattivo
    val battPct: Int?,              // livello batteria
    val prom: Map<String, Double> = emptyMap(), // prominenza tonale per banda (dB)
    val subDb: Double? = null,      // banda strutturale 20–120 Hz (dBFS)
    val highDb: Double? = null,     // banda aerea/stanza 500–4000 Hz (dBFS)
    val crestDb: Double? = null,    // impulsività sub-secondo: picco 20 ms − media 1 s (dB)
)

/** Statistiche strutturate di un evento pulsante (raffiche ripetute). */
@Serializable
data class PulseMeta(
    val burstCount: Int,
    val medianPeriodS: Double? = null,
    val periodJitterS: Double? = null,
    val medianOnS: Double? = null,
    val dutyCyclePct: Double? = null,
)

data class EventData(
    val band: String,               // lettera banda, "V" o "gap"
    val startT: Long,
    val endT: Long,
    val durationS: Long,
    val peakDb: Double?,
    val avgDb: Double?,
    val kind: String = EventKind.STEADY,
    val metaJson: String = "{}",    // metadati opzionali (es. PulseMeta)
)
