package com.graden.editor.ui

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Camera3
import com.graden.editor.EditorViewModel
import com.graden.editor.P3
import com.graden.editor.Scene3D
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// What the scene view shows and where it looks from outlives the panel, so the view the person set up stays.
private var sceneOn by mutableStateOf(true)
private var sceneBig by mutableStateOf(false)
private var gizmoMode by mutableStateOf(1) // 0 off, 1 move, 2 rotate
private var editCamera by mutableStateOf(false)
private var vYaw by mutableStateOf(-32f)
private var vPitch by mutableStateOf(20f)
private var vDist by mutableStateOf(1f)
private var vTx by mutableStateOf(0f)
private var vTy by mutableStateOf(0f)
private var vTz by mutableStateOf(1500f)

private fun resetSceneView() {
    vYaw = -32f; vPitch = 20f; vDist = 1f; vTx = 0f; vTy = 0f; vTz = 1500f
}

/**
 * 3D: makes the selected text or picture a 3D layer (place, depth and tilt), and moves the one camera that looks at all
 * the 3D layers. A slider moved on the camera sets a keyframe at the playhead; the move between keyframes is smooth.
 * The scene view above shows the layers and the camera from outside, to look around in and to move them with.
 */
@Composable
internal fun ColumnScope.Cam3Dock(vm: EditorViewModel) {
    val clip = vm.cam3Clip()
    val p3 = clip?.p3
    val cam = vm.meta.cam
    val now = cam.at(vm.playheadUs)
    DockHeader(
        "3D camera", if (clip?.isCaption == false) "A clip's tilt is approximate here; the export is exact" else null,
        onCancel = { vm.closeCam3(false) }, onDone = { vm.closeCam3(true) },
    )
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 14.dp)) {
        CamHead("SCENE VIEW")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CamChip(if (sceneOn) "Scene view: on" else "Scene view: off", on = sceneOn) { sceneOn = !sceneOn }
            if (sceneOn) {
                CamChip(if (sceneBig) "Smaller" else "Bigger") { sceneBig = !sceneBig }
                CamChip("Reset view") { resetSceneView() }
            }
        }
        if (sceneOn) {
            SceneViewport(vm)
            Choice(listOf("No handles", "Move", "Turn"), gizmoMode, Modifier.padding(horizontal = 18.dp, vertical = 2.dp)) { gizmoMode = it }
            Choice(listOf("Move the layer", "Move the camera"), if (editCamera) 1 else 0, Modifier.padding(horizontal = 18.dp, vertical = 2.dp)) { editCamera = it == 1 }
            CamNote("Drag empty space to look around, pinch to zoom, two fingers to slide. Drag an arrow to move, or a ring to turn.")
        }

        CamHead("THIS LAYER")
        if (clip == null) CamNote("Pick a text or a clip on the timeline first, then open 3D.")
        else {
            Choice(listOf("Flat", "3D layer"), if (p3 == null) 0 else 1, Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) { vm.setP3(if (it == 0) null else P3()) }
            if (p3 != null) {
                CamRow("Left / right", p3.x, -1.5f..1.5f, "", 2) { vm.setP3(p3.copy(x = it)) }
                CamRow("Up / down", p3.y, -1.5f..1.5f, "", 2) { vm.setP3(p3.copy(y = it)) }
                CamRow("Depth", p3.depth, -0.8f..4f, "", 2) { vm.setP3(p3.copy(depth = it)) }
                CamRow("Tilt X", p3.rx, -90f..90f, "°", 0) { vm.setP3(p3.copy(rx = it)) }
                CamRow("Turn Y", p3.ry, -90f..90f, "°", 0) { vm.setP3(p3.copy(ry = it)) }
                CamRow("Roll", p3.rz, -180f..180f, "°", 0) { vm.setP3(p3.copy(rz = it)) }
                CamNote("Depth: bigger is farther away. Flat layers stay as they are; only 3D layers follow the camera.")
            }
        }

        CamHead("CAMERA")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (name in Camera3.PRESETS) CamChip(name) { vm.camPreset(name) }
        }
        CamRow("Left / right", now.x, -1f..1f, "", 2) { v -> vm.camSet { it.copy(x = v) } }
        CamRow("Up / down", now.y, -1f..1f, "", 2) { v -> vm.camSet { it.copy(y = v) } }
        CamRow("Forward", now.z, -1f..3f, "", 2) { v -> vm.camSet { it.copy(z = v) } }
        CamRow("Turn", now.yaw, -60f..60f, "°", 0) { v -> vm.camSet { it.copy(yaw = v) } }
        CamRow("Tilt", now.pitch, -60f..60f, "°", 0) { v -> vm.camSet { it.copy(pitch = v) } }
        CamRow("Roll", now.roll, -180f..180f, "°", 0) { v -> vm.camSet { it.copy(roll = v) } }
        CamRow("Zoom", now.zoom, 0.5f..3f, "×", 2) { v -> vm.camSet { it.copy(zoom = v) } }
        CamNote("Moving a slider or a handle sets a keyframe at the playhead. Move the playhead and move it again to animate. Forward past a layer's depth takes the camera through it.")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cam.hasKeyAt(vm.playheadUs)) CamChip("Delete key here") { vm.camDeleteKey() }
            if (!cam.isEmpty) CamChip("Clear camera") { vm.camClear() }
            for (k in cam.keys) CamChip("◆ " + String.format(java.util.Locale.US, "%.1fs", k.us / 1e6f), on = kotlin.math.abs(k.us - vm.playheadUs) <= Camera3.NEAR_US) { vm.seek(k.us) }
        }
    }
}

