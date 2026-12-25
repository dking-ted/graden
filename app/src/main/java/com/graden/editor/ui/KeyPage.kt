package com.graden.editor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import com.graden.editor.ShapeLib
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.ChromaKey
import com.graden.editor.EditorViewModel
import com.graden.editor.KeyFx
import com.graden.editor.MaskShape
import com.graden.editor.MagicMask
import com.graden.editor.ShapeKey
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private val KeyPgGold = Color(0xFFF5C451)
private val KeyPgGood = Color(0xFF7BE0A3)
private val KeyPgBad = Color(0xFFEF6A6A)
private val KeyPgWell = Color(0xFF15161B)
private val KeyPgLift = Color(0xFF2A2B33)
private val KeyPgHair = Color(0xFF24252C)

// ---- top bar ---------------------------------------------------------------------------------------------------------

@Composable
fun KeyTopBar(vm: EditorViewModel) {
    BackHandler(vm.keyOpen) { vm.closeKey() }
    val l = vm.keyTarget
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BarKey(Lucide.X, "Close") { vm.closeKey() }
        Column(Modifier.weight(1f).padding(start = 2.dp)) {
            Text("Key & Mask", color = Pro.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            Text(l?.let { vm.assets[it.clip.assetId]?.name } ?: "", color = Pro.Dim, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DoneKey { vm.closeKey() }
    }
}

// ---- small parts -----------------------------------------------------------------------------------------------------

@Composable
private fun KeyPgSeg(options: List<String>, selected: Int, modifier: Modifier = Modifier, onPick: (Int) -> Unit) {
    Row(modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(11.dp)).background(KeyPgWell).border(1.dp, KeyPgHair, RoundedCornerShape(11.dp)).padding(3.dp)) {
        options.forEachIndexed { i, o ->
            val on = i == selected
            val bg by animateColorAsState(if (on) KeyPgLift else Color.Transparent, tween(140), label = "kseg")
            Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(bg).clickable { onPick(i) }, contentAlignment = Alignment.Center) {
                Text(o, color = if (on) Pro.Text else Pro.Dim, fontSize = 12.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun KeyPgHead(text: String) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 7.dp, start = 2.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = Pro.Dim, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun KeyPgAction(icon: ImageVector, label: String, on: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val bg by animateColorAsState(if (on) KeyPgGold.copy(alpha = .14f) else KeyPgWell, tween(140), label = "kact")
    val ink = if (!enabled) Pro.Faint else if (on) KeyPgGold else Pro.Text
    Row(modifier.height(40.dp).clip(RoundedCornerShape(11.dp)).background(bg).border(1.dp, if (on) KeyPgGold.copy(alpha = .45f) else KeyPgHair, RoundedCornerShape(11.dp)).clickable(enabled = enabled, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(7.dp))
        Text(label, color = ink, fontSize = 12.5.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun KeyPgNote(text: String, colour: Color = Pro.Dim) {
    Text(text, color = colour, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp))
}

@Composable
private fun KeyPgSlide(vm: EditorViewModel, label: String, value: Float, min: Float, max: Float, neutral: Float, format: String = "%.2f", after: (() -> Unit)? = null, set: (KeyFx, Float) -> KeyFx) {
    ProSliderRaw(label, value, min, max, neutral, format,
        onStart = { vm.gradeStart() }, onChange = { v -> vm.setKey { set(it, v) } }, onEnd = { vm.gradeEnd(); after?.invoke() },
        onReset = { vm.setKeyOnce { set(it, neutral) }; after?.invoke() }, onType = null)
}

@Composable
private fun KeyPgShapeSlide(vm: EditorViewModel, i: Int, label: String, value: Float, min: Float, max: Float, neutral: Float, format: String = "%.2f", set: (MaskShape, Float) -> MaskShape) {
    ProSliderRaw(label, value, min, max, neutral, format,
        onStart = { vm.gradeStart() }, onChange = { v -> vm.setShape(i) { set(it, v) } }, onEnd = { vm.gradeEnd() },
        onReset = { vm.gradeStart(); vm.setShape(i) { set(it, neutral) }; vm.gradeEnd() }, onType = null)
}

@Composable
private fun KeyPgWorking(vm: EditorViewModel, busy: Float) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(vm.matteBusy.ifEmpty { "Working" }, color = Pro.Text, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("${(busy * 100).toInt()}%", color = Palette.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(6.dp))
            BarKey(Lucide.X, "Stop") { vm.cancelMatte() }
        }
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(KeyPgHair)) {
            Box(Modifier.fillMaxWidth(busy.coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(Palette.Accent))
        }
    }
}

// ---- body ------------------------------------------------------------------------------------------------------------

@Composable
fun KeyBody(vm: EditorViewModel, modifier: Modifier) {
    val gt = vm.gradeTarget?.clip?.id
    LaunchedEffect(gt) { vm.keyFollow() }
    // Still showing its clip while the page slides away.
    var lastClip by remember { mutableStateOf(vm.keyTarget?.clip) }
    if (vm.keyOpen) lastClip = vm.keyTarget?.clip
    val clip = lastClip
    val fx = clip?.key ?: KeyFx()
    Column(modifier.fillMaxWidth().background(Palette.Bg)) {
        Box(Modifier.padding(horizontal = 8.dp).padding(top = 6.dp)) { ColorTimeline(vm, 78.dp) }
        ColorTransport(vm)
        vm.matteProgress?.let { KeyPgWorking(vm, it) }
        Box(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) { KeyPgSeg(listOf("Key", "Magic mask"), if (vm.keyTool == 2) 1 else 0) { vm.keyTool = if (it == 1) 2 else 0; vm.keyPickArmed = false } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(bottom = 16.dp)) {
            when (vm.keyTool) {
                0 -> KeyTab(vm, fx.chroma)
                1 -> ShapesTab(vm, fx)
                else -> MagicTab(vm, fx.magic)
            }
            KeyPgHead("View")
            KeyPgSeg(listOf("Normal", "Matte", "Checker", "Red"), vm.keyView) { vm.keyView = it }
        }
    }
}

@Composable
private fun KeyTab(vm: EditorViewModel, ck: ChromaKey) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Wand, if (ck.on) "Key on" else "Key off", on = ck.on, modifier = Modifier.weight(1f)) { vm.setKeyOnce { it.copy(chroma = it.chroma.copy(on = !it.chroma.on)) } }
        KeyPgAction(Lucide.Droplet, if (vm.keyPickArmed) "Tap the screen" else "Pick colour", on = vm.keyPickArmed, modifier = Modifier.weight(1f)) { vm.keyPickArmed = !vm.keyPickArmed }
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(11.dp)).background(Color(ck.colour)).border(1.dp, KeyPgHair, RoundedCornerShape(11.dp)))
        KeyPgAction(Lucide.Circle, "Green", modifier = Modifier.weight(1f)) { vm.setKeyOnce { it.copy(chroma = it.chroma.copy(on = true, colour = 0xFF1FBF3F.toInt())) } }
        KeyPgAction(Lucide.Circle, "Blue", modifier = Modifier.weight(1f)) { vm.setKeyOnce { it.copy(chroma = it.chroma.copy(on = true, colour = 0xFF2A4BD8.toInt())) } }
    }
    if (vm.keyPickArmed) KeyPgNote("Tap the screen colour on the picture, in a spot that is lit evenly.", KeyPgGold)
    KeyPgHead("Matte")
    KeyPgSlide(vm, "Tolerance", ck.tolerance, 0f, 1f, 0.15f) { k, v -> k.copy(chroma = k.chroma.copy(tolerance = v)) }
    KeyPgSlide(vm, "Softness", ck.softness, 0f, 1f, 0.30f) { k, v -> k.copy(chroma = k.chroma.copy(softness = v)) }
    KeyPgSlide(vm, "Keep highlights", ck.highlights, 0f, 1f, 0f) { k, v -> k.copy(chroma = k.chroma.copy(highlights = v)) }
    KeyPgSlide(vm, "Keep shadows", ck.shadows, 0f, 1f, 0f) { k, v -> k.copy(chroma = k.chroma.copy(shadows = v)) }
    KeyPgSlide(vm, "Clean background", ck.pedestal, 0f, 1f, 0f) { k, v -> k.copy(chroma = k.chroma.copy(pedestal = v)) }
    KeyPgHead("Edge")
    KeyPgSlide(vm, "Choke", ck.choke, -1f, 1f, 0f) { k, v -> k.copy(chroma = k.chroma.copy(choke = v)) }
    KeyPgSlide(vm, "Soften", ck.soften, 0f, 1f, 0f) { k, v -> k.copy(chroma = k.chroma.copy(soften = v)) }
    KeyPgSlide(vm, "Edge colour", ck.edgeColour, 0f, 1f, 0.6f) { k, v -> k.copy(chroma = k.chroma.copy(edgeColour = v)) }
    KeyPgHead("Spill")
    KeyPgSlide(vm, "Remove spill", ck.despill, 0f, 1f, 0.7f) { k, v -> k.copy(chroma = k.chroma.copy(despill = v)) }
    KeyPgSlide(vm, "Spill range", ck.spillRange, 0f, 1f, 0.5f) { k, v -> k.copy(chroma = k.chroma.copy(spillRange = v)) }
    KeyPgAction(Lucide.RotateCcw, "Reset key", modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { vm.setKeyOnce { it.copy(chroma = ChromaKey(on = it.chroma.on, colour = it.chroma.colour)) } }
}

@Composable
private fun ShapesTab(vm: EditorViewModel, fx: KeyFx) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Circle, "Ellipse", modifier = Modifier.weight(1f)) { vm.addShape(MaskShape.ELLIPSE) }
        KeyPgAction(Lucide.Crop, "Box", modifier = Modifier.weight(1f)) { vm.addShape(MaskShape.RECT) }
        KeyPgAction(Lucide.Pencil, "Pen", modifier = Modifier.weight(1f)) { vm.addShape(MaskShape.PATH); vm.keyAddPoints = false }
    }
    // A split on a button of its own, and the other ready-made shapes behind a second one.
    var library by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Scissors, "Split", modifier = Modifier.weight(1f)) { vm.addShapePoints(ShapeLib.splits.first().points(vm.keyAspect())) }
        KeyPgAction(Lucide.Plus, if (library) "Hide shapes" else "More shapes", on = library, modifier = Modifier.weight(1f)) { library = !library }
    }
    if (library) ShapeLibraryPanel(onPick = { e -> vm.addShapePoints(e.points(vm.keyAspect())) })
    if (fx.shapes.isEmpty()) { KeyPgNote("Add a shape, then drag it on the picture. Shapes add to each other, cut out of each other, or overlap."); return }
    val i = vm.keyShape.coerceIn(0, fx.shapes.size - 1)
    val sh = fx.shapes[i]
    KeyPgHead("Shape")
    KeyPgSeg(fx.shapes.mapIndexed { j, s -> "${j + 1} " + when (s.kind) { MaskShape.ELLIPSE -> "Ellipse"; MaskShape.RECT -> "Box"; else -> "Pen" } }, i) { vm.keyShape = it }
    Box(Modifier.padding(top = 8.dp)) { KeyPgSeg(listOf("Add", "Subtract", "Overlap"), sh.mode) { m -> vm.setKeyOnce { k -> k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) s.copy(mode = m) else s }) } } }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Eye, "Invert", on = sh.invert, modifier = Modifier.weight(1f)) { vm.gradeStart(); vm.setShape(i) { it.copy(invert = !it.invert) }; vm.gradeEnd() }
        KeyPgAction(Lucide.Trash, "Delete", modifier = Modifier.weight(1f)) { vm.removeShape(i) }
    }
    if (sh.kind == MaskShape.PATH) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyPgAction(Lucide.Plus, if (vm.keyAddPoints) "Tap to add corners" else "Add corners", on = vm.keyAddPoints, modifier = Modifier.weight(1f)) { vm.keyAddPoints = !vm.keyAddPoints }
        }
        KeyPgNote("Drag a corner to move it. Hold a corner to remove it.")
    }
    KeyPgHead("Edge")
    KeyPgShapeSlide(vm, i, "Feather", sh.feather, 0f, 0.3f, 0.02f) { s, v -> s.copy(feather = v) }
    KeyPgShapeSlide(vm, i, "Expand", sh.expand, -0.2f, 0.2f, 0f) { s, v -> s.copy(expand = v) }
    KeyPgShapeSlide(vm, i, "Opacity", sh.opacity, 0f, 1f, 1f) { s, v -> s.copy(opacity = v) }
    if (sh.kind == MaskShape.RECT) KeyPgShapeSlide(vm, i, "Corner round", sh.round, 0f, 1f, 0.12f) { s, v -> s.copy(round = v) }
    KeyPgHead("Movement")
    val c = vm.keyTarget?.clip
    val us = c?.let { vm.stabStillUs(it) ?: it.inUs } ?: 0L
    val here = sh.keys.any { abs(it.us - us) <= 15_000L }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Plus, if (here) "Key here" else "Add key here", on = here, enabled = !here, modifier = Modifier.weight(1f)) {
            vm.setKeyOnce { k -> k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) {
                // A pen path keeps its outline as it looks now, so adding a key never moves it.
                val made = if (s.kind == MaskShape.PATH) ShapeKey(us, pts = s.at(us, vm.keyAspect()).points) else ShapeKey(us)
                s.copy(keys = (s.keys + made).sortedBy { it.us })
            } else s }) }
        }
        KeyPgAction(Lucide.Minus, "Remove key", enabled = here, modifier = Modifier.weight(1f)) {
            vm.setKeyOnce { k -> k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) s.copy(keys = s.keys.filter { abs(it.us - us) > 15_000L }) else s }) }
        }
    }
    // Rotoscoping: step through the frames and fix the outline; each change makes a key.
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.ChevronLeft, "1 frame", modifier = Modifier.weight(1f)) { vm.stepFrames(-1) }
        KeyPgAction(Lucide.ChevronRight, "1 frame", modifier = Modifier.weight(1f)) { vm.stepFrames(1) }
        KeyPgAction(Lucide.ChevronRight, "5 frames", modifier = Modifier.weight(1f)) { vm.stepFrames(5) }
    }
    val before = sh.keys.filter { it.us < us - 15_000L }.maxByOrNull { it.us }
    val after = sh.keys.filter { it.us > us + 15_000L }.minByOrNull { it.us }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.SkipBack, "Last key", enabled = c != null && before != null, modifier = Modifier.weight(1f)) {
            if (c != null && before != null) vm.seek(c.startUs + c.localOfSrc(before.us))
        }
        KeyPgAction(Lucide.SkipForward, "Next key", enabled = c != null && after != null, modifier = Modifier.weight(1f)) {
            if (c != null && after != null) vm.seek(c.startUs + c.localOfSrc(after.us))
        }
    }
    KeyPgNote(
        if (sh.keys.isEmpty()) "To rotoscope: trace the outline with Pen, tap Add key here, step forward a few frames and drag the corners to match. Each change makes a new key."
        else "${sh.keys.size} key(s). Step to another frame and drag the shape or its corners: a key is made there."
    )
    if (sh.keys.isNotEmpty()) KeyPgAction(Lucide.RotateCcw, "Clear keys", modifier = Modifier.fillMaxWidth()) {
        vm.setKeyOnce { k -> k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) s.copy(keys = emptyList()) else s }) }
    }
}

