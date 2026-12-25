package io.github.adrianss31.lowfreqhunter

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import io.github.adrianss31.lowfreqhunter.data.*
import io.github.adrianss31.lowfreqhunter.dsp.ImpactDetector
import io.github.adrianss31.lowfreqhunter.engine.BandCfg
import io.github.adrianss31.lowfreqhunter.engine.EngineCfg
import io.github.adrianss31.lowfreqhunter.engine.SessionAnalyzer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ImpactDetectorTest {

    private val sr = 48000

    /** Genera audio sintetico a blocchi di 250 ms e lo passa a [detector]. */
    private fun feed(
        detector: ImpactDetector,
        totalSeconds: Double,
        startMs: Long = 1_700_000_000_000L,
        generator: (sampleIdx: Int, tSec: Double) -> Double,
    ) {
        val totalSamples = (totalSeconds * sr).toInt()
        val hop = sr / 4 // 250 ms come CaptureEngine
        val buf = FloatArray(hop)
        var pos = 0
        while (pos < totalSamples) {
            val n = minOf(hop, totalSamples - pos)
            for (i in 0 until n) {
                val idx = pos + i
                buf[i] = generator(idx, idx.toDouble() / sr).toFloat()
            }
            pos += n
            val chunkEndMs = startMs + (pos * 1000L / sr)
            detector.processPcm(buf, n, chunkEndMs)
        }
        detector.flush(startMs + (totalSamples * 1000L / sr) + 2000L)
    }

    /** Impulso strutturale smorzato tipico di un passo o colpo sul solaio (banda 35–85 Hz). */
    private fun slabThud(dt: Double, amp: Double): Double {
        if (dt < 0.0 || dt > 0.25) return 0.0
        val env = (1.0 - exp(-dt / 0.008)) * exp(-dt / 0.045)
        // Somma di più modi del solaio per renderlo broadband (non tono puro singolo)
        val sig = 0.45 * sin(2.0 * PI * 42.0 * dt) +
            0.55 * sin(2.0 * PI * 58.0 * dt + 0.7) +
            0.45 * sin(2.0 * PI * 76.0 * dt + 1.4) +
            0.30 * sin(2.0 * PI * 98.0 * dt + 2.1)
        return amp * env * sig
    }

    /** Componente aerea 500–3500 Hz tipica di un rumore nato nella stessa stanza. */
    private fun inRoomHighBurst(dt: Double, amp: Double): Double {
        if (dt < 0.0 || dt > 0.20) return 0.0
        val env = (1.0 - exp(-dt / 0.006)) * exp(-dt / 0.040)
        val sig = 0.5 * sin(2.0 * PI * 900.0 * dt) +
            0.5 * sin(2.0 * PI * 1650.0 * dt + 0.5) +
            0.4 * sin(2.0 * PI * 2600.0 * dt + 1.3)
        return amp * env * sig
    }

    @Test
    fun detectsUpstairsFootstepWalkFilteredBySlab() {
        val events = ArrayList<ImpactDetector.ImpactEvent>()
        val det = ImpactDetector(sr) { events.add(it) }
        val rng = Random(42)
        // 6 passi regolari ogni 0.55 s (~1.82 passi/s) a partire da t = 3.0 s
        val stepTimes = List(6) { 3.0 + it * 0.55 }
        feed(det, 8.5) { _, t ->
            var x = (rng.nextDouble() - 0.5) * 0.00015 // fondo silenzioso ~ -85 dBFS
            for (st in stepTimes) x += slabThud(t - st, 0.004)
            x
        }
        val walks = events.filter { it.category == ImpactDetector.CAT_FOOTSTEP_WALK }
        assertEquals("Expected 1 upstairs footstep walk, got: $events", 1, walks.size)
        val w = walks[0]
        assertTrue("Upstairs walk should be likelyExternal", w.likelyExternal)
        assertEquals(6, w.stepCount)
        assertEquals(1.82, w.cadenceHz!!, 0.2)
        assertTrue("Expected positive slabDeltaDb >= 6, got ${w.slabDeltaDb}", w.slabDeltaDb >= 6.0)
        assertTrue("Expected high confidence >= 75, got ${w.confidencePct}", w.confidencePct >= 75)
    }

    @Test
    fun distinguishesInRoomWalkFromUpstairsSlabWalk() {
        val events = ArrayList<ImpactDetector.ImpactEvent>()
        val det = ImpactDetector(sr) { events.add(it) }
        val rng = Random(7)
        val stepTimes = List(5) { 3.0 + it * 0.52 }
        feed(det, 8.0) { _, t ->
            var x = (rng.nextDouble() - 0.5) * 0.00015
            for (st in stepTimes) {
                x += slabThud(t - st, 0.003)
                x += inRoomHighBurst(t - st, 0.006) // forte componente 900–2600 Hz in stanza
            }
            x
        }
        val inRoom = events.filter { it.category == ImpactDetector.CAT_IN_ROOM_WALK }
        assertEquals("Expected 1 in_room_walk, got: $events", 1, inRoom.size)
        assertFalse("In-room walk must not be flagged external", inRoom[0].likelyExternal)
        assertEquals(5, inRoom[0].stepCount)
    }

    @Test
    fun detectsHeavyDoorSlamAndRejectsFridgeTonalSurgeAndInRoomNoise() {
        val events = ArrayList<ImpactDetector.ImpactEvent>()
        val det = ImpactDetector(sr) { events.add(it) }
        val rng = Random(99)
        feed(det, 14.0) { _, t ->
            var x = (rng.nextDouble() - 0.5) * 0.00015
            // t = 3.0 s: colpo secco strutturale / porta sbattuta
            x += slabThud(t - 3.0, 0.008)
            // t = 6.5 s: rumore nato in stanza (lenzuola / tosse)
            x += slabThud(t - 6.5, 0.0012) + inRoomHighBurst(t - 6.5, 0.009)
            // t = 10.0 s: spunto puramente tonale a 49.5 Hz (frigo / motore)
            if (t in 10.0..10.35) {
                x += 0.006 * sin(2.0 * PI * 49.5 * t)
            }
            x
        }
        assertTrue("Expected heavy_impact at ~3s, got: $events", events.any { it.category == ImpactDetector.CAT_HEAVY_IMPACT && it.likelyExternal })
        assertTrue("Expected in_room_noise at ~6.5s, got: $events", events.any { it.category == ImpactDetector.CAT_IN_ROOM_NOISE && !it.likelyExternal })
        assertTrue("Expected tonal_surge at ~10s, got: $events", events.any { it.category == ImpactDetector.CAT_TONAL_SURGE && !it.likelyExternal })
    }

    @Test
    fun secondMetricsCapturesHighCrestOnImpactAndLowCrestOnSteadyHum() {
        val det = ImpactDetector(sr)
        val hop = sr / 4
        val buf = FloatArray(hop)
        // 1 s di ronzio continuo stazionario a 50 Hz
        for (c in 0 until 4) {
            for (i in 0 until hop) buf[i] = (0.003 * sin(2.0 * PI * 50.0 * (c * hop + i) / sr)).toFloat()
            det.processPcm(buf, hop, 1000L + (c + 1) * 250L)
        }
        val steady = det.consumeSecondMetrics()!!
        assertTrue("Steady hum should have low crest (< 3 dB), got ${steady.crestDb}", steady.crestDb < 3.0)

        // 1 s con fondo basso + singolo colpo secco da 40 ms
        for (c in 0 until 4) {
            for (i in 0 until hop) {
                val t = (c * hop + i).toDouble() / sr
                val base = 0.0001 * sin(2.0 * PI * 50.0 * t)
                buf[i] = (base + slabThud(t - 0.4, 0.01)).toFloat()
            }
            det.processPcm(buf, hop, 2000L + (c + 1) * 250L)
        }
        val impulsive = det.consumeSecondMetrics()!!
        assertTrue("Impulsive second should have high crest (>= 7 dB), got ${impulsive.crestDb}", impulsive.crestDb >= 7.0)
    }

    @Test
    fun ignoresRealisticBandLimitedQuietRoomNoiseAndSubSonicDrift() {
        val events = ArrayList<ImpactDetector.ImpactEvent>()
        val det = ImpactDetector(sr) { events.add(it) }
        val rng = Random(2026)
        // Simula 45 s di rumore reale da microfono UNPROCESSED: rumore filtrato 20–120 Hz (~ -85 dBFS),
        // deriva sub-sonica < 15 Hz e leggero ronzio 49 Hz. Non deve generare falsi positivi!
        var lpState = 0.0
        val alpha = 2.0 * PI * 70.0 / (2.0 * PI * 70.0 + sr) // low-pass ~70 Hz
        feed(det, 45.0) { _, t ->
            val white = rng.nextGaussian()
            lpState += alpha * (white - lpState)
            val ambientSub = lpState * 0.00025 // ~ -85 dBFS in 20–120 Hz con fluttuazioni Rayleigh reali
            val micHighFloor = white * 0.000018 // ~ -96 dBFS in 500–4000 Hz (fondo microfono Lenovo)
            val subSonicDrift = 0.002 * sin(2.0 * PI * 6.0 * t) + 0.0015 // DC + 6 Hz pressione aria
            val mainsHum = 0.00004 * sin(2.0 * PI * 49.0 * t)
            var x = ambientSub + micHighFloor + subSonicDrift + mainsHum
            // Un solo vero botto strutturale a t = 25.0 s (deve uscire come heavy_impact, NON scrape_drag né tonal_surge)
            x += slabThud(t - 25.0, 0.006)
            x
        }
        assertEquals("Expected exactly 1 real impact over 45s of realistic room noise, got: $events", 1, events.size)
        assertEquals(ImpactDetector.CAT_HEAVY_IMPACT, events[0].category)
        assertTrue("Expected sharp attack <= 140 ms, got ${events[0].attackMs}", events[0].attackMs <= 140)
        assertTrue("Expected peakHz >= 32 Hz (no 23.4 Hz leak), got ${events[0].peakHz}", events[0].peakHz >= 32.0)
    }

    @Test
    fun migration5To6AndDossierImpactsExportWork() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE samples (sessionId TEXT NOT NULL, t INTEGER NOT NULL, lvJson TEXT NOT NULL, ref REAL NOT NULL, domHz REAL NOT NULL, vibDb REAL, battPct INTEGER, promJson TEXT NOT NULL DEFAULT '{}', PRIMARY KEY(sessionId, t))")
                        db.execSQL("INSERT INTO samples VALUES ('s1', 100, '{\"A\":-85}', -80.0, 49.5, NULL, 100, '{}')")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build(),
        )
        try {
            val db = helper.writableDatabase
            LfhDb.MIGRATION_5_6.migrate(db)
            db.query("SELECT subDb, highDb, crestDb FROM samples WHERE sessionId='s1'").use {
                assertTrue(it.moveToFirst())
                assertTrue(it.isNull(0))
                assertTrue(it.isNull(1))
                assertTrue(it.isNull(2))
            }
            db.query("SELECT COUNT(*) FROM impacts").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        } finally {
            helper.close()
        }

        val dao = LfhDb.get(ctx).dao()
        val id = "impacts-v15-test"
        val cfg = EngineCfg(bands = listOf(BandCfg("A", center = 50.0, width = 5.0, thr = -80.0)))
        dao.upsertSession(SessionEntity(id, "Notte Test Impatti", 0, 120_000, 119, Json.encodeToString(cfg), 48000, 1.46, "UNPROCESSED"))
        dao.insertSamples((0..59L).map { t ->
            SampleEntity(id, t, "{\"A\":-88.0}", -82.0, 49.2, null, 100, "{\"A\":4.0}", subDb = -83.0, highDb = -98.0, crestDb = if (t == 30L) 12.4 else 1.8)
        })
        dao.insertImpact(
            ImpactEntity(
                id = "imp-1", sessionId = id, startMs = 30_000, endMs = 33_300, durationMs = 3300,
                category = ImpactDetector.CAT_FOOTSTEP_WALK, confidencePct = 91, likelyExternal = true,
                peakSubDb = -62.5, deltaSubDb = 18.2, deltaMidDb = 7.4, deltaHighDb = 1.2,
                slabDeltaDb = 17.0, slabRatioDb = 24.5, attackMs = 40, decayMs = 120,
                peakHz = 58.0, centroidHz = 84.0, tonalityDb = 5.1, flatness = 0.34, subEnergyPct = 88.5,
                stepCount = 6, cadenceHz = 1.82, stepIntervalMs = 550, stepJitterMs = 42, vibPeakDb = null,
            ),
        )
        dao.insertImpact(
            ImpactEntity(
                id = "imp-2", sessionId = id, startMs = 45_000, endMs = 45_250, durationMs = 250,
                category = ImpactDetector.CAT_TONAL_SURGE, confidencePct = 82, likelyExternal = false,
                peakSubDb = -70.0, deltaSubDb = 14.0, deltaMidDb = 1.0, deltaHighDb = 0.5,
                slabDeltaDb = 13.5, slabRatioDb = 20.0, attackMs = 60, decayMs = 180,
                peakHz = 49.5, centroidHz = 52.0, tonalityDb = 21.0, flatness = 0.05, subEnergyPct = 95.0,
            ),
        )

        val bundle = SessionBundle.load(dao, id)!!
        assertEquals(2, bundle.impacts.size)
        val ia = bundle.analysis.impactAnalysis!!
        assertEquals("realtime_20ms", ia.source)
        assertEquals(1, ia.footstepWalks)
        assertEquals(6, ia.totalWalkSteps)
        assertEquals(1, ia.tonalSurgesFiltered)
        assertTrue(bundle.analysis.summaryBullets.any { it.contains("camminate da solaio") })

        val zipFile = LlmExporter.export(ctx, listOf(id), raw = true, audio = false)
        ZipFile(zipFile).use { zip ->
            fun read(name: String) = zip.getInputStream(zip.getEntry(name)).bufferedReader().readText()
            assertNotNull("impatti.csv must be in dossier ZIP", zip.getEntry("sessioni/$id/impatti.csv"))
            val impCsv = read("sessioni/$id/impatti.csv")
            assertTrue(impCsv.contains("footstep_walk"))
            assertTrue(impCsv.contains("tonal_surge"))
            val campCsv = read("sessioni/$id/campioni.csv")
            assertTrue(campCsv.contains("sub_20_120_dbfs,high_500_4000_dbfs,impact_crest_db"))
            val analisi = read("sessioni/$id/analisi.json")
            assertTrue(analisi.contains("\"impactAnalysis\""))
            assertTrue(analisi.contains("\"footstepWalks\": 1"))
            val leggimi = read("LEGGIMI.md")
            assertTrue(leggimi.contains("impatti.csv"))
        }
        deleteSessionData(dao, id)
        assertTrue(dao.impacts(id).isEmpty())
    }
}
