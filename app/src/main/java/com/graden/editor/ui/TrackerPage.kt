package com.graden.editor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.CamSolve
import com.graden.editor.CamTracker
import com.graden.editor.EditorViewModel
import com.graden.editor.PairModel
import com.graden.editor.TrackRules
import com.graden.editor.TrackState

private val TRK_YELLOW = Color(0xFFFFD84D)
private val TRK_BLUE = Color(0xFF4C9AFF)
private val TRK_GREEN = Color(0xFF3DDC84)
private val TRK_RED = Color(0xFFFF5A5A)

private fun stateColor(s: Int) = when (s) {
    TrackState.NEW -> TRK_YELLOW
    TrackState.ACCEPTED -> TRK_GREEN
    TrackState.REJECTED -> TRK_RED
    else -> TRK_BLUE
}

/** The camera tracker: follows points through the selected clip, then works out how the camera moved. */
@Composable
internal fun TrackerOverlay(vm: EditorViewModel) {
    BackHandler(vm.trackOpen) { vm.closeTracker() }
    val tick = vm.trackTick
    val tracker = vm.tracker
    val stage = vm.trackStage
    val solve = vm.trackSolve
    var showPts by remember { mutableStateOf(true) }
    var showRej by remember { mutableStateOf(true) }
    val frames = tracker?.frames ?: 0
    val frame = vm.trackFrame.coerceIn(0, (frames - 1).coerceAtLeast(0))
    val live = stage == 1
    val busy = stage == 1 || stage == 3
    val pts = remember(tick, frame, stage, tracker) {
        if (tracker == null || stage == 0 || stage == 3) emptyList() else if (live) tracker.livePoints() else tracker.pointsAt(frame)
    }
    val sel = vm.trackSelected
    val selInfo = remember(sel, tick, tracker, stage) { if (sel >= 0 && !busy) tracker?.info(sel) else null }
    val ar = if (tracker != null) tracker.w.toFloat() / tracker.h else 16f / 9f

    Column(Modifier.fillMaxSize().background(Color(0xFF0B0B0E)).pointerInput(Unit) {}.statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Camera tracker", color = Palette.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TrkChip("Close") { vm.closeTracker() }
        }
        Canvas(
            Modifier.fillMaxWidth().height(260.dp).background(Color.Black).pointerInput(tracker, frame, stage, tick) {
                detectTapGestures { off ->
                    if (busy || tracker == null) return@detectTapGestures
                    val vw = size.width.toFloat(); val vh = size.height.toFloat()
                    var dw = vw; var dh = dw / ar
                    if (dh > vh) { dh = vh; dw = dh * ar }
                    val ox = (vw - dw) / 2f; val oy = (vh - dh) / 2f; val sc = dw / tracker.w
                    var best = -1; var bd = 30.dp.toPx().let { it * it }
                    for (p in pts) {
                        if (p.state == TrackState.REJECTED && !showRej) continue
                        val dx = ox + p.x * sc - off.x; val dy = oy + p.y * sc - off.y
                        val d = dx * dx + dy * dy
                        if (d < bd) { bd = d; best = p.id }
                    }
                    vm.trackSelected = best
                }
            },
        ) {
            val vw = size.width; val vh = size.height
            var dw = vw; var dh = dw / ar
            if (dh > vh) { dh = vh; dw = dh * ar }
            val ox = (vw - dw) / 2f; val oy = (vh - dh) / 2f
            if (tracker != null) {
                val bmp = if (live) tracker.liveBitmap() else tracker.thumbFor(frame)
                if (bmp != null) drawContext.canvas.nativeCanvas.drawBitmap(bmp, null, android.graphics.RectF(ox, oy, ox + dw, oy + dh), null)
                val sc = dw / tracker.w
                if (showPts) {
                    val r = 3.dp.toPx()
                    for (p in pts) {
                        if (p.state == TrackState.REJECTED && !showRej) continue
                        drawCircle(stateColor(p.state), r, Offset(ox + p.x * sc, oy + p.y * sc), style = Stroke(width = 1.6f.dp.toPx()))
                    }
                }
                if (selInfo != null && selInfo.path.size >= 4) {
                    var i = 0
                    while (i + 3 < selInfo.path.size) {
                        drawLine(Color.White, Offset(ox + selInfo.path[i] * sc, oy + selInfo.path[i + 1] * sc), Offset(ox + selInfo.path[i + 2] * sc, oy + selInfo.path[i + 3] * sc), strokeWidth = 2f)
                        i += 2
                    }
                }
                for (p in pts) if (p.id == sel) drawCircle(Color.White, 8.dp.toPx(), Offset(ox + p.x * sc, oy + p.y * sc), style = Stroke(width = 2.dp.toPx()))
            }
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (frames > 1 && !live) {
                Slider(
                    value = frame.toFloat(), onValueChange = { vm.trackFrame = it.toInt() }, valueRange = 0f..(frames - 1).toFloat(),
                    colors = SliderDefaults.colors(thumbColor = Palette.Accent, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line),
                    modifier = Modifier.padding(horizontal = 14.dp),
                )
                val sec = if (tracker != null && tracker.timesUs.isNotEmpty()) ((tracker.timesUs.getOrNull(frame) ?: 0L) - tracker.timesUs[0]) / 1e6f else 0f
                Text("Frame ${frame + 1} of $frames · ${String.format(java.util.Locale.US, "%.2f", sec)} s", color = Palette.TextDim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 18.dp))
            }

            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (stage) {
                    1 -> TrkChip("Stop") { vm.trackCancel() }
                    3 -> Text("Solving…", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
                    else -> TrkChip(if (stage == 0) "Analyse" else "Analyse again") { vm.trackAnalyse() }
                }
                if (stage == 2 || stage == 4) TrkChip(if (stage == 4) "Solve again" else "Solve", on = true) { vm.trackSolveRun() }
                if (!busy && sel >= 0) TrkChip("Reject point") { vm.trackRejectSelected() }
                if (!busy && stage != 0) TrkChip("Reset") { vm.trackReset() }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TrkChip(if (showPts) "Points: on" else "Points: off", on = showPts) { showPts = !showPts }
                TrkChip(if (showRej) "Rejected: shown" else "Rejected: hidden", on = showRej) { showRej = !showRej }
            }
            val lens = listOf(0f, 50f, 65f, 80f)
            Choice(listOf("Lens: auto", "50°", "65°", "80°"), lens.indexOf(vm.trackHfov).coerceAtLeast(0), Modifier.padding(horizontal = 18.dp, vertical = 8.dp), enabled = !busy) { vm.trackHfov = lens[it] }
            Row(Modifier.padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Legend(TRK_YELLOW, "new"); Legend(TRK_BLUE, "tracked"); Legend(TRK_GREEN, "in the solve"); Legend(TRK_RED, "rejected")
            }

            vm.trackError?.let { Text(it, color = TRK_RED, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) }

            // Numbers, all measured.
            TrkHead("TRACKING")
            if (tracker == null) TrkLine("Pick Analyse to follow points through this clip. It runs in the background.")
            else {
                TrkLine("Frames analysed: $frames")
                TrkLine("Points in this frame: ${pts.size}")
                if (vm.trackSeconds > 0f) TrkLine("Took ${String.format(java.util.Locale.US, "%.1f", vm.trackSeconds)} s")
                if (live) TrkLine("Analysing: ${(vm.trackProgress * 100).toInt()}%")
            }
            if (selInfo != null) {
                TrkHead("SELECTED POINT")
                TrkLine("Point ${sel}: ${stateName(selInfo.state)}")
                TrkLine("Followed for ${selInfo.length} frames, from frame ${selInfo.first + 1}")
                TrkLine("Off the still-scene model in ${selInfo.epipolarOutliers} of them while tracking")
                if (selInfo.inliers + selInfo.outliers > 0) TrkLine("Camera solve: agreed in ${selInfo.inliers} pairs, disagreed in ${selInfo.outliers}")
            }
            if (solve != null) SolveReport(vm, solve, frame)
        }
    }
}

