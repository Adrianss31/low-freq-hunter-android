package io.github.adrianss31.lowfreqhunter.ui

import android.graphics.Bitmap
import android.media.MediaPlayer
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.adrianss31.lowfreqhunter.data.AppSettings
import io.github.adrianss31.lowfreqhunter.data.ClipEntity
import io.github.adrianss31.lowfreqhunter.data.Exporter
import io.github.adrianss31.lowfreqhunter.data.HourStats
import io.github.adrianss31.lowfreqhunter.data.LfhDb
import io.github.adrianss31.lowfreqhunter.data.LlmExporter
import io.github.adrianss31.lowfreqhunter.data.MeasurementContext
import io.github.adrianss31.lowfreqhunter.data.SessionBundle
import io.github.adrianss31.lowfreqhunter.data.SettingsRepo
import io.github.adrianss31.lowfreqhunter.data.deleteSessionData
import io.github.adrianss31.lowfreqhunter.dsp.ImpactDetector
import io.github.adrianss31.lowfreqhunter.engine.Channels
import io.github.adrianss31.lowfreqhunter.engine.EventKind
import io.github.adrianss31.lowfreqhunter.engine.NightEngine
import io.github.adrianss31.lowfreqhunter.engine.PulseMeta
import io.github.adrianss31.lowfreqhunter.engine.SessionAnalyzer
import io.github.adrianss31.lowfreqhunter.service.MonitorBus
import io.github.adrianss31.lowfreqhunter.ui.Render.monoText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Lavori che devono finire anche se il foglio si chiude (export, cancellazioni). */
val BgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private val ctxJson = Json { ignoreUnknownKeys = true }


@Composable
fun SessionSheet(id: String) {
    val ctx = LocalContext.current
    val shell = LocalShell.current
    val dao = remember { LfhDb.get(ctx).dao() }
    val sessions by remember { dao.sessionsFlow() }.collectAsState(initial = emptyList())
    val bus by MonitorBus.state.collectAsState()
    val loaded by SettingsRepo.get(ctx).flow.collectAsState(initial = null)
    val settings = loaded ?: AppSettings()
    var curId by remember(id) { mutableStateOf(id) }
    var dir by remember { mutableIntStateOf(0) }
    var bundle by remember { mutableStateOf<SessionBundle?>(null) }
    LaunchedEffect(curId) {
        bundle = null
        bundle = withContext(Dispatchers.IO) { SessionBundle.load(dao, curId) }
    }
    val ordered = sessions.sortedBy { it.startedAt }
    val cur = ordered.firstOrNull { it.id == curId }
    fun step(d: Int) {
        val i = ordered.indexOfFirst { it.id == curId } + d
        if (i < 0 || i >= ordered.size) {
            shell.toast("Nessuna altra sessione")
            return
        }
        dir = d
        curId = ordered[i].id
    }

    // intestazione: ‹ etichetta ›
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Key(Modifier.size(40.dp), hap = Hap.TICK, onClick = { step(-1) }) { Sans("‹", size = 16.sp, weight = FontWeight.Medium) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Sans(cur?.shortLabel() ?: "—", size = 18.sp, weight = FontWeight.Bold, spacing = (-0.02).em, maxLines = 1)
            if (cur != null) {
                val live = cur.id == bus.sessionId && bus.running
                val e = cur.endS(live)
                val room = runCatching { ctxJson.decodeFromString<MeasurementContext>(cur.contextJson).room }.getOrNull().orEmpty()
                Mono(
                    "${fmtClockShort(cur.startedAt)} → ${if (live) "IN CORSO" else fmtClockShort(e * 1000)} · ${fmtDur(e - cur.startedAt / 1000).uppercase()}" +
                        (if (room.isNotBlank()) " · ${room.uppercase()}" else ""),
                    size = 9.sp, spacing = 0.08.em, maxLines = 1, align = TextAlign.Center,
                )
            }
        }
        Key(Modifier.size(40.dp), hap = Hap.TICK, onClick = { step(1) }) { Sans("›", size = 16.sp, weight = FontWeight.Medium) }
    }

    AnimatedContent(
        bundle,
        contentKey = { it?.session?.id },
        transitionSpec = {
            val d = dir
            (slideInHorizontally(tween(400)) { if (d == 0) 0 else it / 8 * d } + fadeIn(tween(300))) togetherWith fadeOut(tween(120))
        },
        label = "session",
    ) { b ->
        if (b == null) {
            Box(Modifier.fillMaxWidth().heightIn(min = 240.dp), contentAlignment = Alignment.Center) {
                val inf = rememberInfiniteTransition(label = "load")
                val a by inf.animateFloat(0.25f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "loadA")
                Mono("CARICAMENTO…", size = 10.sp, color = Lfh.InkDim.copy(alpha = a))
            }
        } else {
            SessionBody(b, settings, live = b.session.id == bus.sessionId && bus.running)
        }
    }
}

