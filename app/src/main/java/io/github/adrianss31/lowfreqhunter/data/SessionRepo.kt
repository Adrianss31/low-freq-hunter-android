package io.github.adrianss31.lowfreqhunter.data

import io.github.adrianss31.lowfreqhunter.dsp.ImpactDetector
import io.github.adrianss31.lowfreqhunter.engine.Channels
import io.github.adrianss31.lowfreqhunter.engine.EngineCfg
import io.github.adrianss31.lowfreqhunter.engine.EventData
import io.github.adrianss31.lowfreqhunter.engine.NightEngine
import io.github.adrianss31.lowfreqhunter.engine.SampleData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Sink del NightEngine che persiste su Room: campioni bufferizzati (flush ogni
 * 10 s o 20 campioni, come la PWA), eventi/slice subito. Le scritture passano
 * per un Channel consumato in ordine su un'unica coroutine.
 */
class SessionRecorder(
    private val dao: LfhDao,
    private val scope: CoroutineScope,
    cfg: EngineCfg,
    sampleRate: Int,
    binHz: Double,
    audioSource: String,
    labelPrefix: String = "Notte",
    resume: SessionEntity? = null,
    contextJson: String = "{}",
    deviceJson: String = "{}",
) : NightEngine.Sink {

    private val resumedAt = System.currentTimeMillis()

    /** Se [resume] è valorizzata, la registrazione PROSEGUE quella sessione. */
    val sessionId: String = resume?.id ?: UUID.randomUUID().toString()
    val startedAt: Long = resume?.startedAt ?: resumedAt

    private val json = Json { encodeDefaults = true }
    private val writes = Channel<suspend () -> Unit>(capacity = Channel.UNLIMITED)
    private val sampleBuf = ArrayList<SampleEntity>()
    private var lastFlushMs = System.currentTimeMillis()
    // Quote separate per categoria così i rumori diurni in stanza o il traffico
    // non esauriscono mai lo spazio destinato a passi e impatti dal solaio.
    @Volatile private var externalImpactsStored = 0
    @Volatile private var tonalSurgesStored = 0
    @Volatile private var inRoomNoiseSeen = 0
    @Volatile private var inRoomNoiseStored = 0

    companion object {
        const val MAX_EXTERNAL_IMPACTS = 4000
        const val MAX_TONAL_SURGES = 1000
        const val IN_ROOM_FULL_DETAIL_LIMIT = 400
        const val MAX_IN_ROOM_STORED = 800
    }

    private var session = resume?.copy(endedAt = null) ?: SessionEntity(
        id = sessionId,
        label = "$labelPrefix " + SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALIAN).format(Date(startedAt)),
        startedAt = startedAt,
        endedAt = null,
        lastT = startedAt / 1000,
        cfgJson = json.encodeToString(cfg),
        sampleRate = sampleRate,
        binHz = binHz,
        audioSource = audioSource,
        contextJson = contextJson,
        deviceJson = deviceJson,
    )

    private val _eventsCount = MutableStateFlow(resume?.eventsCount ?: 0)
    val eventsCount: StateFlow<Int> = _eventsCount
    private val _lastEvent = MutableStateFlow<EventData?>(null)
    val lastEvent: StateFlow<EventData?> = _lastEvent

    private val writerJob: Job
    @Volatile private var failure: Throwable? = null
    private var closed = false

    init {
        writerJob = scope.launch(Dispatchers.IO) {
            for (op in writes) {
                try { op() } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failure = e
                    io.github.adrianss31.lowfreqhunter.service.MonitorBus.error.value =
                        "Errore salvataggio: ${e.message}. La sessione potrebbe essere incompleta."
                }
            }
        }
        enqueue { dao.upsertSession(session) }
        // il buco tra lo stop e la ripresa resta documentato come gap
        if (resume != null && resumedAt / 1000 - resume.lastT > 5) {
            val gap = EventEntity(
                id = UUID.randomUUID().toString(),
                sessionId = sessionId,
                band = Channels.GAP,
                startT = resume.lastT,
                endT = resumedAt / 1000,
                durationS = resumedAt / 1000 - resume.lastT,
                peakDb = null,
                avgDb = null,
            )
            enqueue { dao.insertEvent(gap) }
        }
    }

    private fun enqueue(op: suspend () -> Unit) {
        check(writes.trySend(op).isSuccess) { "Recorder già chiuso" }
    }

    override fun onSample(s: SampleData) {
        val entity = SampleEntity(
            sessionId = sessionId,
            t = s.t,
            lvJson = json.encodeToString(s.lv),
            ref = s.ref,
            domHz = s.domHz,
            vibDb = s.vibDb,
            battPct = s.battPct,
            promJson = if (s.prom.isEmpty()) "{}" else json.encodeToString(s.prom),
            subDb = s.subDb,
            highDb = s.highDb,
            crestDb = s.crestDb,
        )
        session = session.copy(lastT = s.t)
        synchronized(sampleBuf) { sampleBuf.add(entity) }
        val now = System.currentTimeMillis()
        if (now - lastFlushMs > 10_000 || sampleBuf.size >= 20) {
            lastFlushMs = now
            flush()
        }
    }

    override fun onEvent(e: EventData) {
        if (e.band != Channels.GAP) {
            _eventsCount.value += 1
            _lastEvent.value = e
        }
        val entity = EventEntity(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            band = e.band,
            startT = e.startT,
            endT = e.endT,
            durationS = e.durationS,
            peakDb = e.peakDb,
            avgDb = e.avgDb,
            kind = e.kind,
            metaJson = e.metaJson,
        )
        val snapshot = session.copy(eventsCount = _eventsCount.value)
        session = snapshot
        enqueue {
            dao.insertEvent(entity)
            dao.upsertSession(snapshot)
        }
    }

    override fun onSlice(t: Long, bins: ByteArray) {
        enqueue { dao.insertSlice(SliceEntity(sessionId, t, bins)) }
    }

    fun addMarker(origin: String): Long {
        val t = System.currentTimeMillis() / 1000
        val snapshot = session.copy(markersCount = session.markersCount + 1)
        session = snapshot
        enqueue {
            dao.insertMarker(MarkerEntity(UUID.randomUUID().toString(), sessionId, t, origin))
            dao.upsertSession(snapshot)
        }
        return t
    }

    fun addClip(band: String, t: Long, path: String, mime: String) {
        enqueue { dao.insertClip(ClipEntity(UUID.randomUUID().toString(), sessionId, band, t, path, mime)) }
    }

    fun addImpact(ev: ImpactDetector.ImpactEvent) {
        if (closed) return
        when (ev.category) {
            ImpactDetector.CAT_IN_ROOM_NOISE -> {
                inRoomNoiseSeen++
                if (inRoomNoiseStored >= MAX_IN_ROOM_STORED) return
                // Primi 400 eventi 1:1 (copre un'intera notte); oltre, campiona 1 ogni 10
                // così il giorno da 12 ore resta leggibile senza saturare il DB.
                if (inRoomNoiseSeen > IN_ROOM_FULL_DETAIL_LIMIT && (inRoomNoiseSeen - IN_ROOM_FULL_DETAIL_LIMIT) % 10 != 0) {
                    return
                }
                inRoomNoiseStored++
            }
            ImpactDetector.CAT_TONAL_SURGE -> {
                if (tonalSurgesStored >= MAX_TONAL_SURGES) return
                tonalSurgesStored++
            }
            else -> {
                if (externalImpactsStored >= MAX_EXTERNAL_IMPACTS) return
                externalImpactsStored++
            }
        }
        val entity = ImpactEntity(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            startMs = ev.startMs,
            endMs = ev.endMs,
            durationMs = ev.durationMs,
            category = ev.category,
            confidencePct = ev.confidencePct,
            likelyExternal = ev.likelyExternal,
            peakSubDb = ev.peakSubDb,
            deltaSubDb = ev.deltaSubDb,
            deltaMidDb = ev.deltaMidDb,
            deltaHighDb = ev.deltaHighDb,
            slabDeltaDb = ev.slabDeltaDb,
            slabRatioDb = ev.slabRatioDb,
            attackMs = ev.attackMs,
            decayMs = ev.decayMs,
            peakHz = ev.peakHz,
            centroidHz = ev.centroidHz,
            tonalityDb = ev.tonalityDb,
            flatness = ev.flatness,
            subEnergyPct = ev.subEnergyPct,
            stepCount = ev.stepCount,
            cadenceHz = ev.cadenceHz,
            stepIntervalMs = ev.stepIntervalMs,
            stepJitterMs = ev.stepJitterMs,
            vibPeakDb = ev.vibPeakDb,
        )
        enqueue { dao.insertImpact(entity) }
    }

    fun flush() {
        val batch: List<SampleEntity>
        synchronized(sampleBuf) {
            batch = ArrayList(sampleBuf)
            sampleBuf.clear()
        }
        val snapshot = session
        enqueue {
            if (batch.isNotEmpty()) dao.insertSamples(batch)
            dao.upsertSession(snapshot)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        session = session.copy(endedAt = System.currentTimeMillis(), eventsCount = _eventsCount.value)
        flush()
        writes.close()
    }

    suspend fun closeAndJoin() {
        close()
        writerJob.join()
        failure?.let { throw java.io.IOException("Salvataggio incompleto", it) }
    }
}

/**
 * Sessioni rimaste aperte (crash/batteria): chiuse all'orario dell'ultimo
 * campione. [activeId] è la sessione attualmente in registrazione, da NON
 * chiudere (la ripresa automatica può averla riaperta prima del recovery).
 */
suspend fun recoverInterrupted(dao: LfhDao, activeId: String? = null): Int {
    val open = dao.openSessions().filter { it.id != activeId }
    for (s in open) {
        dao.upsertSession(s.copy(endedAt = s.lastT * 1000, recovered = true))
    }
    return open.size
}

suspend fun deleteSessionData(dao: LfhDao, id: String) {
    dao.deleteSamples(id)
    dao.deleteEvents(id)
    dao.deleteSlices(id)
    dao.deleteMarkers(id)
    dao.deleteClips(id)
    dao.deleteImpacts(id)
    dao.deleteSession(id)
}