@Composable
private fun MagicTab(vm: EditorViewModel, mg: MagicMask) {
    val busy = vm.matteProgress != null
    val ready = vm.matteReady
    val c = vm.keyTarget?.clip
    val outside = ready && c != null && (c.inUs < mg.fromUs - 100_000L || c.outUs > mg.toUs + 100_000L)
    vm.matteNote?.let { KeyPgNote(it, if (ready) KeyPgGold else KeyPgBad) }
    if (!ready) {
        KeyPgNote("Finds every person in this clip with AI, then you tap who to keep. It runs on this phone, nothing is uploaded.")
        KeyPgHead("Quality")
        KeyPgSeg(listOf("Faster", "Better", "Enhanced"), mg.quality) { q -> vm.setKeyOnce { it.copy(magic = it.magic.copy(quality = q)) } }
        KeyPgAction(Lucide.Users, "Find people", enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { vm.analyseMatte(mg.quality) }
        return
    }
    if (outside) KeyPgNote("The clip now plays more than was analysed. Find people again to cover it.", KeyPgGold)
    KeyPgHead("Who")
    KeyPgSeg(listOf("Keep this person", "Take this one out"), if (vm.keyTapAdd) 0 else 1) { vm.keyTapAdd = it == 0 }
    KeyPgNote(if (mg.seeds.isEmpty()) "Everyone found is kept. Tap a person on the picture to keep only them." else "${mg.seeds.size} tap(s). The person is followed forwards and backwards from where you tapped.")
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Undo, "Undo tap", enabled = mg.seeds.isNotEmpty() && !busy, modifier = Modifier.weight(1f)) { vm.matteUndoTap() }
        KeyPgAction(Lucide.RotateCcw, "Everyone", enabled = mg.seeds.isNotEmpty() && !busy, modifier = Modifier.weight(1f)) { vm.matteClearTaps() }
    }
    KeyPgHead("Matte")
    KeyPgSlide(vm, "Consistency", mg.consistency, 0f, 1f, 0.4f, after = { vm.reselectMatte() }) { k, v -> k.copy(magic = k.magic.copy(consistency = v)) }
    KeyPgSlide(vm, "Edge snap", mg.refine, 0f, 1f, 0.6f) { k, v -> k.copy(magic = k.magic.copy(refine = v)) }
    KeyPgSlide(vm, "Clean black", mg.cleanBlack, 0f, 1f, 0f) { k, v -> k.copy(magic = k.magic.copy(cleanBlack = v)) }
    KeyPgSlide(vm, "Clean white", mg.cleanWhite, 0f, 1f, 1f) { k, v -> k.copy(magic = k.magic.copy(cleanWhite = v)) }
    KeyPgSlide(vm, "Shrink / grow", mg.grow, -1f, 1f, 0f) { k, v -> k.copy(magic = k.magic.copy(grow = v)) }
    KeyPgSlide(vm, "Blur", mg.blur, 0f, 1f, 0f) { k, v -> k.copy(magic = k.magic.copy(blur = v)) }
    KeyPgSlide(vm, "Opacity", mg.opacity, 0f, 1f, 1f) { k, v -> k.copy(magic = k.magic.copy(opacity = v)) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyPgAction(Lucide.Eye, "Invert", on = mg.invert, modifier = Modifier.weight(1f)) { vm.setKeyOnce { it.copy(magic = it.magic.copy(invert = !it.magic.invert)) } }
        KeyPgAction(Lucide.Trash, "Remove mask", modifier = Modifier.weight(1f)) { vm.matteRemove() }
    }
    KeyPgHead("Quality")
    KeyPgSeg(listOf("Faster", "Better", "Enhanced"), mg.quality) { q -> vm.setKeyOnce { it.copy(magic = it.magic.copy(quality = q)) } }
    KeyPgAction(Lucide.Users, "Find people again", enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { vm.analyseMatte(mg.quality) }
}