@Composable
private fun SessionBody(b: SessionBundle, settings: AppSettings, live: Boolean) {
    val ctx = LocalContext.current
    val shell = LocalShell.current
    val density = LocalDensity.current.density
    val t0 = b.samples.firstOrNull()?.t ?: (b.session.startedAt / 1000)
    val t1 = maxOf(t0 + 60, b.samples.lastOrNull()?.t ?: b.session.lastT)
    val totalSpan = maxOf(60L, t1 - t0)
    var scrub by remember(b.session.id) { mutableStateOf<Long?>(null) }
    // Livelli di zoom dinamici in base alla durata della sessione: TUTTO → 1H → 15M → 3M
    val zoomSteps = remember(b.session.id, totalSpan) {
        buildList<Long?> {
            add(null)
            for (w in listOf(3600L, 900L, 180L)) if (totalSpan > w * 1.25) add(w)
        }
    }
    var zoomIdx by remember(b.session.id) { mutableIntStateOf(0) }
    val zoomSpan = zoomSteps.getOrNull(zoomIdx)
    val win = if (zoomSpan == null) Pair(t0, t1) else {
        val c = scrub ?: ((t0 + t1) / 2)
        val lo = (c - zoomSpan / 2).coerceIn(t0, maxOf(t0, t1 - zoomSpan))
        Pair(lo, minOf(t1, lo + zoomSpan))
    }
    fun jumpTo(t: Long, targetSpan: Long? = null) {
        scrub = t.coerceIn(t0, t1)
        if (targetSpan != null) {
            val idx = zoomSteps.indexOfFirst { it != null && it <= targetSpan }
            if (idx >= 0) zoomIdx = idx
        }
    }

    // Analisi automatica pre-calcolata in background
    var analysis by remember(b.session.id) { mutableStateOf<SessionAnalyzer.SessionAnalysis?>(null) }
    LaunchedEffect(b.session.id) {
        analysis = withContext(Dispatchers.Default) { b.analysis }
    }

    // Revisione soglia non distruttiva su una banda selezionata
    var reviewBand by remember(b.session.id) { mutableStateOf<String?>(null) }
    var reviewThr by remember(b.session.id) { mutableStateOf(-85.0) }
    val reviewSamples = remember(b.session.id) { b.analyzerSamples() }
    val reviewEvents = remember(b.session.id, reviewBand, reviewThr) {
        val bid = reviewBand ?: return@remember null
        bid to SessionAnalyzer.reevaluateBand(reviewSamples, b.cfg, bid, reviewThr)
    }
    val range = remember(b.session.id, win) { SessionRender.autoRange(b, win.first, win.second) }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ── timeline + spettrogramma ───────────────────────────────────────
        DarkPanel(radius = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Mono(
                    "TIMELINE · ${range.first.toInt()}…${range.second.toInt()} DBFS",
                    Modifier.weight(1f), color = Lfh.PaperDim, maxLines = 1,
                )
                if (zoomSteps.size > 1) {
                    val lbl = when (zoomSpan) {
                        null -> "TUTTO ▾"
                        3600L -> "1H ▾"
                        900L -> "15M ▾"
                        else -> "3M ▾"
                    }
                    Box(
                        Modifier
                            .height(28.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (zoomSpan != null) Lfh.Orange else Lfh.Panel3)
                            .press(Hap.TICK) { zoomIdx = (zoomIdx + 1) % zoomSteps.size }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Mono(
                            lbl, size = 9.sp,
                            color = if (zoomSpan != null) Lfh.Ink else Lfh.Paper,
                            weight = FontWeight.SemiBold, spacing = 0.1.em,
                        )
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().height(136.dp)) {
                val wPx = (maxWidth.value * density).toInt()
                val hPx = (136 * density).toInt()
                val img = remember(b.session.id, win, wPx, range, reviewBand, reviewThr) {
                    runCatching {
                        SessionRender.timeline(
                            b, wPx, hPx, density, win.first, win.second,
                            dbLo = range.first, dbHi = range.second,
                            overrideBandEvents = reviewEvents,
                            overrideThr = reviewBand?.let { it to reviewThr },
                        )
                    }.getOrNull()
                }
                img?.let {
                    Image(it.asImageBitmap(), "Timeline della sessione", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                }
                val winRef by rememberUpdatedState(win)
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(b.session.id) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                fun tAt(x: Float): Long {
                                    val w = winRef
                                    return w.first + ((x / size.width).coerceIn(0f, 1f) * (w.second - w.first)).toLong()
                                }
                                scrub = tAt(down.position.x)
                                var horizontal: Boolean? = null
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    val d = ch.position - down.position
                                    if (horizontal == null && d.getDistance() > viewConfiguration.touchSlop) horizontal = abs(d.x) > abs(d.y)
                                    if (horizontal == false) break
                                    if (horizontal == true) {
                                        ch.consume()
                                        scrub = tAt(ch.position.x)
                                    }
                                }
                            }
                        },
                ) {
                    val s = scrub ?: return@Canvas
                    if (s < win.first || s > win.second) return@Canvas
                    val x = (s - win.first).toFloat() / maxOf(1L, win.second - win.first) * size.width
                    drawRect(Lfh.Orange, Offset(x - 0.75.dp.toPx(), 0f), Size(1.5.dp.toPx(), size.height))
                    drawCircle(Lfh.Orange, 4.dp.toPx(), Offset(x, 4.dp.toPx()))
                }
            }
            val s = scrub
            Mono(
                if (s == null) "Tocca o trascina la timeline" else scrubText(b, s),
                size = 10.sp, color = if (s == null) Lfh.PaperDim else Lfh.Paper, spacing = 0.sp, maxLines = 2,
            )
            val wfImg = remember(b.session.id, win) {
                val sl = b.slices.filter { it.t >= win.first && it.t <= win.second + 30 }.map { it.bins }
                WfBitmaps.fromSlices(sl)
            }
            Canvas(Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(4.dp))) {
                drawRect(Lfh.WfBg)
                if (wfImg != null) {
                    drawImage(
                        wfImg,
                        dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                        filterQuality = FilterQuality.None,
                    )
                }
                // Guide frequenze delle bande abilitate
                for (band in b.cfg.enabledBands()) {
                    if (band.center < NightEngine.WF_FMIN || band.center > NightEngine.WF_FMAX) continue
                    val yy = size.height - ((band.center - NightEngine.WF_FMIN) / (NightEngine.WF_FMAX - NightEngine.WF_FMIN) * size.height).toFloat()
                    drawRect(Lfh.bandColor(band.id), Offset(0f, yy - 1.dp.toPx()), Size(6.dp.toPx(), 2.dp.toPx()))
                    drawRect(Lfh.bandColor(band.id).copy(alpha = 0.18f), Offset(6.dp.toPx(), yy), Size(size.width - 6.dp.toPx(), 1f))
                }
                // Cursore sincronizzato con lo scrub
                val sc = scrub
                if (sc != null && sc in win.first..win.second) {
                    val sx = (sc - win.first).toFloat() / maxOf(1L, win.second - win.first) * size.width
                    drawRect(Lfh.Orange, Offset(sx - 0.75.dp.toPx(), 0f), Size(1.5.dp.toPx(), size.height))
                }
                monoText("20–200 HZ", 8.dp.toPx(), 10.dp.toPx(), Lfh.Paper.copy(alpha = 0.6f), 8.5.sp.toPx())
            }
        }

        // ── analisi automatica (indipendente dalle soglie) ─────────────────
        val an = analysis
        if (an != null && an.summaryBullets.isNotEmpty()) {
            DarkPanel(radius = 14.dp, gap = 6.dp) {
                Mono("ANALISI AUTOMATICA · INDIPENDENTE DALLE SOGLIE", size = 9.sp, color = Lfh.Orange, weight = FontWeight.SemiBold)
                an.summaryBullets.forEach { bullet ->
                    Sans("• $bullet", size = 12.sp, color = Lfh.Paper, lineHeight = 17.sp)
                }
                // Collegamenti rapidi ai cicli periodici e treni di impulsi rilevati
                val jumps = buildList {
                    for (ba in an.bands) {
                        for (cy in ba.periodicCycles) {
                            add(Triple("ZOOM ${ba.label.uppercase()} · ${cy.cycleCount}× @ ${cy.periodS.toInt()}S", (cy.startT + cy.endT) / 2, 900L))
                        }
                        for (tr in ba.pulseTrains) {
                            add(Triple("ZOOM ${ba.label.uppercase()} · ${tr.pulseCount}× @ ${tr.exactPeriodS}S", (tr.startT + tr.endT) / 2, 180L))
                        }
                    }
                }
                if (jumps.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        jumps.take(2).forEach { (lbl, targetT, spanS) ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Lfh.Panel3)
                                    .press(Hap.TICK) { jumpTo(targetT, spanS) }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                            ) {
                                Mono(
                                    lbl,
                                    size = 9.sp, color = Lfh.Paper, weight = FontWeight.SemiBold, spacing = 0.06.em,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── impatti & calpestio (zero WAV) ─────────────────────────────────
        val impAn = an?.impactAnalysis
        if (impAn != null && (impAn.footstepWalks > 0 || impAn.heavyImpacts > 0 || impAn.scrapeDrags > 0 || impAn.structuralThuds > 0)) {
            LightCard(bg = Lfh.Key, gap = 4.dp) {
                Mono(
                    if (impAn.source == "realtime_20ms") "IMPATTI & CALPESTIO · 20 MS (ZERO WAV)"
                    else "IMPATTI & COLPI · STIMA 1 HZ",
                    size = 9.sp, color = Lfh.OrangeInk, weight = FontWeight.SemiBold,
                )
                val statsLine = buildList {
                    if (impAn.footstepWalks > 0) add("${impAn.footstepWalks} camminate (${impAn.totalWalkSteps} passi)")
                    if (impAn.heavyImpacts > 0) add("${impAn.heavyImpacts} botti/porte")
                    if (impAn.scrapeDrags > 0) add("${impAn.scrapeDrags} trascinamenti")
                    if (impAn.structuralThuds > 0) add("${impAn.structuralThuds} colpi lievi")
                }.joinToString(" · ")
                if (statsLine.isNotEmpty()) Sans(statsLine, size = 13.sp, weight = FontWeight.SemiBold)
                val metaLine = buildList {
                    impAn.estimatedSlabResonanceHz?.let { add("Solaio ~${it.toInt()} Hz") }
                    impAn.medianExternalSlabDeltaDb?.let { add("Filtro muro +${it} dB") }
                    val filt = impAn.inRoomNoises + impAn.inRoomWalks
                    if (filt > 0) add("$filt in stanza")
                    if (impAn.tonalSurgesFiltered > 0) add("${impAn.tonalSurgesFiltered} spunti motore")
                }.joinToString(" · ")
                if (metaLine.isNotEmpty()) Mono(metaLine, size = 9.sp, color = Lfh.InkDim, spacing = 0.04.em)
                impAn.topExternalEvents.take(6).forEach { ev ->
                    val tag = when (ev.category) {
                        ImpactDetector.CAT_FOOTSTEP_WALK -> "PASSI ${ev.stepCount}×"
                        ImpactDetector.CAT_HEAVY_IMPACT -> "BOTTO"
                        ImpactDetector.CAT_SCRAPE_DRAG -> "TRASCIN."
                        else -> "COLPO"
                    }
                    val detail = buildString {
                        if (ev.category == ImpactDetector.CAT_FOOTSTEP_WALK && ev.cadenceHz != null) {
                            append("${"%.1f".format(ev.cadenceHz)}/s · ")
                        }
                        append("${fmtDb(ev.peakSubDb)} (Δ+${ev.deltaSubDb.toInt()} dB)")
                        append(" · muro ${if (ev.slabDeltaDb >= 0) "+" else ""}${ev.slabDeltaDb.toInt()} dB")
                        append(" · ${ev.peakHz.toInt()} Hz · ${ev.confidencePct}%")
                    }
                    DiaryRow(fmtClockShort(ev.startMs), tag, Lfh.OrangeInk, detail) { jumpTo(ev.startMs / 1000L, 180L) }
                }
            }
        }

        // ── bande + revisione soglia ───────────────────────────────────────
        LightCard(bg = Lfh.Key, padV = 4.dp) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Mono("BANDE · TOCCA PER RIVEDERE LA SOGLIA", Modifier.weight(1f), size = 9.sp)
                if (reviewBand != null) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Lfh.Ink)
                            .press(Hap.TICK) { reviewBand = null }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) { Mono("RIPRISTINA", size = 8.sp, color = Lfh.Paper, weight = FontWeight.SemiBold) }
                }
            }
            b.channels.forEachIndexed { i, ch ->
                val reviewing = reviewBand == ch
                val evs = if (reviewing) reviewEvents?.second.orEmpty() else b.events.filter { it.band == ch }.map {
                    io.github.adrianss31.lowfreqhunter.engine.EventData(it.band, it.startT, it.endT, it.durationS, it.peakDb, it.avgDb, it.kind, it.metaJson)
                }
                val tot = evs.sumOf { it.durationS }
                val peak = evs.mapNotNull { it.peakDb }.maxOrNull()
                val ba = an?.bands?.firstOrNull { it.id == ch }
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black.copy(alpha = 0.08f)))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .press(Hap.TICK, shift = 0.dp) {
                            if (reviewing) {
                                reviewBand = null
                            } else {
                                reviewBand = ch
                                val suggested = ba?.autoThresholdDb
                                    ?: if (ch == Channels.VIB) b.cfg.vib.thr else b.cfg.band(ch)?.thr ?: -75.0
                                reviewThr = suggested.coerceIn(-115.0, -20.0)
                            }
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(Lfh.channelColor(ch)))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Sans(
                            b.cfg.channelLabel(ch) + if (reviewing) " · REVISIONE" else "",
                            size = 13.sp, weight = FontWeight.SemiBold,
                            color = if (reviewing) Lfh.OrangeInk else Lfh.Ink,
                        )
                        Mono(
                            "${evs.size} eventi · ${fmtDur(tot)} attivo" +
                                (evs.count { it.kind == EventKind.PULSE }.takeIf { it > 0 }?.let { " · $it ∿" } ?: "") +
                                (ba?.let { " · fondo ${it.p10Db.toInt()} dB" } ?: "") +
                                (ba?.promP95Db?.let { " · SNR +${it.toInt()}" } ?: ""),
                            size = 10.sp, spacing = 0.sp,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Mono(peak?.let { "MAX ${fmtDb(it)}" } ?: ba?.let { "MAX ${fmtDb(it.maxDb)}" } ?: "—", size = 11.sp, color = Lfh.Ink, spacing = 0.sp)
                        fmtSpl(peak ?: ba?.maxDb, settings.calib)?.let { Mono(it, size = 9.sp, color = Lfh.InkDim, spacing = 0.sp) }
                    }
                }
                if (reviewing) {
                    StepSliderRow(
                        "SOGLIA REVISIONE", reviewThr, -115.0, -20.0, 1.0,
                        { "${it.toInt()} dB" },
                    ) { v -> reviewThr = v }
                }
            }
        }

        // ── diario (tutti gli eventi + note, cliccabili per saltare lì) ────
        LightCard(bg = Lfh.Key, gap = 2.dp) {
            Mono("DIARIO DELLA SESSIONE · TOCCA PER ZOOMARE", Modifier.padding(bottom = 4.dp), size = 9.sp)
            val diary = buildList {
                for (m in b.markers) {
                    if (m.origin.startsWith("nota: ")) add(Triple(m.t, "NOTA" to Lfh.Ink, m.origin.removePrefix("nota: ")))
                    else add(Triple(m.t, "MARKER" to Lfh.OrangeInk, if (m.origin == "pc") "lo sento adesso (dal PC)" else "lo sento adesso"))
                }
                for (g in b.gaps) add(Triple(g.startT, "INTERRUZ." to Lfh.OrangeInk, "${fmtDur(g.durationS)} senza audio"))
                for (e in b.events.sortedByDescending { it.durationS }.take(20)) {
                    val pm = if (e.metaJson.length > 2) runCatching { SessionBundle.jsonLenient.decodeFromString<PulseMeta>(e.metaJson) }.getOrNull() else null
                    val tag = if (e.kind == EventKind.PULSE) "∿ ${b.cfg.channelShort(e.band)}" else "EVENTO ${b.cfg.channelShort(e.band)}"
                    val detail = buildString {
                        append(fmtDur(e.durationS))
                        e.peakDb?.let { append(" · max ${fmtDb(it)}") }
                        if (pm != null) {
                            append(" · ${pm.burstCount}×")
                            pm.medianPeriodS?.let { append(" @ ${"%.1f".format(it)}s") }
                        }
                    }
                    add(Triple(e.startT, tag to if (e.kind == EventKind.PULSE) Lfh.OrangeInk else Lfh.InkDim, detail))
                }
            }.sortedBy { it.first }
            if (diary.isEmpty()) {
                DiaryRow("—", "", Lfh.Ink, "Nessuna nota, evento o interruzione")
            } else {
                diary.forEach { (t, k, text) ->
                    DiaryRow(fmtClockShort(t * 1000), k.first, k.second, text) { jumpTo(t, 900L) }
                }
            }
        }

        // ── clip ───────────────────────────────────────────────────────────
        LightCard(bg = Lfh.Key, gap = 2.dp) {
            Mono("CLIP AUDIO", Modifier.padding(bottom = 4.dp), size = 9.sp)
            if (b.clips.isEmpty()) {
                Sans(
                    if (b.cfg.clipsEnabled) "Nessuna clip per questa sessione." else "Clip disattivate per questa sessione (Setup → Clip audio).",
                    Modifier.padding(vertical = 4.dp), size = 12.sp, color = Lfh.InkDim,
                )
            } else {
                ClipList(b)
            }
        }

        // ── export ─────────────────────────────────────────────────────────
        fun export(name: String, mime: String, produce: () -> ByteArray) {
            BgScope.launch {
                runCatching {
                    val bytes = produce()
                    Exporter.saveToDocuments(ctx, name, mime, bytes)
                    withContext(Dispatchers.Main) { shell.toast("Salvato in Documents/LowFreqHunter · $name") }
                    Exporter.share(ctx, name, mime, bytes)
                }.onFailure {
                    withContext(Dispatchers.Main) { shell.toast("Errore export: ${it.message}") }
                }
            }
        }
        val base = Exporter.baseName(b)
        var dossierBusy by remember(b.session.id) { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextKey(
                if (dossierBusy) "PREPARAZIONE DOSSIER…" else "DOSSIER LLM (ZIP · ANALISI + CAMPIONI)",
                Modifier.fillMaxWidth().height(50.dp),
                bg = Lfh.Orange,
                hap = Hap.HEAVY,
            ) {
                if (dossierBusy) return@TextKey
                if (live || b.session.endedAt == null) {
                    shell.toast("Ferma prima la registrazione per creare il dossier")
                    return@TextKey
                }
                dossierBusy = true
                BgScope.launch {
                    runCatching {
                        val file = LlmExporter.export(ctx, listOf(b.session.id), raw = true, audio = b.clips.isNotEmpty())
                        Exporter.shareFile(ctx, file, "application/zip")
                    }.onFailure {
                        withContext(Dispatchers.Main) { shell.toast("Errore dossier: ${it.message}") }
                    }
                    withContext(Dispatchers.Main) { dossierBusy = false }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextKey("REPORT PNG", Modifier.weight(1f).height(46.dp)) {
                    export("${base}_report.png", "image/png") { Exporter.reportPng(b, settings.calib) }
                }
                TextKey("JSON", Modifier.weight(1f).height(46.dp)) {
                    export("$base.json", "application/json") { Exporter.json(b, settings.calib).toByteArray() }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextKey("CSV EVENTI", Modifier.weight(1f).height(46.dp)) {
                    export("${base}_eventi.csv", "text/csv") { Exporter.eventsCsv(b).toByteArray() }
                }
                TextKey("CSV CAMPIONI", Modifier.weight(1f).height(46.dp)) {
                    export("${base}_campioni.csv", "text/csv") { Exporter.samplesCsv(b).toByteArray() }
                }
                if (b.impacts.isNotEmpty()) {
                    TextKey("CSV IMPATTI", Modifier.weight(1f).height(46.dp)) {
                        export("${base}_impatti.csv", "text/csv") { Exporter.impactsCsv(b).toByteArray() }
                    }
                }
            }
        }
        DangerKey("ELIMINA SESSIONE", Modifier.fillMaxWidth(), height = 46.dp) {
            if (live) {
                shell.toast("Ferma prima la registrazione")
                return@DangerKey
            }
            shell.ask(
                "Eliminare ${b.session.shortLabel()}?",
                "Campioni, eventi, clip e spettrogramma verranno rimossi. Gli export già salvati restano.",
            ) {
                val sid = b.session.id
                val clips = b.clips.map { it.path }
                shell.sheet = null
                BgScope.launch {
                    clips.forEach { runCatching { File(it).delete() } }
                    deleteSessionData(LfhDb.get(ctx).dao(), sid)
                    HourStats.delete(ctx, sid)
                }
                shell.toast("Sessione eliminata")
            }
        }
    }
}