private fun stateName(s: Int) = when (s) {
    TrackState.ACCEPTED -> "used by the solve"
    TrackState.REJECTED -> "rejected"
    else -> "tracked"
}

@Composable
private fun SolveReport(vm: EditorViewModel, s: CamSolve, frame: Int) {
    val statusName = when (s.status) { 2 -> "Solved"; 1 -> "Partial"; else -> "Not solved" }
    val statusColor = when (s.status) { 2 -> TRK_GREEN; 1 -> TRK_YELLOW; else -> TRK_RED }
    TrkHead("CAMERA SOLVE")
    Row(Modifier.padding(horizontal = 18.dp, vertical = 2.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(statusName, color = statusColor, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text("  ·  " + s.sceneClass, color = Palette.Text, fontSize = 12.sp)
    }
    val lens = if (vm.trackHfov > 0f) "set by you" else if (s.lensFound) "estimated from the footage" else "assumed"
    TrkLine("Lens: ${s.hfov.toInt()}° wide ($lens)")
    TrkLine("Frame pairs solved: ${(s.solvedShare * 100).toInt()}%  (moved through depth ${s.general}, flat ${s.planar}, turned in place ${s.rotation}, still ${s.still}, no solution ${s.failed})")
    TrkLine("Matched points agreeing with the camera motion: ${(s.meanRatio * 100).toInt()}%")
    TrkLine("Epipolar error: median ${String.format(java.util.Locale.US, "%.2f", s.medianError)} px")
    TrkLine("Points: ${s.tracksAccepted} used, ${s.tracksRejected} rejected, of ${s.tracksTotal} followed")
    TrkLine("Picture covered by points: ${(s.meanCoverage * 100).toInt()}%")
    Text(
        "Epipolar error is how far matched points sit from where the camera motion says they should. It is not the 3D reprojection error: that needs the points triangulated, which is the next step.",
        color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
    )
    for (n in s.notes) Text("• $n", color = Palette.Text, fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))

    TrkHead("ERROR PER FRAME")
    if (s.frames > frame && frame > 0) {
        val m = s.model(frame)
        TrkLine("Frame ${frame + 1}: camera ${PairModel.label(m)}" + if (m == PairModel.GENERAL || m == PairModel.PLANAR || m == PairModel.ROTATION) ", error ${String.format(java.util.Locale.US, "%.2f", s.error(frame))} px, ${s.inliers(frame)} of ${s.matches(frame)} points agree" else "")
    }
    ErrorGraph(vm, s, frame)
    Text("Green: under ${TrackRules.errGood} px · yellow: under ${TrackRules.errOk} px · red: more, or no solution. Tap or drag to look at a frame.", color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
}

@Composable
private fun ErrorGraph(vm: EditorViewModel, s: CamSolve, frame: Int) {
    val ymax = TrackRules.errOk * 2f
    Canvas(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp).height(80.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).background(Color(0xFF14141A))
            .pointerInput(s) {
                detectTapGestures { o -> vm.trackFrame = ((o.x / size.width) * (s.frames - 1)).toInt().coerceIn(0, s.frames - 1) }
            }
            .pointerInput(s) {
                detectDragGestures { c, _ -> vm.trackFrame = ((c.position.x / size.width) * (s.frames - 1)).toInt().coerceIn(0, s.frames - 1) }
            },
    ) {
        val w = size.width; val h = size.height
        val bar = (w / s.frames).coerceAtLeast(1f)
        for (i in 1 until s.frames) {
            val m = s.model(i)
            val x = i.toFloat() / (s.frames - 1) * w
            if (m == PairModel.FAILED) { drawLine(TRK_RED, Offset(x, 0f), Offset(x, h), strokeWidth = bar); continue }
            if (m == PairModel.STILL) continue
            val e = s.error(i)
            val col = if (e <= TrackRules.errGood) TRK_GREEN else if (e <= TrackRules.errOk) TRK_YELLOW else TRK_RED
            val top = h * (1f - (e / ymax).coerceIn(0.02f, 1f))
            drawLine(col, Offset(x, h), Offset(x, top), strokeWidth = bar)
        }
        if (s.frames > 1) {
            val x = frame.toFloat() / (s.frames - 1) * w
            drawLine(Color.White, Offset(x, 0f), Offset(x, h), strokeWidth = 2f)
        }
    }
}

@Composable
private fun Legend(c: Color, text: String) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(c))
        Text(" $text", color = Palette.TextDim, fontSize = 11.sp)
    }
}

@Composable
private fun TrkHead(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(start = 18.dp, top = 14.dp, bottom = 2.dp))
}

@Composable
private fun TrkLine(text: String) {
    Text(text, color = Palette.Text, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 1.dp))
}

@Composable
private fun TrkChip(text: String, on: Boolean = false, onClick: () -> Unit) {
    Text(
        text, color = if (on) Palette.Accent else Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false, fontFamily = FontFamily.Default,
        modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, if (on) Palette.Accent else Palette.Line, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
    )
}