// ---- on the picture --------------------------------------------------------------------------------------------------

/** Where a clip lands in the preview area: left, top, width, height. */
private fun keyPlaced(w: Float, h: Float, canvasAspect: Float, aspect: Float, fill: Boolean, scale: Float, tx: Float, ty: Float): FloatArray {
    val cv = keyFit(w, h, canvasAspect)
    val inner = if (fill) { val a = cv[2] / cv[3]; if (aspect > a) floatArrayOf(0f, 0f, cv[3] * aspect, cv[3]) else floatArrayOf(0f, 0f, cv[2], cv[2] / aspect) } else keyFit(cv[2], cv[3], aspect)
    val pw = inner[2] * scale; val ph = inner[3] * scale
    return floatArrayOf(cv[0] + cv[2] / 2 - pw / 2 + tx * cv[2], cv[1] + cv[3] / 2 - ph / 2 + ty * cv[3], pw, ph)
}

private fun keyFit(w: Float, h: Float, aspect: Float): FloatArray {
    val a = w / h
    return if (aspect > a) { val ph = w / aspect; floatArrayOf(0f, (h - ph) / 2, w, ph) } else { val pw = h * aspect; floatArrayOf((w - pw) / 2, 0f, pw, h) }
}

private enum class KeyPgGrab { NONE, BODY, RIGHT, DOWN, TURN, CORNER }