private fun scrubText(b: SessionBundle, t: Long): String {
    val parts = mutableListOf(fmtClockShort(t * 1000))
    if (b.samples.isNotEmpty()) {
        var lo = 0
        var hi = b.samples.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (b.samples[mid].t < t) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && t - b.samples[lo - 1].t < b.samples[lo].t - t) lo--
        if (abs(b.samples[lo].t - t) < 120) {
            val lv = b.levels[lo]
            for (band in b.cfg.enabledBands()) lv[band.id]?.let { parts.add("${band.center.toInt()} Hz ${fmtDb(it)}") }
            if (b.cfg.vib.enabled) b.samples[lo].vibDb?.let { parts.add("Vib ${fmtDb(it)}") }
        } else {
            parts.add("nessun dato")
        }
    }
    return parts.joinToString("  ·  ")
}

@Composable
private fun DiaryRow(t: String, k: String, kc: Color, text: String, onClick: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.press(Hap.TICK, shift = 0.dp, onClick = onClick) else Modifier),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black.copy(alpha = 0.07f)))
        Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Mono(t, Modifier.width(38.dp).alignByBaseline(), size = 11.sp, spacing = 0.sp)
            Mono(k, Modifier.width(74.dp).alignByBaseline(), size = 9.sp, color = kc, weight = FontWeight.SemiBold, spacing = 0.1.em, maxLines = 1)
            Sans(text, Modifier.weight(1f).alignByBaseline(), size = 12.sp)
        }
    }
}