// ---- the scene view ---------------------------------------------------------------------------------------------

/** Scene units: the canvas is [SCN_H] tall; the camera stands [SCN_F0] in front of it (see [Scene3D.FOCAL_PER_HEIGHT]). */
private const val SCN_H = 1000f
private const val SCN_F0 = 1500f
private const val SCN_VIEW = 5200f

private val AX_RED = Color(0xFFE5484D)
private val AX_GREEN = Color(0xFF3FB950)
private val AX_BLUE = Color(0xFF4C8DFF)

/** The scene seen from outside: the eye at ([ex], [ey], [ez]) looking at the middle, with its right / down / forward directions. */
private class SceneEye(val ex: Float, val ey: Float, val ez: Float, val r: FloatArray, val d: FloatArray, val f: FloatArray, val fv: Float, val w: Float, val h: Float) {
    fun pr(x: Float, y: Float, z: Float, out: FloatArray): Boolean {
        val dx = x - ex; val dy = y - ey; val dz = z - ez
        val cz = dx * f[0] + dy * f[1] + dz * f[2]
        if (cz < 20f) return false
        val cx = dx * r[0] + dy * r[1] + dz * r[2]
        val cy = dx * d[0] + dy * d[1] + dz * d[2]
        out[0] = w / 2f + fv * cx / cz
        out[1] = h / 2f + fv * cy / cz
        return true
    }
}

private fun makeSceneEye(w: Float, h: Float): SceneEye {
    val dist = SCN_VIEW * vDist
    val yaw = vYaw.toDouble() * PI / 180.0
    val pit = vPitch.toDouble() * PI / 180.0
    val sy = sin(yaw).toFloat(); val cy = cos(yaw).toFloat()
    val sp = sin(pit).toFloat(); val cp = cos(pit).toFloat()
    val ex = vTx + dist * sy * cp
    val ey = vTy - dist * sp
    val ez = vTz - dist * cy * cp
    val f = floatArrayOf(-sy * cp, sp, cy * cp)
    var rx = f[2]
    var rz = -f[0]
    val rl = sqrt(rx * rx + rz * rz).coerceAtLeast(1e-4f)
    rx /= rl; rz /= rl
    val r = floatArrayOf(rx, 0f, rz)
    val d = floatArrayOf(f[1] * r[2] - f[2] * r[1], f[2] * r[0] - f[0] * r[2], f[0] * r[1] - f[1] * r[0])
    return SceneEye(ex, ey, ez, r, d, f, h, w, h)
}

/** One handle of the gizmo: where it is on the view, and what dragging it does. */
private class GzHandle(
    val rotate: Boolean,
    val axis: Int,
    val sx: Float,
    val sy: Float,
    /** The way the handle moves on the view when it is used (unit). */
    val dux: Float,
    val duy: Float,
    /** Move: scene units along [ax],[ay],[az] for each pixel dragged along it. Turn: radians for each pixel. */
    val perPx: Float,
    val ax: Float,
    val ay: Float,
    val az: Float,
)

private class SceneHolder {
    var handles: List<GzHandle> = emptyList()
    var view: SceneEye? = null
}

private fun gzRing(axis: Int, r: Float, th: Float): FloatArray {
    val c = cos(th) * r; val s = sin(th) * r
    return when (axis) { 0 -> floatArrayOf(0f, c, s); 1 -> floatArrayOf(c, 0f, s); else -> floatArrayOf(c, s, 0f) }
}

