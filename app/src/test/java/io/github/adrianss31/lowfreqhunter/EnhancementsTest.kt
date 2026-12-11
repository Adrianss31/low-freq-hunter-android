package io.github.adrianss31.lowfreqhunter

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import io.github.adrianss31.lowfreqhunter.audio.PcmRingBuffer
import io.github.adrianss31.lowfreqhunter.data.*
import io.github.adrianss31.lowfreqhunter.dsp.Bands
import io.github.adrianss31.lowfreqhunter.engine.*
import io.github.adrianss31.lowfreqhunter.sensor.VibSpectrum
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class EnhancementsTest {

    private val binHz = 48000.0 / 32768.0
    private val binCount = 16384

    @Test
    fun prominenceDistinguishesPureToneFromBroadband() {
        val tone = FloatArray(binCount) { -100f }
        tone[(100.0 / binHz).roundToInt()] = -80f
        val pTone = Bands.bandProminenceDb(tone, binHz, 95.0, 105.0)
        assertTrue("Expected high prominence on pure tone, got $pTone", pTone >= 18.0)

        val broadband = FloatArray(binCount) { -75f }
        val pBroad = Bands.bandProminenceDb(broadband, binHz, 95.0, 105.0)
        assertTrue("Expected ~0 prominence on flat broadband, got $pBroad", pBroad < 1.0)
    }

    @Test
    fun prominenceGateRejectsBroadbandAndAcceptsTone() {
        val cfg = EngineCfg(
            bands = listOf(BandCfg("B", center = 100.0, width = 5.0, thr = -88.0)),
            minOnS = 2, minOffS = 2, hystDb = 3.0, minProminenceDb = 6.0,
        )
        val events = ArrayList<EventData>()
        val eng = NightEngine(cfg, object : NightEngine.Sink {
            override fun onSample(s: SampleData) {}
            override fun onEvent(e: EventData) { events.add(e) }
            override fun onSlice(t: Long, bins: ByteArray) {}
        })
        eng.start(0)
        val broadband = FloatArray(binCount) { -80f } // sopra -88 dBFS ma prominenza 0 dB
        var ms = 0L
        while (ms < 8_000) {
            eng.processSpectrum(broadband, binHz, ms)
            ms += 250
        }
        assertTrue("Broadband should not open events: $events", events.isEmpty())

        val tone = FloatArray(binCount) { -102f }
        tone[(100.0 / binHz).roundToInt()] = -84f // sopra -88 dBFS e prominenza ~18 dB
        while (ms < 16_000) {
            eng.processSpectrum(tone, binHz, ms)
            ms += 250
        }
        val quiet = FloatArray(binCount) { -102f }
        while (ms < 24_000) {
            eng.processSpectrum(quiet, binHz, ms)
            ms += 250
        }
        eng.stop(ms)
        val evB = events.filter { it.band == "B" && it.kind == EventKind.STEADY }
        assertEquals("Tone should open exactly 1 steady event", 1, evB.size)
    }

    @Test
    fun pulseDetectorComputesClockedPeriodAndJitterMeta() {
        val pd = PulseDetector("B", maxBurstS = 10.0)
        val out = ArrayList<EventData>()
        var t = 1000.0
        // 10 impulsi: 5 s ON / 21 s OFF (periodo 26.0 s esatto)
        repeat(10) {
            repeat(20) {
                pd.step(-82.0, -90.0, 3.0, t)?.let { out.add(it) }
                t += 0.25
            }
            repeat(84) {
                pd.step(-99.0, -90.0, 3.0, t)?.let { out.add(it) }
                t += 0.25
            }
        }
        repeat(240) {
            pd.step(-99.0, -90.0, 3.0, t)?.let { out.add(it) }
            t += 0.25
        }
        assertEquals(1, out.size)
        val meta = Json.decodeFromString<PulseMeta>(out[0].metaJson)
        assertEquals(10, meta.burstCount)
        assertEquals(26.0, meta.medianPeriodS!!, 0.3)
        assertTrue("Expected low jitter, got ${meta.periodJitterS}", meta.periodJitterS!! < 0.2)
        assertEquals(5.0, meta.medianOnS!!, 0.5)
        assertEquals(19.2, meta.dutyCyclePct!!, 2.0)
    }

    @Test
    fun goertzelVibrationIsolates100HzAcrossAxes() {
        val sr = 400.0
        val n = 400
        val xs = DoubleArray(n)
        val ys = DoubleArray(n)
        val zs = DoubleArray(n)
        val amp = 0.01 // 10 mg peak -> ~ -43 dB rel 1 g RMS
        for (i in 0 until n) {
            val s = amp * sin(2.0 * PI * 100.0 * i / sr)
            xs[i] = s * 0.6
            ys[i] = s * 0.8
            zs[i] = 0.0
        }
        val res = VibSpectrum.narrowbandDb(xs, ys, zs, n, sr, mapOf("B" to 100.0, "E" to 70.0))
        assertTrue("Expected B ~ -43 dB(g), got ${res["B"]}", res["B"]!! in -45.0..-41.0)
        assertTrue("Expected E << B: B=${res["B"]} E=${res["E"]}", res["B"]!! - res["E"]!! > 30.0)
    }

    @Test
    fun pcmRingBufferPreservesLatestSamplesInOrder() {
        val rb = PcmRingBuffer(6)
        rb.push(floatArrayOf(1f, 2f, 3f, 4f), 4)
        rb.push(floatArrayOf(5f, 6f, 7f, 8f), 4)
        assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f, 7f, 8f), rb.snapshot(), 1e-6f)
    }

    @Test
    fun sessionAnalyzerDetectsFullApplianceSignature() {
        val cfg = EngineCfg(
            bands = listOf(
                BandCfg("A", center = 50.0, width = 5.0, thr = -55.0),
                BandCfg("B", center = 100.0, width = 5.0, thr = -55.0),
                BandCfg("C", center = 120.0, width = 5.0, thr = -55.0),
            ),
            minOnS = 10, minOffS = 15, hystDb = 3.0,
        )
        val samples = ArrayList<SessionAnalyzer.Sample>(2200)
        val tBase = 1_796_940_000L
        for (i in 0 until 2200) {
            val isOnB = when {
                i in 0..650 -> true
                i in 651..653 -> false // 3 s OFF
                i in 654..657 -> true  // 4 s ON (inversione)
                i in 658..660 -> false // 3 s OFF
                i in 661..1179 -> true
                i in 1201..1675 -> {
                    val rel = i - 1201
                    val inCycle = rel % 26
                    inCycle < 5 // 19 impulsi: 5 s ON / 21 s OFF
                }
                else -> false
            }
            val bVal = if (isOnB) -83.5 else -99.3
            val aVal = if (isOnB && i >= 1201) -85.2 else -88.0
            val cVal = if (i <= 1675) (if (isOnB) -103.7 else -104.6) else -106.6
            val dom = if (isOnB) 100.0 else 48.0 + (i % 4) * 0.8
            samples.add(SessionAnalyzer.Sample(tBase + i, mapOf("A" to aVal, "B" to bVal, "C" to cVal), -81.0, dom))
        }

        val an = SessionAnalyzer.analyze(samples, cfg)
        val b = an.bands.first { it.id == "B" }
        assertTrue("B should be bimodal", b.bimodal)
        assertTrue("B separation > 14 dB: ${b.separationDb}", b.separationDb!! > 14.0)
        assertEquals("Should detect 2 steady episodes (1a, 1b)", 2, b.steadyEpisodes.size)
        assertTrue("Should detect inversion glitch", b.glitches.any { it.description.contains("inversione") })
        assertEquals("Should detect 1 pulse train", 1, b.pulseTrains.size)
        val tr = b.pulseTrains[0]
        assertEquals(19, tr.pulseCount)
        assertEquals(26.0, tr.exactPeriodS, 0.2)
        assertEquals("clocked", tr.regularity)
        assertTrue("Cross-band delta B > 14 dB: ${tr.crossBandDeltaDb}", tr.crossBandDeltaDb["B"]!! > 14.0)
        assertTrue("Cross-band delta A > 2 dB: ${tr.crossBandDeltaDb}", tr.crossBandDeltaDb["A"]!! > 2.0)

        assertTrue(
            "Should detect synchronized baseline drop on band C (120 Hz): ${an.baselineShifts}",
            an.baselineShifts.any { it.bandId == "C" && it.deltaDb <= -1.5 },
        )
        assertTrue(
            "Should detect 100 Hz mains harmonic cluster: ${an.dominantClusters}",
            an.dominantClusters.any { it.mainsHarmonicHz == 100 },
        )

        // Verifica rivalutazione retroattiva soglia (-90 dBFS -> trova eventi anche se thr era -55)
        val reeval = SessionAnalyzer.reevaluateBand(samples, cfg, "B", -90.0)
        assertTrue("Reevaluation should find steady + pulse events: $reeval", reeval.any { it.kind == EventKind.STEADY } && reeval.any { it.kind == EventKind.PULSE })
    }

    @Test
    fun migration4To5AndDossierV2Work() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE samples (sessionId TEXT NOT NULL, t INTEGER NOT NULL, lvJson TEXT NOT NULL, PRIMARY KEY(sessionId, t))")
                        db.execSQL("CREATE TABLE events (id TEXT PRIMARY KEY NOT NULL, sessionId TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'steady')")
                        db.execSQL("INSERT INTO samples VALUES ('s1', 10, '{\"A\":-80}')")
                        db.execSQL("INSERT INTO events VALUES ('e1', 's1', 'pulse')")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build(),
        )
        try {
            val db = helper.writableDatabase
            LfhDb.MIGRATION_4_5.migrate(db)
            db.query("SELECT promJson FROM samples WHERE sessionId='s1'").use {
                assertTrue(it.moveToFirst())
                assertEquals("{}", it.getString(0))
            }
            db.query("SELECT metaJson FROM events WHERE id='e1'").use {
                assertTrue(it.moveToFirst())
                assertEquals("{}", it.getString(0))
            }
        } finally {
            helper.close()
        }

        val dao = LfhDb.get(ctx).dao()
        val id = "dossier-v2-test"
        val cfg = EngineCfg(
            bands = listOf(
                BandCfg("A", center = 50.0, width = 5.0, thr = -80.0),
                BandCfg("B", center = 100.0, width = 5.0, thr = -80.0),
            ),
            minProminenceDb = 5.0,
        )
        dao.upsertSession(SessionEntity(id, "Test v2", 0, 120_000, 119, Json.encodeToString(cfg), 48000, 1.46, "UNPROCESSED"))
        dao.insertSamples((0..119L).map { t ->
            SampleEntity(id, t, "{\"A\":-88.0,\"B\":${if (t < 60) -83.0 else -99.0}}", -81.0, if (t < 60) 100.0 else 49.0, null, 100, "{\"A\":1.2,\"B\":${if (t < 60) 15.5 else 0.8}}")
        })
        val file = LlmExporter.export(ctx, listOf(id), raw = true, audio = false)
        ZipFile(file).use { zip ->
            fun read(name: String) = zip.getInputStream(zip.getEntry(name)).bufferedReader().readText()
            assertNotNull("analisi.json must exist", zip.getEntry("sessioni/$id/analisi.json"))
            val analisi = read("sessioni/$id/analisi.json")
            assertTrue(analisi.contains("\"bimodal\": true"))
            val riep = read("riepilogo.json")
            assertTrue(riep.contains("\"format_version\":2"))
            assertTrue(riep.contains("\"bands_map\""))
            assertTrue(riep.contains("\"dsp_spec\""))
            val campioni = read("sessioni/$id/campioni.csv")
            assertTrue(campioni.startsWith("t_iso,t_epoch_s,band_A_50hz_dbfs,band_B_100hz_dbfs,prom_A_50hz_db,prom_B_100hz_db"))
        }
        file.delete()
        Unit
    }

    @Test fun sessionAnalyzerDetectsReversalPeriodicCycleAndFiltersDaytimeBroadband() {
        val cfg = EngineCfg(
            bands = listOf(
                BandCfg("A", center = 50.0, width = 5.0, thr = -80.0),
                BandCfg("B", center = 100.0, width = 5.0, thr = -80.0),
                BandCfg("C", center = 120.0, width = 5.0, thr = -80.0),
            ),
        )
        // 6 consecutive cycles of 121 s on band B (102 s ON -> 4 s OFF -> 11 s ON -> 4 s OFF),
        // while band C has noisy daytime broadband chatter (low prominence ~2-3 dB)
        val samples = ArrayList<SessionAnalyzer.Sample>()
        val rng = java.util.Random(42)
        for (sec in 0 until 800) {
            val phase = sec % 121
            val bOn = sec < 726 && (phase < 102 || phase in 106..116)
            val bDb = if (bOn) -81.5 else -96.5
            val bProm = if (bOn) 24.0 else 3.0
            // Random broadband bursts on C (1..4s spikes with high dB but low prominence!)
            val cBurst = (sec % 17 in 0..2) || (sec % 29 in 0..1)
            val cDb = if (cBurst) -87.0 + rng.nextDouble() * 3.0 else -102.0
            val cProm = 2.0 + rng.nextDouble() * 2.5
            samples.add(
                SessionAnalyzer.Sample(
                    t = 1_797_000_000L + sec,
                    lv = mapOf("A" to -84.0, "B" to bDb, "C" to cDb),
                    ref = -77.0,
                    domHz = if (bOn) 100.0 else 49.0,
                    prom = mapOf("A" to 10.0, "B" to bProm, "C" to cProm),
                ),
            )
        }
        val an = SessionAnalyzer.analyze(samples, cfg)
        val b = an.bands.first { it.id == "B" }
        assertEquals("Should detect exactly 1 periodic reversal cycle on B", 1, b.periodicCycles.size)
        val cy = b.periodicCycles.single()
        assertEquals(6, cy.cycleCount)
        assertEquals(121.0, cy.periodS, 0.5)
        assertEquals("clocked", cy.regularity)
        assertNotNull("Should detect reversal pulse inside pause", cy.reversalPulseS)
        assertEquals(11.0, cy.reversalPulseS!!, 1.0)
        assertTrue(an.summaryBullets.any { it.contains("ciclo periodico") && it.contains("inversione") })

        // Band C (broadband daytime chatter with prom < 6 dB) must produce ZERO bogus pulse trains
        val c = an.bands.first { it.id == "C" }
        assertTrue("Broadband chatter must not create bogus pulse trains", c.pulseTrains.isEmpty())
        assertTrue("Summary bullets must stay compact", an.summaryBullets.size <= 20)
    }
}