/** Forma d'onda grezza (30 barre) di una clip WAV 16 bit mono. */
private fun wavePeaks(path: String, n: Int = 30): FloatArray? = runCatching {
    RandomAccessFile(path, "r").use { f ->
        val len = f.length() - 44
        if (len <= 0) return@use null
        val frames = len / 2
        val out = FloatArray(n)
        val buf = ByteArray(4096)
        for (i in 0 until n) {
            val a = 44 + (frames * i / n) * 2
            val bEnd = 44 + (frames * (i + 1) / n) * 2
            f.seek(a)
            var pos = a
            var m = 0
            while (pos < bEnd) {
                val r = f.read(buf, 0, minOf(buf.size.toLong(), bEnd - pos).toInt())
                if (r <= 0) break
                val bb = ByteBuffer.wrap(buf, 0, r).order(ByteOrder.LITTLE_ENDIAN)
                while (bb.remaining() >= 2) m = maxOf(m, abs(bb.short.toInt()))
                pos += r
            }
            out[i] = m / 32768f
        }
        val mx = out.maxOrNull()?.takeIf { it > 0f } ?: 1f
        FloatArray(n) { (0.18f + 0.82f * out[it] / mx) }
    }
}.getOrNull()

@Composable
private fun ClipList(b: SessionBundle) {
    val shell = LocalShell.current
    val ctx = LocalContext.current
    var playing by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    val player = remember { arrayOfNulls<MediaPlayer>(1) }
    fun stop() {
        player[0]?.let { runCatching { it.stop() }; it.release() }
        player[0] = null
        playing = null
        progress = 0f
    }
    DisposableEffect(Unit) { onDispose { stop() } }
    LaunchedEffect(playing) {
        while (playing != null) {
            val p = player[0] ?: break
            progress = runCatching { p.currentPosition.toFloat() / maxOf(1, p.duration) }.getOrDefault(0f)
            delay(80)
        }
    }
    b.clips.forEachIndexed { i, clip ->
        val on = playing == clip.id
        if (i >= 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black.copy(alpha = 0.07f)))
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val bg by animateColorAsState(if (on) Lfh.Orange else Lfh.Key, label = "clipBg")
            Key(Modifier.size(44.dp), bg = bg, radius = 22.dp, onClick = {
                if (on) {
                    stop()
                } else {
                    stop()
                    runCatching {
                        val mp = MediaPlayer()
                        mp.setDataSource(clip.path)
                        mp.prepare()
                        mp.setOnCompletionListener { stop() }
                        mp.start()
                        player[0] = mp
                        playing = clip.id
                    }.onFailure { shell.toast("Clip non riproducibile") }
                }
            }) { Sans(if (on) "■" else "▶", size = 13.sp, weight = FontWeight.SemiBold) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Mono("${fmtClockShort(clip.t * 1000)} · ${b.cfg.channelLabel(clip.band)} · ${clipSeconds(clip, b.session.sampleRate)} s", size = 11.sp, color = Lfh.Ink, spacing = 0.sp)
                var peaks by remember(clip.path) { mutableStateOf<FloatArray?>(null) }
                LaunchedEffect(clip.path) { peaks = withContext(Dispatchers.IO) { wavePeaks(clip.path) } }
                Row(Modifier.fillMaxWidth().height(14.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    val pk = peaks ?: FloatArray(30) { 0.3f }
                    pk.forEachIndexed { j, h ->
                        Box(
                            Modifier
                                .weight(1f)
                                .height((h * 14).dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(if (on && j / 30f <= progress) Lfh.Orange else Color.Black.copy(alpha = 0.22f)),
                        )
                    }
                }
            }
            TextKey("CONDIVIDI", Modifier.height(36.dp), bg = Lfh.Card, radius = 7.dp, size = 9.sp) {
                val f = File(clip.path)
                if (f.exists()) Exporter.shareFile(ctx, f, clip.mime) else shell.toast("File della clip non trovato")
            }
        }
    }
}