/** How the point [p] (from the middle) moves when its ring turns by a little: the layer's turns and the camera's differ in Y. */
private fun gzTangent(axis: Int, p: FloatArray, camera: Boolean): FloatArray = when (axis) {
    0 -> floatArrayOf(0f, p[2], -p[1])
    1 -> if (camera) floatArrayOf(p[2], 0f, -p[0]) else floatArrayOf(-p[2], 0f, p[0])
    else -> floatArrayOf(-p[1], p[0], 0f)
}

@Composable
private fun SceneViewport(vm: EditorViewModel) {
    val holder = remember { SceneHolder() }
    val density = LocalDensity.current
    val label = remember(density) {
        android.graphics.Paint().apply { isAntiAlias = true; color = 0xDDFFFFFF.toInt(); textSize = with(density) { 11.sp.toPx() } }
    }
    val accent = Palette.Accent
    val hitPx = with(density) { 36.dp.toPx() }
    val headPx = with(density) { 11.dp.toPx() }
    Canvas(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).height(if (sceneBig) 440.dp else 240.dp)
            .clip(RoundedCornerShape(10.dp)).background(Color(0xFF0D0D11))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val hit = holder.handles.minByOrNull { val dx = it.sx - down.position.x; val dy = it.sy - down.position.y; dx * dx + dy * dy }
                        ?.takeIf { val dx = it.sx - down.position.x; val dy = it.sy - down.position.y; dx * dx + dy * dy <= hitPx * hitPx }
                    down.consume()
                    var lastDist = 0f
                    var lastCentre = Offset.Zero
                    do {
                        val ev = awaitPointerEvent()
                        val held = ev.changes.filter { it.pressed }
                        if (held.size >= 2) {
                            val a = held[0].position; val b = held[1].position
                            val dd = (a - b).getDistance()
                            val centre = (a + b) / 2f
                            if (lastDist > 0f && dd > 1f) {
                                vDist = (vDist * lastDist / dd).coerceIn(0.15f, 4f)
                                val v = holder.view
                                if (v != null) {
                                    val k = SCN_VIEW * vDist / v.fv
                                    val m = centre - lastCentre
                                    vTx -= (v.r[0] * m.x + v.d[0] * m.y) * k
                                    vTy -= (v.r[1] * m.x + v.d[1] * m.y) * k
                                    vTz -= (v.r[2] * m.x + v.d[2] * m.y) * k
                                }
                            }
                            lastDist = dd; lastCentre = centre
                        } else if (held.size == 1) {
                            val c = held[0]
                            val delta = c.position - c.previousPosition
                            lastDist = 0f
                            if (hit != null) gzDrag(vm, hit, delta)
                            else {
                                vYaw -= delta.x * 0.4f
                                vPitch = (vPitch + delta.y * 0.4f).coerceIn(-85f, 85f)
                            }
                        }
                        ev.changes.forEach { it.consume() }
                    } while (ev.changes.any { it.pressed })
                }
            },
    ) {
        val w = size.width; val h = size.height
        val aspect = vm.meta.width.toFloat() / vm.meta.height.coerceAtLeast(1)
        val sw = SCN_H * aspect
        val v = makeSceneEye(w, h)
        holder.view = v
        val a = FloatArray(2); val b = FloatArray(2)
        fun seg(x1: Float, y1: Float, z1: Float, x2: Float, y2: Float, z2: Float, c: Color, width: Float) {
            if (v.pr(x1, y1, z1, a) && v.pr(x2, y2, z2, b)) drawLine(c, Offset(a[0], a[1]), Offset(b[0], b[1]), strokeWidth = width)
        }
        val nc = drawContext.canvas.nativeCanvas

        // The floor, a little under the canvas, to read depth by.
        val floor = Color(0x14FFFFFF)
        val fy = SCN_H / 2f + 140f
        for (i in -4..4) seg(i * sw / 2f, fy, -SCN_F0, i * sw / 2f, fy, 6000f, floor, 1f)
        for (i in -2..8) seg(-2f * sw, fy, i * 750f, 2f * sw, fy, i * 750f, floor, 1f)

        // The canvas itself, at depth 0.
        val frame = Color(0x88FFFFFF)
        seg(-sw / 2, -SCN_H / 2, 0f, sw / 2, -SCN_H / 2, 0f, frame, 2f)
        seg(sw / 2, -SCN_H / 2, 0f, sw / 2, SCN_H / 2, 0f, frame, 2f)
        seg(sw / 2, SCN_H / 2, 0f, -sw / 2, SCN_H / 2, 0f, frame, 2f)
        seg(-sw / 2, SCN_H / 2, 0f, -sw / 2, -SCN_H / 2, 0f, frame, 2f)
        if (v.pr(-sw / 2, -SCN_H / 2, 0f, a)) nc.drawText("canvas", a[0] + 4f, a[1] - 4f, label)

        // The 3D layers showing now.
        val us = vm.playheadUs
        val selId = vm.cam3Clip()?.id
        var pivot: FloatArray? = null
        val area = RectF(0f, 0f, sw, SCN_H)
        val wp = FloatArray(12)
        val path = Path()
        for (t in vm.tracks) for (c in t.clips) {
            val p3 = c.p3 ?: continue
            if (us < c.startUs || us >= c.endUs) continue
            val cap = c.caption
            val tx: Float; val ty: Float; val rz: Float
            val l: Float; val r: Float; val tp: Float; val bt: Float
            val name: String
            if (cap != null) {
                val pc = com.graden.editor.CaptionRender.centre(cap, area) ?: continue
                val bx = com.graden.editor.CaptionRender.bounds(cap, area) ?: continue
                tx = pc.x - sw / 2f + p3.x * sw; ty = pc.y - SCN_H / 2f + p3.y * SCN_H; rz = p3.rz
                l = bx.left - pc.x; r = bx.right - pc.x; tp = bx.top - pc.y; bt = bx.bottom - pc.y
                name = cap.text.take(14)
            } else {
                val tf = vm.shownTf(c)
                tx = (tf.x + p3.x) * sw; ty = (tf.y + p3.y) * SCN_H; rz = tf.rot + p3.rz
                l = -sw / 2f * tf.scale; r = sw / 2f * tf.scale; tp = -SCN_H / 2f * tf.scale; bt = SCN_H / 2f * tf.scale
                name = vm.assets[c.assetId]?.name ?: "Clip"
            }
            val us4 = floatArrayOf(l, r, r, l)
            val vs4 = floatArrayOf(tp, tp, bt, bt)
            for (i in 0..3) Scene3D.worldPoint(SCN_H, tx, ty, p3.depth, p3.rx, p3.ry, rz, us4[i], vs4[i], wp, i * 3)
            val selected = c.id == selId
            if (selected) pivot = floatArrayOf(tx, ty, p3.depth * SCN_F0)
            val base = if (cap != null) Color(0xFFFFB454) else Color(0xFF6EA8FF)
            val sp = FloatArray(8)
            var ok = true
            for (i in 0..3) { if (v.pr(wp[i * 3], wp[i * 3 + 1], wp[i * 3 + 2], b)) { sp[i * 2] = b[0]; sp[i * 2 + 1] = b[1] } else ok = false }
            if (!ok) continue
            path.reset()
            path.moveTo(sp[0], sp[1]); path.lineTo(sp[2], sp[3]); path.lineTo(sp[4], sp[5]); path.lineTo(sp[6], sp[7]); path.close()
            drawPath(path, base.copy(alpha = if (selected) 0.30f else 0.16f))
            val edge = if (selected) base else base.copy(alpha = 0.65f)
            val ew = if (selected) 3.5f else 2f
            for (i in 0..3) { val j = (i + 1) % 4; drawLine(edge, Offset(sp[i * 2], sp[i * 2 + 1]), Offset(sp[j * 2], sp[j * 2 + 1]), strokeWidth = ew) }
            nc.drawText(name, sp[0] + 4f, sp[1] + label.textSize + 2f, label)
        }

        // The camera: its frustum out to a little past the canvas, its up side marked, and its path through the keys.
        val cam = vm.meta.cam.at(us)
        val camPos = floatArrayOf(cam.x * sw, cam.y * SCN_H, (-1f + cam.z) * SCN_F0)
        val crm = Scene3D.camRot(cam.yaw, cam.pitch, cam.roll)
        val fl = SCN_F0 * cam.zoom.coerceIn(0.1f, 10f)
        val dF = SCN_F0 * 0.9f
        fun camPt(sx: Float, sy: Float, out: FloatArray) {
            val lx = (sx * sw / 2f * dF / fl).toDouble(); val ly = (sy * SCN_H / 2f * dF / fl).toDouble(); val lz = dF.toDouble()
            out[0] = (camPos[0] + crm[0] * lx + crm[1] * ly + crm[2] * lz).toFloat()
            out[1] = (camPos[1] + crm[3] * lx + crm[4] * ly + crm[5] * lz).toFloat()
            out[2] = (camPos[2] + crm[6] * lx + crm[7] * ly + crm[8] * lz).toFloat()
        }
        val corners = Array(4) { FloatArray(3) }
        camPt(-1f, -1f, corners[0]); camPt(1f, -1f, corners[1]); camPt(1f, 1f, corners[2]); camPt(-1f, 1f, corners[3])
        val camCol = accent
        for (i in 0..3) {
            val j = (i + 1) % 4
            seg(camPos[0], camPos[1], camPos[2], corners[i][0], corners[i][1], corners[i][2], camCol.copy(alpha = 0.75f), 1.5f)
            seg(corners[i][0], corners[i][1], corners[i][2], corners[j][0], corners[j][1], corners[j][2], camCol, 2.5f)
        }
        val up = Array(3) { FloatArray(3) }
        camPt(-0.25f, -1f, up[0]); camPt(0.25f, -1f, up[1]); camPt(0f, -1.3f, up[2])
        seg(up[0][0], up[0][1], up[0][2], up[2][0], up[2][1], up[2][2], camCol, 2.5f)
        seg(up[1][0], up[1][1], up[1][2], up[2][0], up[2][1], up[2][2], camCol, 2.5f)
        if (v.pr(camPos[0], camPos[1], camPos[2], a)) {
            drawCircle(camCol, 6f, Offset(a[0], a[1]))
            nc.drawText("Camera", a[0] + 9f, a[1] + 4f, label)
        }
        val keys = vm.meta.cam.keys
        if (keys.size >= 2) {
            var px = 0f; var py = 0f; var pz = 0f
            val first = keys.first().us; val last = keys.last().us
            for (k in 0..40) {
                val ck = vm.meta.cam.at(first + (last - first) * k / 40L)
                val x = ck.x * sw; val y = ck.y * SCN_H; val z = (-1f + ck.z) * SCN_F0
                if (k > 0) seg(px, py, pz, x, y, z, camCol.copy(alpha = 0.5f), 2f)
                px = x; py = y; pz = z
            }
            for (ck in keys) if (v.pr(ck.x * sw, ck.y * SCN_H, (-1f + ck.z) * SCN_F0, a)) drawCircle(camCol, 4f, Offset(a[0], a[1]))
        }

        // The handles: arrows to move, rings to turn, on the camera or on the selected layer.
        val handles = ArrayList<GzHandle>()
        val gp: FloatArray? = if (gizmoMode == 0) null else if (editCamera) camPos else pivot
        if (gizmoMode != 0 && gp == null) nc.drawText("Select a 3D text or clip to use the handles", 12f, h - 12f, label)
        if (gp != null && v.pr(gp[0], gp[1], gp[2], a)) {
            val s0x = a[0]; val s0y = a[1]
            val cols = arrayOf(AX_RED, AX_GREEN, AX_BLUE)
            val names = arrayOf("X", "Y", "Z")
            if (gizmoMode == 1) {
                val len = 0.16f * SCN_VIEW * vDist
                val axes = arrayOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, -1f, 0f), floatArrayOf(0f, 0f, 1f))
                for (i in 0..2) {
                    val ax = axes[i]
                    if (!v.pr(gp[0] + ax[0] * len, gp[1] + ax[1] * len, gp[2] + ax[2] * len, b)) continue
                    val dx = b[0] - s0x; val dy = b[1] - s0y
                    val ln = sqrt(dx * dx + dy * dy)
                    drawLine(cols[i], Offset(s0x, s0y), Offset(b[0], b[1]), strokeWidth = 4f)
                    if (ln > 8f) {
                        val ux = dx / ln; val uy = dy / ln
                        path.reset()
                        path.moveTo(b[0] + ux * headPx * 1.5f, b[1] + uy * headPx * 1.5f)
                        path.lineTo(b[0] - uy * headPx * 0.8f, b[1] + ux * headPx * 0.8f)
                        path.lineTo(b[0] + uy * headPx * 0.8f, b[1] - ux * headPx * 0.8f)
                        path.close()
                        drawPath(path, cols[i])
                        nc.drawText(names[i], b[0] + ux * headPx * 2.2f - 4f, b[1] + uy * headPx * 2.2f + 4f, label)
                        handles += GzHandle(false, i, b[0], b[1], ux, uy, len / ln, ax[0], ax[1], ax[2])
                    }
                }
                drawCircle(Color.White, 4f, Offset(s0x, s0y))
            } else {
                val rr = 0.13f * SCN_VIEW * vDist
                for (i in 0..2) {
                    var lx = 0f; var ly = 0f; var have = false
                    for (k in 0..48) {
                        val p = gzRing(i, rr, k / 48f * 2f * PI.toFloat())
                        if (v.pr(gp[0] + p[0], gp[1] + p[1], gp[2] + p[2], b)) {
                            if (have) drawLine(cols[i], Offset(lx, ly), Offset(b[0], b[1]), strokeWidth = 3f)
                            lx = b[0]; ly = b[1]; have = true
                        } else have = false
                    }
                    val rel = gzRing(i, rr, 0.8f)
                    val tg = gzTangent(i, rel, editCamera)
                    val eps = 0.02f
                    val h0 = FloatArray(2); val h1 = FloatArray(2)
                    if (v.pr(gp[0] + rel[0], gp[1] + rel[1], gp[2] + rel[2], h0) &&
                        v.pr(gp[0] + rel[0] + tg[0] * eps, gp[1] + rel[1] + tg[1] * eps, gp[2] + rel[2] + tg[2] * eps, h1)
                    ) {
                        val dx = h1[0] - h0[0]; val dy = h1[1] - h0[1]
                        val disp = sqrt(dx * dx + dy * dy)
                        drawCircle(cols[i], headPx, Offset(h0[0], h0[1]))
                        nc.drawText(names[i], h0[0] + headPx + 3f, h0[1] + 4f, label)
                        if (disp > 1e-4f) handles += GzHandle(true, i, h0[0], h0[1], dx / disp, dy / disp, eps / disp, 0f, 0f, 0f)
                    }
                }
                drawCircle(Color.White, 4f, Offset(s0x, s0y))
            }
        }
        holder.handles = handles
    }
}