/** A shape as edited at the playhead: a shape with no keys changes itself, a keyed one gets a key here. */
private fun keyedEdit(base: MaskShape, e: MaskShape, us: Long): MaskShape {
    if (base.keys.isEmpty()) return e.copy(keys = emptyList())
    val k: ShapeKey = if (base.kind != MaskShape.PATH) {
        ShapeKey(us, e.cx - base.cx, e.cy - base.cy, if (base.rx > 1e-4f) e.rx / base.rx else 1f, e.angle - base.angle, e.feather)
    } else {
        // A pen path keeps its whole outline at this moment, so each corner can move on its own (rotoscoping).
        ShapeKey(us, feather = e.feather, pts = e.points)
    }
    return base.copy(keys = (base.keys.filter { abs(it.us - us) > 15_000L } + k).sortedBy { it.us })
}

/**
 * [s] as two fingers leave it: what was midway between them at [from] is now at [to], turned by [turn] radians and
 * sized by [zoom]. [b] is where the picture sits on the screen (left, top, width, height).
 */
private fun pinched(s: MaskShape, from: Offset, to: Offset, zoom: Float, turn: Float, b: FloatArray): MaskShape {
    val c = cos(turn)
    val sn = sin(turn)
    fun moved(nx: Float, ny: Float): Offset {
        val dx = (b[0] + nx * b[2] - from.x) * zoom
        val dy = (b[1] + ny * b[3] - from.y) * zoom
        return Offset((to.x + dx * c - dy * sn - b[0]) / b[2], (to.y + dx * sn + dy * c - b[1]) / b[3])
    }
    if (s.kind == MaskShape.PATH) {
        val out = ArrayList<Float>(s.points.size)
        for (j in 0 until s.corners) {
            val q = moved(s.points[j * 2], s.points[j * 2 + 1])
            out += q.x
            out += q.y
        }
        return s.copy(points = out)
    }
    val q = moved(s.cx, s.cy)
    return s.copy(
        cx = q.x, cy = q.y,
        rx = (s.rx * zoom).coerceIn(0.02f, 8f), ry = (s.ry * zoom).coerceIn(0.02f, 8f),
        angle = s.angle + (turn * 180.0 / PI).toFloat(),
    )
}