private fun clipSeconds(c: ClipEntity, sampleRate: Int): Int {
    val len = File(c.path).length() - 44
    return if (len > 0 && sampleRate > 0) (len / 2 / sampleRate).toInt() else 0
}

// ── Dossier per LLM ──────────────────────────────────────────────────────

@Composable
fun DossierSheet(monthKey: Int) {
    val ctx = LocalContext.current
    val shell = LocalShell.current
    val dao = remember { LfhDb.get(ctx).dao() }
    val sessions by remember { dao.sessionsFlow() }.collectAsState(initial = emptyList())
    val bus by MonitorBus.state.collectAsState()
    val active = if (bus.running) bus.sessionId else null
    var preset by remember { mutableStateOf("7") }
    var part by remember { mutableStateOf("all") }
    var raw by remember { mutableStateOf(false) }
    var audio by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var lastFile by remember { mutableStateOf<File?>(null) }

    val eligible = sessions.filter { it.endedAt != null && it.id != active }.sortedBy { it.startedAt }
    val pool = when (part) {
        "N" -> eligible.filter { it.part() == "Notte" }
        "G" -> eligible.filter { it.part() == "Giorno" }
        else -> eligible
    }
    val lastT = eligible.lastOrNull()?.startedAt ?: 0L
    val sel = when (preset) {
        "month" -> pool.filter { monthKeyOf(it.startedAt) == monthKey }
        else -> pool.filter { it.startedAt > lastT - preset.toLong() * 86_400_000L }
    }.takeLast(31)
    val selIds = sel.map { it.id }.toSet()
    // le opzioni cambiate invalidano il dossier già pronto
    LaunchedEffect(selIds, raw, audio) {
        lastFile = null
        status = ""
    }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Sans("Dossier per LLM", Modifier.weight(1f), size = 19.sp, weight = FontWeight.Bold, spacing = (-0.02).em)
            Dot("%02d".format(sel.size), size = 24.sp, color = Lfh.Orange)
        }
        Sans(
            (if (sel.isNotEmpty()) "${sel.first().shortLabel()} → ${sel.last().shortLabel()} · " else "Nessuna sessione conclusa nel periodo · ") +
                "Il dossier resta locale: caricalo nella chat che preferisci.",
            size = 12.sp, color = Lfh.InkDim, lineHeight = 17.sp,
        )
        Segmented(
            listOf("7" to "GIORNI", "14" to "GIORNI", "month" to "MESE"),
            preset, { preset = it }, Modifier.fillMaxWidth(), height = 48.dp, radius = 10.dp,
            cell = { v, l, fg ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Dot(if (v == "month") MESI[monthKey % 12].uppercase() else v, size = 17.sp, color = fg, lineHeight = 1.em)
                    Mono(l, size = 8.sp, color = fg, weight = FontWeight.SemiBold, spacing = 0.1.em)
                }
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth().height(26.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
                val bars = eligible.takeLast(31)
                bars.forEach { s ->
                    val c by animateColorAsState(if (s.id in selIds) Lfh.Orange else Color.Black.copy(alpha = 0.16f), label = "bar")
                    Box(
                        Modifier
                            .weight(1f)
                            .height((4 + minOf(22, s.eventsCount * 3)).dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(c),
                    )
                }
                repeat(31 - bars.size) { Box(Modifier.weight(1f)) }
            }
            Mono("ULTIME 31 SESSIONI · ARANCIO = INCLUSE · ALTEZZA = EVENTI", size = 9.sp, spacing = 0.08.em)
        }
        Segmented(
            listOf("all" to "TUTTE", "N" to "SOLO NOTTI", "G" to "SOLO GIORNI"),
            part, { part = it }, Modifier.fillMaxWidth(), radius = 10.dp,
        )
        Column {
            SettingRow("Includi campioni al secondo", "File più grande, analisi più fine") {
                LfhSwitch(raw) { if (!busy) raw = !raw }
            }
            SettingRow("Includi le prime 3 clip per sessione", "Possono contenere voci") {
                LfhSwitch(audio) { if (!busy) audio = !audio }
            }
        }
        val inf = rememberInfiniteTransition(label = "dos")
        val sweep by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "dosP")
        Box(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .press(Hap.HEAVY) {
                    if (busy) return@press
                    val f = lastFile
                    if (f != null && f.exists()) {
                        Exporter.shareFile(ctx, f, "application/zip")
                        return@press
                    }
                    if (sel.isEmpty()) {
                        shell.toast("Nessuna sessione selezionata")
                        return@press
                    }
                    busy = true
                    status = ""
                    val ids = sel.map { it.id }
                    BgScope.launch {
                        try {
                            val file = LlmExporter.export(ctx, ids, raw, audio)
                            withContext(Dispatchers.Main) {
                                lastFile = file
                                status = "Dossier pronto: ${ids.size} sessioni. Salvalo dalla condivisione."
                            }
                            Exporter.shareFile(ctx, file, "application/zip")
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { status = "Esportazione non completata: ${e.message}" }
                        } finally {
                            withContext(Dispatchers.Main) { busy = false }
                        }
                    }
                }
                .keyFace(12.dp, Lfh.Orange, depth = 3.dp, edge = 0.18f, inset = 0.16f)
                .clip(RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Color.Black.copy(alpha = 0.16f), size = Size(size.width * sweep, size.height))
                }
            }
            Mono(
                when {
                    busy -> "PREPARAZIONE…"
                    lastFile != null -> "CONDIVIDI DI NUOVO"
                    else -> "CREA E CONDIVIDI ZIP"
                },
                size = 11.sp, color = Lfh.Ink, weight = FontWeight.SemiBold,
            )
        }
        if (status.isNotEmpty()) Sans(status, size = 12.sp, color = Lfh.InkDim, lineHeight = 17.sp)
    }
}