/** Uses one handle: [delta] is how far it was dragged on the view since the last move. */
private fun gzDrag(vm: EditorViewModel, h: GzHandle, delta: Offset) {
    val along = delta.x * h.dux + delta.y * h.duy
    val aspect = vm.meta.width.toFloat() / vm.meta.height.coerceAtLeast(1)
    val sw = SCN_H * aspect
    if (h.rotate) {
        val deg = along * h.perPx * 180f / PI.toFloat()
        if (editCamera) vm.camSet {
            when (h.axis) { 0 -> it.copy(pitch = it.pitch + deg); 1 -> it.copy(yaw = it.yaw + deg); else -> it.copy(roll = it.roll + deg) }
        } else vm.cam3Clip()?.p3?.let { p ->
            vm.setP3(when (h.axis) { 0 -> p.copy(rx = p.rx + deg); 1 -> p.copy(ry = p.ry + deg); else -> p.copy(rz = p.rz + deg) })
        }
    } else {
        val amt = along * h.perPx
        val dwx = h.ax * amt; val dwy = h.ay * amt; val dwz = h.az * amt
        if (editCamera) vm.camSet { it.copy(x = it.x + dwx / sw, y = it.y + dwy / SCN_H, z = it.z + dwz / SCN_F0) }
        else vm.cam3Clip()?.p3?.let { p -> vm.setP3(p.copy(x = p.x + dwx / sw, y = p.y + dwy / SCN_H, depth = p.depth + dwz / SCN_F0)) }
    }
}

// ---- small parts ------------------------------------------------------------------------------------------------

@Composable
private fun CamHead(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 2.dp))
}

@Composable
private fun CamNote(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 4.dp))
}

@Composable
private fun CamChip(text: String, on: Boolean = false, onClick: () -> Unit) {
    Text(
        text, color = if (on) Palette.Accent else Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
        modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, if (on) Palette.Accent else Palette.Line, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun CamRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, unit: String, digits: Int, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 14.dp).height(38.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Palette.Text, fontSize = 13.sp, maxLines = 1, modifier = Modifier.width(84.dp))
        Slider(
            value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range,
            colors = SliderDefaults.colors(thumbColor = Palette.Accent, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line),
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
        )
        Text(
            String.format(java.util.Locale.US, "%.${digits}f", value) + unit, color = Palette.Text, fontSize = 12.sp,
            fontFamily = FontFamily.Monospace, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(54.dp),
        )
    }
}