@Composable
fun KeyOverlay(vm: EditorViewModel) {
    val c = vm.keyTarget?.clip ?: return
    val a = vm.assets[c.assetId] ?: return
    if (vm.isPlaying) return
    val aspect = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 16f / 9f
    val canvasAspect = vm.meta.width.toFloat() / vm.meta.height.coerceAtLeast(1)
    val fill = vm.meta.scaling == "Fill"
    val tf = c.tf
    val fitted = vm.centreScaleOf(c) * tf.scale
    val us = vm.stabStillUs(c) ?: c.inUs
    val fx = c.key ?: KeyFx()
    val dpx = LocalDensity.current.density
    val vmNow by rememberUpdatedState(vm)
    val fxNow by rememberUpdatedState(fx)
    val usNow by rememberUpdatedState(us)
    val aspectNow by rememberUpdatedState(aspect)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val box = keyPlaced(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), canvasAspect, aspect, fill, fitted, tf.x, tf.y)
        val boxNow by rememberUpdatedState(box)
        val tool = vm.keyTool
        val sel = vm.keyShape.coerceIn(0, max(0, fx.shapes.size - 1))
        val shown = fx.shapes.map { it.at(us, aspect) }
        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val b = boxNow
                val bw = b[2]; val bh = b[3]
                if (bw < 2f || bh < 2f) return@awaitEachGesture
                val v = vmNow
                val toNx = { p: Offset -> (p.x - b[0]) / bw }
                val toNy = { p: Offset -> (p.y - b[1]) / bh }
                val inside = down.position.x >= b[0] && down.position.x <= b[0] + bw && down.position.y >= b[1] && down.position.y <= b[1] + bh
                val t0 = down.position
                val started = android.os.SystemClock.uptimeMillis()
                var moved = false
                var grab = KeyPgGrab.NONE
                var corner = -1
                val idx = v.keyShape.coerceIn(0, max(0, fxNow.shapes.size - 1))
                val base = fxNow.shapes.getOrNull(idx)
                var cur: MaskShape? = base?.at(usNow, aspectNow)
                val reach = 26f * dpx
                if (v.keyTool == 1 && base != null && cur != null) {
                    val s = cur
                    if (s.kind == MaskShape.PATH) {
                        for (j in 0 until s.corners) {
                            val p = Offset(b[0] + s.points[j * 2] * bw, b[1] + s.points[j * 2 + 1] * bh)
                            if ((p - t0).getDistance() < reach) { grab = KeyPgGrab.CORNER; corner = j; break }
                        }
                    } else {
                        val cx = b[0] + s.cx * bw; val cy = b[1] + s.cy * bh
                        val th = (s.angle * PI / 180.0).toFloat()
                        val ex = Offset(cos(th), sin(th)); val ey = Offset(-sin(th), cos(th))
                        val c0 = Offset(cx, cy)
                        val right = c0 + ex * (s.rx * bh); val downH = c0 + ey * (s.ry * bh); val turn = c0 - ey * (s.ry * bh + 34f * dpx)
                        grab = when {
                            (turn - t0).getDistance() < reach -> KeyPgGrab.TURN
                            (right - t0).getDistance() < reach -> KeyPgGrab.RIGHT
                            (downH - t0).getDistance() < reach -> KeyPgGrab.DOWN
                            else -> KeyPgGrab.NONE
                        }
                    }
                    // A drag that starts anywhere else moves the chosen shape, so it need not be under the finger.
                    if (grab == KeyPgGrab.NONE) grab = KeyPgGrab.BODY
                    if (grab != KeyPgGrab.NONE) v.gradeStart()
                }
                var last = t0
                var two = false
                var pair: Pair<PointerId, PointerId>? = null
                var from1 = t0
                var from2 = t0
                var held: MaskShape? = null
                while (true) {
                    val ev = awaitPointerEvent()
                    val down2 = ev.changes.filter { it.pressed }
                    if (down2.size >= 2 && v.keyTool == 1 && base != null && cur != null) {
                        // Two fingers move, turn and size the chosen shape together.
                        if (grab == KeyPgGrab.NONE) v.gradeStart()
                        grab = KeyPgGrab.BODY
                        two = true
                        moved = true
                        val a1 = down2[0]
                        val a2 = down2[1]
                        val now = Pair(a1.id, a2.id)
                        if (pair != now) {
                            pair = now
                            from1 = a1.position
                            from2 = a2.position
                            held = cur
                        } else {
                            val was = from2 - from1
                            val is_ = a2.position - a1.position
                            val start = held
                            if (start != null && was.getDistance() > 1f) {
                                val e = pinched(
                                    start, (from1 + from2) / 2f, (a1.position + a2.position) / 2f,
                                    is_.getDistance() / was.getDistance(), atan2(is_.y, is_.x) - atan2(was.y, was.x), b,
                                )
                                cur = e
                                val out = keyedEdit(base, e, usNow)
                                v.setShape(idx) { _ -> out }
                            }
                        }
                        ev.changes.forEach { it.consume() }
                        continue
                    }
                    if (two) {
                        // Once two fingers were used, nothing else happens until all are lifted.
                        ev.changes.forEach { it.consume() }
                        if (down2.isEmpty()) {
                            if (grab != KeyPgGrab.NONE) v.gradeEnd()
                            break
                        }
                        continue
                    }
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) {
                        val dt = android.os.SystemClock.uptimeMillis() - started
                        if (!moved) {
                            val p = ch.position
                            val nx = toNx(p); val ny = toNy(p)
                            when {
                                v.keyTool == 0 && v.keyPickArmed && inside -> v.pickKey(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
                                v.keyTool == 2 && inside && v.matteReady && v.matteProgress == null -> v.matteTap(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f), v.keyTapAdd)
                                v.keyTool == 1 && grab == KeyPgGrab.CORNER && dt > 500 && base != null && (cur?.corners ?: 0) > 3 -> {
                                    v.gradeStart()
                                    v.setShape(idx) { s -> s.withoutCorner(corner, aspectNow) }
                                    v.gradeEnd()
                                }
                                v.keyTool == 1 && (grab == KeyPgGrab.NONE || grab == KeyPgGrab.BODY) && v.keyAddPoints && inside && base != null && base.kind == MaskShape.PATH && base.corners < MaskShape.MAX_POINTS -> {
                                    // A tap on the outline puts a corner there; away from it (before any keys) the outline is drawn on.
                                    val s0 = cur
                                    var edge = -1; var near = Float.MAX_VALUE; var along = 0.5f
                                    if (s0 != null && s0.corners >= 3) for (j in 0 until s0.corners) {
                                        val k2 = (j + 1) % s0.corners
                                        val from = Offset(b[0] + s0.points[j * 2] * bw, b[1] + s0.points[j * 2 + 1] * bh)
                                        val d = Offset(b[0] + s0.points[k2 * 2] * bw, b[1] + s0.points[k2 * 2 + 1] * bh) - from
                                        val len2 = d.x * d.x + d.y * d.y
                                        val t = if (len2 > 1e-3f) (((p.x - from.x) * d.x + (p.y - from.y) * d.y) / len2).coerceIn(0f, 1f) else 0f
                                        val dist = (from + d * t - p).getDistance()
                                        if (dist < near) { near = dist; edge = j; along = t }
                                    }
                                    val onLine = edge >= 0 && near < reach
                                    if (onLine || base.keys.isEmpty()) {
                                        if (grab == KeyPgGrab.NONE) v.gradeStart()
                                        v.setShape(idx) { s ->
                                            if (onLine) s.withCorner(edge, along, aspectNow)
                                            else s.copy(points = s.points + listOf(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f)))
                                        }
                                        if (grab == KeyPgGrab.NONE) v.gradeEnd()
                                    }
                                }
                            }
                        }
                        if (grab != KeyPgGrab.NONE) v.gradeEnd()
                        break
                    }
                    val delta = ch.position - last
                    if (!moved && (ch.position - t0).getDistance() > 8f * dpx) moved = true
                    if (moved && grab != KeyPgGrab.NONE && base != null && cur != null) {
                        ch.consume()
                        last = ch.position
                        var e: MaskShape = cur
                        val keyed = base.keys.isNotEmpty()
                        val p = ch.position
                        when (grab) {
                            KeyPgGrab.BODY -> {
                                e = if (e.kind == MaskShape.PATH) e.copy(points = e.points.mapIndexed { j, q -> if (j % 2 == 0) q + delta.x / bw else q + delta.y / bh })
                                else e.copy(cx = e.cx + delta.x / bw, cy = e.cy + delta.y / bh)
                            }
                            KeyPgGrab.CORNER -> if (corner >= 0 && corner < e.corners) {
                                e = e.copy(points = e.points.mapIndexed { j, q -> if (j == corner * 2) toNx(p).coerceIn(0f, 1f) else if (j == corner * 2 + 1) toNy(p).coerceIn(0f, 1f) else q })
                            }
                            KeyPgGrab.RIGHT, KeyPgGrab.DOWN -> {
                                val th = (e.angle * PI / 180.0).toFloat()
                                val d = p - Offset(b[0] + e.cx * bw, b[1] + e.cy * bh)
                                val u = (d.x * cos(th) + d.y * sin(th)) / bh
                                val w2 = (-d.x * sin(th) + d.y * cos(th)) / bh
                                if (keyed) {
                                    val sc = if (grab == KeyPgGrab.RIGHT) u / max(base.rx, 1e-3f) else w2 / max(base.ry, 1e-3f)
                                    val f = sc.coerceIn(0.05f, 8f)
                                    e = e.copy(rx = base.rx * f, ry = base.ry * f)
                                } else e = if (grab == KeyPgGrab.RIGHT) e.copy(rx = max(0.02f, u)) else e.copy(ry = max(0.02f, w2))
                            }
                            KeyPgGrab.TURN -> {
                                val d = p - Offset(b[0] + e.cx * bw, b[1] + e.cy * bh)
                                e = e.copy(angle = (atan2(d.x, -d.y) * 180.0 / PI).toFloat())
                            }
                            KeyPgGrab.NONE -> {}
                        }
                        cur = e
                        val out = keyedEdit(base, e, usNow)
                        v.setShape(idx) { _ -> out }
                    }
                }
            }
        }) {
            val bx = box[0]; val by = box[1]; val bw = box[2]; val bh = box[3]
            fun pt(nx: Float, ny: Float) = Offset(bx + nx * bw, by + ny * bh)
            if (tool == 1) {
                shown.forEachIndexed { i, s ->
                    val on = i == sel
                    val ink = if (on) KeyPgGold else Color.White.copy(alpha = .55f)
                    val line = Stroke(width = (if (on) 2f else 1.4f) * dpx)
                    if (s.kind == MaskShape.PATH) {
                        if (s.corners >= 2) {
                            val path = Path()
                            for (j in 0 until s.corners) { val q = pt(s.points[j * 2], s.points[j * 2 + 1]); if (j == 0) path.moveTo(q.x, q.y) else path.lineTo(q.x, q.y) }
                            if (s.corners >= 3) path.close()
                            drawPath(path, ink, style = line)
                        }
                        if (on) for (j in 0 until s.corners) {
                            val q = pt(s.points[j * 2], s.points[j * 2 + 1])
                            drawCircle(Color.Black.copy(alpha = .5f), 8f * dpx, q)
                            drawCircle(KeyPgGold, 6f * dpx, q)
                        }
                    } else {
                        val c0 = pt(s.cx, s.cy)
                        val rxp = s.rx * bh; val ryp = s.ry * bh
                        rotate(s.angle, c0) {
                            if (s.kind == MaskShape.ELLIPSE) drawOval(ink, androidx.compose.ui.geometry.Offset(c0.x - rxp, c0.y - ryp), androidx.compose.ui.geometry.Size(rxp * 2, ryp * 2), style = line)
                            else drawRoundRect(ink, androidx.compose.ui.geometry.Offset(c0.x - rxp, c0.y - ryp), androidx.compose.ui.geometry.Size(rxp * 2, ryp * 2),
                                androidx.compose.ui.geometry.CornerRadius(s.round * min(rxp, ryp)), style = line)
                            if (on) {
                                drawLine(ink.copy(alpha = .6f), Offset(c0.x, c0.y - ryp), Offset(c0.x, c0.y - ryp - 34f * dpx), strokeWidth = 1.4f * dpx)
                                for (h in listOf(Offset(c0.x + rxp, c0.y), Offset(c0.x, c0.y + ryp), Offset(c0.x, c0.y - ryp - 34f * dpx))) {
                                    drawCircle(Color.Black.copy(alpha = .5f), 9f * dpx, h)
                                    drawCircle(KeyPgGold, 7f * dpx, h)
                                }
                            }
                        }
                    }
                }
            }
            if (tool == 2) {
                for (s in fx.magic.seeds) if (abs(s.us - us) < 80_000L) {
                    val q = pt(s.x, s.y)
                    drawCircle(Color.Black.copy(alpha = .5f), 12f * dpx, q)
                    drawCircle(if (s.add) KeyPgGood else KeyPgBad, 9f * dpx, q)
                }
            }
        }
        val hint = when {
            tool == 0 && vm.keyPickArmed -> "Tap the screen colour"
            tool == 2 && vm.matteReady && vm.matteProgress == null -> if (vm.keyTapAdd) "Tap a person to keep" else "Tap a person to take out"
            tool == 1 && fx.shapes.getOrNull(sel)?.kind == MaskShape.PATH && vm.keyAddPoints -> "Tap to add a corner"
            tool == 1 && fx.shapes.isNotEmpty() -> "Drag to move · two fingers turn and resize"
            else -> null
        }
        if (hint != null) Text(hint, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000)).padding(horizontal = 10.dp, vertical = 5.dp))
    }
}
