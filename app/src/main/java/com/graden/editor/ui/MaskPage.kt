package com.graden.editor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.EditorViewModel
import com.graden.editor.Mask
import com.graden.editor.MaskRaster
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Masks on a page of their own. The picture is shown with what the masks hide dimmed. Add a rectangle, an ellipse or
 * a free shape; drag it, resize it by its handles, turn it by the round handle above it. A free shape: tap the
 * picture to place its points, then drag them, or tap a side to add one. Each mask has its own feather (soft edge),
 * growing or shrinking, strength and way of combining with the others (add, subtract, intersect), and can be inverted.
 */
@Composable
fun MaskPage(vm: EditorViewModel) {
    val session = vm.maskSession ?: return
    val a = session.asset
    BackHandler { vm.closeMask() }
    val aspect = a.width.toFloat() / a.height.coerceAtLeast(1)
    val side = sidewaysPhone()
    var matteView by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf(false) }
    val masks = vm.maskDraft
    val sel = vm.maskSel
    val m = masks.getOrNull(sel)

    // The masks as the export will draw them, small enough to redraw while a finger drags.
    val overlay: ImageBitmap = remember(masks, aspect, matteView) {
        val (mw, mh) = MaskRaster.size(aspect, 480)
        val cov = runCatching { MaskRaster.render(masks, mw, mh) }.getOrNull()
        val shown = if (matteView) MaskRaster.matte(cov, mw, mh) else MaskRaster.dimming(cov, mw, mh)
        cov?.recycle()
        shown.asImageBitmap()
    }

    Column(
        Modifier.fillMaxSize().background(Color.Black).clickable(remember { MutableInteractionSource() }, null) {}.systemBarsPadding()
    ) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            BarKey(Lucide.X, "Cancel") { vm.closeMask() }
            Text("Mask", color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 12.dp))
            DoneKey { vm.applyMask() }
        }

        PictureAndControls(side, Modifier.fillMaxWidth().weight(1f)) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(if (side) 14.dp else 20.dp), contentAlignment = Alignment.Center) {
                val boxW = min(maxWidth.value, maxHeight.value * aspect)
                val boxH = boxW / aspect
                Box(Modifier.size(boxW.dp, boxH.dp)) {
                    val frame = vm.maskFrame
                    if (frame != null) Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    else Box(Modifier.fillMaxSize().background(Color(0xFF15161B)), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(26.dp), color = Palette.Accent, strokeWidth = 2.dp)
                    }
                    Image(overlay, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    MaskCanvas(vm, Modifier.fillMaxSize())
                    // The point just touched can be taken away right where it is.
                    val pm = m
                    val pi = vm.maskPoint
                    if (pm != null && pm.kind == Mask.PATH && pi in 0 until pm.pts.size / 2 && pm.pts.size > 6) {
                        val px = pm.pts[pi * 2] * boxW
                        val py = pm.pts[pi * 2 + 1] * boxH
                        val chipW = 100f
                        Text(
                            "Delete point", color = Palette.Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
                            modifier = Modifier
                                .offset(
                                    x = (px - chipW / 2f).coerceIn(0f, max(0f, boxW - chipW)).dp,
                                    y = (if (py > 60f) py - 54f else py + 24f).coerceIn(0f, max(0f, boxH - 32f)).dp,
                                )
                                .clip(RoundedCornerShape(14.dp)).background(Color(0xE61C1D22)).border(1.dp, Palette.Danger, RoundedCornerShape(14.dp))
                                .clickable { vm.maskDropPoint() }.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            Column(
                Modifier.fillMaxWidth().background(Color(0xFF17181D))
                    .then(if (side) Modifier.fillMaxHeight() else Modifier.heightIn(max = 330.dp))
                    .verticalScroll(rememberScrollState()).padding(vertical = 10.dp)
            ) {
                // Add a shape
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AddTile("Rectangle", { ShapeGlyph(Mask.RECT) }) { vm.maskAdd(Mask.RECT) }
                    AddTile("Ellipse", { ShapeGlyph(Mask.ELLIPSE) }) { vm.maskAdd(Mask.ELLIPSE) }
                    AddTile("Split", { Icon(Lucide.Scissors, null, tint = Palette.Text, modifier = Modifier.size(18.dp)) }) { addLibShape(vm, com.graden.editor.ShapeLib.splits.first(), aspect) }
                    AddTile("Free shape", { Icon(Lucide.Pencil, null, tint = Palette.Text, modifier = Modifier.size(18.dp)) }) { vm.maskAdd(Mask.PATH) }
                    AddTile(if (library) "Hide shapes" else "More shapes", { Icon(Lucide.Plus, null, tint = Palette.Text, modifier = Modifier.size(18.dp)) }) { library = !library }
                }
                if (library) ShapeLibraryPanel(onPick = { e -> addLibShape(vm, e, aspect); library = false }, modifier = Modifier.padding(horizontal = 14.dp))
                if (masks.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((i, k) in masks.withIndex()) {
                            val on = i == sel
                            Text(
                                "${i + 1}  ${k.label}" + if (!k.on) " (off)" else "",
                                color = if (on) Palette.Accent else Palette.Text, fontSize = 12.sp, maxLines = 1,
                                modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) Color(0x33F0872B) else Color(0xFF2C2D34))
                                    .then(if (on) Modifier.border(1.dp, Palette.Accent, RoundedCornerShape(16.dp)) else Modifier)
                                    .clickable { vm.selectMask(i) }.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
                if (masks.isEmpty()) {
                    Text("Add a shape, then drag it over the picture. What it covers stays; the rest is hidden.", color = Palette.TextDim, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
                }
                if (vm.maskPen) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Tap the picture to place points. Tap the first point to close.", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text("Finish", color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.maskEndPen() }.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                }
                if (m != null) {
                    if (!vm.maskPen) Text("Drag to move. Two fingers turn and resize.", color = Palette.TextDim, fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
                    Spacer(Modifier.height(8.dp))
                    // How it joins the masks before it
                    Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((i, name) in Mask.MODE_NAMES.withIndex()) Seg(name, m.mode == i, Modifier.weight(1f)) { vm.maskEdit(sel) { it.copy(mode = i) } }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Seg("Invert", m.invert, Modifier.weight(1f)) { vm.maskEdit(sel) { it.copy(invert = !it.invert) } }
                        Seg(if (m.on) "Hide" else "Show", !m.on, Modifier.weight(1f)) { vm.maskEdit(sel) { it.copy(on = !it.on) } }
                        Seg("Copy", false, Modifier.weight(1f)) { vm.maskDuplicate(sel) }
                        Seg("Delete", false, Modifier.weight(1f), danger = true) { vm.maskDelete(sel) }
                    }
                    Spacer(Modifier.height(4.dp))
                    MaskSlider("Feather", m.feather * 100f, 0f, 100f, 0f) { v -> vm.maskEdit(sel) { it.copy(feather = v / 100f) } }
                    MaskSlider("Expand", m.grow * 100f, -100f, 100f, 0f) { v -> vm.maskEdit(sel) { it.copy(grow = v / 100f) } }
                    MaskSlider("Opacity", m.opacity * 100f, 0f, 100f, 100f) { v -> vm.maskEdit(sel) { it.copy(opacity = v / 100f) } }
                    if (m.kind == Mask.RECT) MaskSlider("Corners", m.corner * 100f, 0f, 100f, 0f) { v -> vm.maskEdit(sel) { it.copy(corner = v / 100f) } }
                    if (m.kind == Mask.PATH) {
                        if (!vm.maskPen) Text("Tap a point to move or delete it. Tap a side to add a point.", color = Palette.TextDim, fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Seg(if (m.smooth) "Smooth curve" else "Straight sides", m.smooth, Modifier.weight(1f)) { vm.maskEdit(sel) { it.copy(smooth = !it.smooth) } }
                            if (!vm.maskPen) Seg("Add points", false, Modifier.weight(1f)) { vm.maskStartPen() }
                            if (m.pts.size > 6) Seg("Delete point", false, Modifier.weight(1f)) { vm.maskDropPoint() }
                        }
                    }
                }
                if (masks.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Seg("Show as black and white", matteView, Modifier.weight(1f)) { matteView = !matteView }
                        Seg("Remove all", false, Modifier.weight(1f), danger = true) { vm.maskClear() }
                    }
                }
            }
        }
    }
}

@Composable
private fun MaskSlider(label: String, value: Float, min: Float, max: Float, neutral: Float, onChange: (Float) -> Unit) {
    ProSliderRaw(
        label, value, min, max, neutral, "%.0f",
        onStart = {}, onChange = onChange, onEnd = {}, onReset = { onChange(neutral) }, onType = null,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
    )
}

@Composable
private fun Seg(label: String, on: Boolean, modifier: Modifier, danger: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.raised(shape).then(if (on) Modifier.background(Color(0x33F0872B)).border(1.dp, Palette.Accent, shape) else Modifier)
            .clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (on) Palette.Accent else if (danger) Palette.Danger else Palette.Text, fontSize = 12.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun AddTile(label: String, glyph: @Composable () -> Unit, onClick: () -> Unit) {
    Column(
        Modifier.width(76.dp).raised(RoundedCornerShape(13.dp)).clickable(onClick = onClick).padding(vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { glyph() }
        Text(label, color = Palette.Text, fontSize = 10.sp, maxLines = 1, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun ShapeGlyph(kind: Int) {
    if (kind == Mask.ELLIPSE) Box(Modifier.size(22.dp, 16.dp).border(1.5.dp, Palette.Text, CircleShape))
    else Box(Modifier.size(20.dp, 15.dp).border(1.5.dp, Palette.Text, RoundedCornerShape(2.dp)))
}

// ---- the picture's overlay and its touches -------------------------------------------------------------------------

private fun turn(x: Float, y: Float, deg: Float): Offset {
    val r = Math.toRadians(deg.toDouble())
    val c = cos(r).toFloat()
    val s = sin(r).toFloat()
    return Offset(x * c - y * s, x * s + y * c)
}

/** A point of [m]'s own frame (its centre the origin, turned with it, in pixels) as a point of the picture. */
private fun worldOf(m: Mask, lx: Float, ly: Float, w: Float, h: Float): Offset {
    val r = turn(lx, ly, m.rot)
    return Offset(m.cx * w + r.x, m.cy * h + r.y)
}

private fun localOf(m: Mask, p: Offset, w: Float, h: Float): Offset = turn(p.x - m.cx * w, p.y - m.cy * h, -m.rot)

private fun inside(m: Mask, p: Offset, w: Float, h: Float): Boolean {
    if (m.kind == Mask.PATH) {
        val n = m.pts.size / 2
        if (n < 3) return false
        var c = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = m.pts[i * 2] * w
            val yi = m.pts[i * 2 + 1] * h
            val xj = m.pts[j * 2] * w
            val yj = m.pts[j * 2 + 1] * h
            if ((yi > p.y) != (yj > p.y) && p.x < (xj - xi) * (p.y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }
    val l = localOf(m, p, w, h)
    val ex = max(m.hw * w, 1f)
    val ey = max(m.hh * h, 1f)
    return if (m.kind == Mask.ELLIPSE) (l.x / ex) * (l.x / ex) + (l.y / ey) * (l.y / ey) <= 1f else abs(l.x) <= ex && abs(l.y) <= ey
}

/** [m0] resized by pulling handle ([sx], [sy]) (each -1, 0 or 1) to [pos]; the opposite side stays where it is. */
private fun resized(m0: Mask, sx: Int, sy: Int, pos: Offset, w: Float, h: Float, minSide: Float): Mask {
    val l = localOf(m0, pos, w, h)
    val ex = m0.hw * w
    val ey = m0.hh * h
    var cxl = 0f
    var cyl = 0f
    var hxn = ex
    var hyn = ey
    if (sx != 0) {
        val o = -sx * ex
        val edge = o + sx * max(sx * (l.x - o), 2f * minSide)
        cxl = (edge + o) / 2f
        hxn = abs(edge - o) / 2f
    }
    if (sy != 0) {
        val o = -sy * ey
        val edge = o + sy * max(sy * (l.y - o), 2f * minSide)
        cyl = (edge + o) / 2f
        hyn = abs(edge - o) / 2f
    }
    val c = worldOf(m0, cxl, cyl, w, h)
    return m0.copy(cx = c.x / w, cy = c.y / h, hw = hxn / w, hh = hyn / h)
}

private fun turned(m0: Mask, pos: Offset, w: Float, h: Float): Mask {
    var deg = Math.toDegrees(atan2((pos.y - m0.cy * h).toDouble(), (pos.x - m0.cx * w).toDouble())).toFloat() + 90f
    while (deg > 180f) deg -= 360f
    while (deg <= -180f) deg += 360f
    // A little pull toward the straight and diagonal turns.
    val snap = (deg / 45f).roundToInt() * 45f
    if (abs(deg - snap) < 3f) deg = snap
    return m0.copy(rot = deg)
}

/** [m] as two fingers leave it: what was midway between them at [from] is now at [to], turned and sized. */
private fun pinched(m: Mask, from: Offset, to: Offset, zoom: Float, turnRad: Float, w: Float, h: Float): Mask {
    val c = cos(turnRad)
    val s = sin(turnRad)
    fun moved(nx: Float, ny: Float): Offset {
        val dx = (nx * w - from.x) * zoom
        val dy = (ny * h - from.y) * zoom
        return Offset((to.x + dx * c - dy * s) / w, (to.y + dx * s + dy * c) / h)
    }
    if (m.kind == Mask.PATH) {
        val out = ArrayList<Float>(m.pts.size)
        for (j in 0 until m.pts.size / 2) {
            val q = moved(m.pts[j * 2], m.pts[j * 2 + 1])
            out += q.x
            out += q.y
        }
        return m.copy(pts = out)
    }
    val q = moved(m.cx, m.cy)
    var deg = m.rot + Math.toDegrees(turnRad.toDouble()).toFloat()
    while (deg > 180f) deg -= 360f
    while (deg <= -180f) deg += 360f
    return m.copy(cx = q.x, cy = q.y, hw = (m.hw * zoom).coerceIn(0.01f, 6f), hh = (m.hh * zoom).coerceIn(0.01f, 6f), rot = deg)
}

@Composable
private fun MaskCanvas(vm: EditorViewModel, modifier: Modifier) {
    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                val reach = 24.dp.toPx()
                val slop = 8.dp.toPx()
                val p0 = down.position
                val list = vm.maskDraft
                var idx = vm.maskSel
                val sel = list.getOrNull(idx)
                // What was taken hold of: 0 nothing, 1 the whole shape, 2 a size handle, 3 the turn handle,
                // 4 a point of a free shape, 5 the picture itself while points are being placed.
                var hold = 0
                var hx = 0
                var hy = 0
                var pt = -1
                if (vm.maskPen && sel != null && sel.kind == Mask.PATH) {
                    // Placing points, but a point already there is taken hold of rather than a new one put beside it.
                    hold = 5
                    for (i in 0 until sel.pts.size / 2) {
                        if (hold == 5 && hypot(p0.x - sel.pts[i * 2] * w, p0.y - sel.pts[i * 2 + 1] * h) < reach) { hold = 4; pt = i }
                    }
                } else {
                    if (sel != null) {
                        if (sel.kind == Mask.PATH) {
                            for (i in 0 until sel.pts.size / 2) {
                                if (hold == 0 && hypot(p0.x - sel.pts[i * 2] * w, p0.y - sel.pts[i * 2 + 1] * h) < reach) { hold = 4; pt = i }
                            }
                        } else {
                            val ex = sel.hw * w
                            val ey = sel.hh * h
                            val rp = worldOf(sel, 0f, -ey - 30.dp.toPx(), w, h)
                            if (hypot(p0.x - rp.x, p0.y - rp.y) < reach) hold = 3
                            for (sx in -1..1) for (sy in -1..1) {
                                if (hold == 0 && !(sx == 0 && sy == 0)) {
                                    val wp = worldOf(sel, sx * ex, sy * ey, w, h)
                                    if (hypot(p0.x - wp.x, p0.y - wp.y) < reach) { hold = 2; hx = sx; hy = sy }
                                }
                            }
                        }
                    }
                    if (hold == 0) {
                        // Inside a shape: the chosen one first, then the others from the top.
                        val order = (if (sel != null) listOf(idx) else emptyList()) + list.indices.reversed().filter { it != idx }
                        val hit = order.firstOrNull { inside(list[it], p0, w, h) }
                        if (hit != null) {
                            idx = hit
                            vm.selectMask(hit)
                            hold = 1
                        } else if (sel != null) {
                            // A drag that starts anywhere else moves the chosen mask.
                            hold = 1
                        }
                    }
                }
                val m0 = list.getOrNull(idx)
                var moved = false
                var two = false
                var pair: Pair<PointerId, PointerId>? = null
                var from1 = p0
                var from2 = p0
                var held: Mask? = null
                while (true) {
                    val ev = awaitPointerEvent()
                    val downs = ev.changes.filter { it.pressed }
                    if (downs.size >= 2 && !vm.maskPen && idx in vm.maskDraft.indices) {
                        // Two fingers move, turn and size the chosen mask together.
                        two = true
                        moved = true
                        val a1 = downs[0]
                        val a2 = downs[1]
                        val now = Pair(a1.id, a2.id)
                        if (pair != now) {
                            pair = now
                            from1 = a1.position
                            from2 = a2.position
                            held = vm.maskDraft[idx]
                        } else {
                            val was = from2 - from1
                            val is_ = a2.position - a1.position
                            val start = held
                            if (start != null && was.getDistance() > 1f) {
                                val e = pinched(
                                    start, (from1 + from2) / 2f, (a1.position + a2.position) / 2f,
                                    is_.getDistance() / was.getDistance(), atan2(is_.y, is_.x) - atan2(was.y, was.x), w, h,
                                )
                                vm.maskEdit(idx) { e }
                            }
                        }
                        ev.changes.forEach { it.consume() }
                        continue
                    }
                    if (two) {
                        ev.changes.forEach { it.consume() }
                        if (downs.isEmpty()) break
                        continue
                    }
                    val ch = ev.changes.firstOrNull() ?: break
                    if (!ch.pressed) break
                    val pos = ch.position
                    if (!moved && hypot(pos.x - p0.x, pos.y - p0.y) > slop) moved = true
                    if (hold == 0 || hold == 5 || m0 == null) continue
                    ch.consume()
                    val dx = pos.x - p0.x
                    val dy = pos.y - p0.y
                    when (hold) {
                        1 -> vm.maskEdit(idx) {
                            if (m0.kind == Mask.PATH) m0.copy(pts = m0.pts.mapIndexed { i, v -> if (i % 2 == 0) v + dx / w else v + dy / h })
                            else m0.copy(cx = m0.cx + dx / w, cy = m0.cy + dy / h)
                        }
                        2 -> vm.maskEdit(idx) { resized(m0, hx, hy, pos, w, h, 10.dp.toPx()) }
                        3 -> vm.maskEdit(idx) { turned(m0, pos, w, h) }
                        4 -> vm.maskEdit(idx) {
                            m0.copy(pts = m0.pts.mapIndexed { i, v ->
                                if (i == pt * 2) (pos.x / w).coerceIn(-0.05f, 1.05f) else if (i == pt * 2 + 1) (pos.y / h).coerceIn(-0.05f, 1.05f) else v
                            })
                        }
                    }
                    if (hold == 4) vm.maskPoint = pt
                }
                if (!moved) {
                    val nx = p0.x / w
                    val ny = p0.y / h
                    if (hold == 5 && sel != null) {
                        val n = sel.pts.size / 2
                        if (n >= 3 && hypot(p0.x - sel.pts[0] * w, p0.y - sel.pts[1] * h) < reach) vm.maskEndPen()
                        else vm.maskEdit(idx) { it.copy(pts = it.pts + listOf(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))) }
                    } else if (hold == 4) {
                        vm.maskPoint = pt
                        // While placing points, a tap on the first one closes the shape.
                        if (vm.maskPen && pt == 0 && sel != null && sel.pts.size >= 6) vm.maskEndPen()
                    } else if (sel != null && sel.kind == Mask.PATH && (hold == 0 || hold == 1)) {
                        // A tap on a side of the shape puts a new point there.
                        val n = sel.pts.size / 2
                        var best = -1
                        var bestD = reach
                        var bx = 0f
                        var by = 0f
                        for (i in 0 until n) {
                            val ax = sel.pts[i * 2] * w
                            val ay = sel.pts[i * 2 + 1] * h
                            val cx = sel.pts[((i + 1) % n) * 2] * w
                            val cy = sel.pts[((i + 1) % n) * 2 + 1] * h
                            val len2 = (cx - ax) * (cx - ax) + (cy - ay) * (cy - ay)
                            if (len2 < 1f) continue
                            val t = (((p0.x - ax) * (cx - ax) + (p0.y - ay) * (cy - ay)) / len2).coerceIn(0f, 1f)
                            val qx = ax + (cx - ax) * t
                            val qy = ay + (cy - ay) * t
                            val d = hypot(p0.x - qx, p0.y - qy)
                            if (d < bestD) { bestD = d; best = i; bx = qx / w; by = qy / h }
                        }
                        if (best >= 0 && n >= 3) {
                            vm.maskEdit(idx) {
                                val at = (best + 1) * 2
                                it.copy(pts = it.pts.subList(0, at) + listOf(bx, by) + it.pts.subList(at, it.pts.size))
                            }
                            vm.maskPoint = best + 1
                        }
                    } else if (hold == 0) {
                        vm.selectMask(-1)
                    }
                }
            }
        }
    ) {
        val w = size.width
        val h = size.height
        val list = vm.maskDraft
        val chosen = vm.maskSel
        val dp = 1.dp.toPx()
        for ((i, k) in list.withIndex()) {
            val line = if (i == chosen) Color.White else Color(0xCCF0872B)
            val width = (if (i == chosen) 1.6f else 1f) * dp
            if (k.kind == Mask.PATH && k.pts.size < 6) {
                // A free shape still being drawn: its points joined as far as they go.
                for (j in 1 until k.pts.size / 2) {
                    drawLine(line, Offset(k.pts[(j - 1) * 2] * w, k.pts[(j - 1) * 2 + 1] * h), Offset(k.pts[j * 2] * w, k.pts[j * 2 + 1] * h), width)
                }
            } else {
                val path = MaskRaster.outline(k, w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1)).asComposePath()
                drawPath(path, line, style = Stroke(width))
            }
        }
        val m = list.getOrNull(chosen) ?: return@Canvas
        val dark = Color(0xCC000000)
        if (m.kind == Mask.PATH) {
            for (j in 0 until m.pts.size / 2) {
                val c = Offset(m.pts[j * 2] * w, m.pts[j * 2 + 1] * h)
                val picked = j == vm.maskPoint
                drawCircle(dark, (if (picked) 11 else 8).dp.toPx(), c)
                drawCircle(if (picked) Color(0xFFF0872B) else Color.White, (if (picked) 8.5f else 6f).dp.toPx(), c)
            }
        } else {
            val ex = m.hw * w
            val ey = m.hh * h
            for (sx in -1..1) for (sy in -1..1) {
                if (sx == 0 && sy == 0) continue
                val c = worldOf(m, sx * ex, sy * ey, w, h)
                val r = if (sx != 0 && sy != 0) 6.dp.toPx() else 4.5.dp.toPx()
                drawCircle(dark, r + 2.dp.toPx(), c)
                drawCircle(Color.White, r, c)
            }
            val top = worldOf(m, 0f, -ey, w, h)
            val knob = worldOf(m, 0f, -ey - 30.dp.toPx(), w, h)
            drawLine(Color.White, top, knob, 1.4f * dp)
            drawCircle(dark, 9.dp.toPx(), knob)
            drawCircle(Color(0xFFF0872B), 7.dp.toPx(), knob)
        }
    }
}

// ---- ready-made shapes -----------------------------------------------------------------------------------------------

/** Puts a library shape in the picture, as a free shape: its points can be moved, added, taken away. */
private fun addLibShape(vm: EditorViewModel, e: com.graden.editor.ShapeLib.Entry, aspect: Float) {
    val before = vm.maskDraft.size
    vm.maskAdd(Mask.PATH)
    // Nothing was added (too many masks): the chosen mask must not be changed instead.
    if (vm.maskDraft.size == before) return
    vm.maskEdit(vm.maskSel) { it.copy(pts = e.points(aspect), name = e.name) }
    vm.maskEndPen()
}
