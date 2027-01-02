package com.graden.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Clip
import com.graden.editor.EditorViewModel
import com.graden.editor.Lens
import com.graden.editor.LensEffect
import com.graden.editor.LensKind
import com.graden.editor.LensKinds
import com.graden.editor.LensParam
import com.graden.editor.LensSpec

/**
 * Lens & camera: adds the camera and lens effects to the selected picture or video, with their controls. Every number
 * can be animated: the diamond sets a keyframe at the playhead, and a control that has keyframes sets one wherever
 * it is moved. The picture changes as the controls move; the export draws the same.
 */
@Composable
internal fun ColumnScope.LensDock(vm: EditorViewModel) {
    val clip = vm.lensClip()
    val lens = clip?.lens
    var sel by remember { mutableStateOf<String?>(null) }
    val shown = sel?.takeIf { lens?.get(it) != null } ?: lens?.fx?.firstOrNull()?.kind
    DockHeader("Lens & camera", null, onCancel = { vm.closeLens(false) }, onDone = { vm.closeLens(true) })
    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 14.dp)) {
        if (clip == null) {
            LNote("Pick a picture or a video clip on the timeline first, then open Lens.")
            return@Column
        }
        val srcNow = vm.lensSrcNow(clip)
        if (lens != null && lens.fx.isNotEmpty()) {
            LHead("ON THIS CLIP")
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (e in lens.fx) {
                    val k = LensKinds.byId[e.kind] ?: continue
                    LChip((if (e.on) "● " else "○ ") + k.title + (if (e.animated) " ◆" else ""), on = e.kind == shown) { sel = e.kind }
                }
            }
        }
        for (group in listOf(LensKinds.GROUP_LAB, LensKinds.GROUP_LENS, LensKinds.GROUP_CAMERA)) {
            val here = LensKinds.ALL.filter { it.group == group && lens?.get(it.id) == null }
            if (here.isEmpty()) continue
            LHead("ADD · " + group.uppercase())
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (k in here) LChip("+ " + k.title) {
                    vm.lensEdit { l -> (l ?: Lens()).put(LensKinds.create(k.id, srcNow, clip.inUs)) }
                    sel = k.id
                }
            }
        }
        val effect = shown?.let { lens?.get(it) }
        val kind = shown?.let { LensKinds.byId[it] }
        if (effect != null && kind != null) EffectPanel(vm, clip, effect, kind, srcNow, onRemoved = { sel = null })
        else LNote("Add an effect above. Each one has its own controls; every control can be animated.")
    }
}

@Composable
private fun EffectPanel(vm: EditorViewModel, clip: Clip, effect: LensEffect, kind: LensKind, srcNow: Long, onRemoved: () -> Unit) {
    LHead(kind.title.uppercase())
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LChip(if (effect.on) "On" else "Off", on = effect.on) { vm.lensEdit { l -> l?.put(effect.copy(on = !effect.on)) } }
        LChip("Reset") { vm.lensEdit { l -> l?.put(LensKinds.create(kind.id, srcNow, clip.inUs)) } }
        if (effect.animated) LChip("Clear keyframes") { vm.lensEdit { l -> l?.put(effect.copy(p = effect.p.mapValues { (_, v) -> v.copy(keys = emptyList()) })) } }
        LChip("Remove") { vm.lensEdit { l -> l?.remove(kind.id)?.takeIf { it.fx.isNotEmpty() } }; onRemoved() }
    }
    LNote(kind.blurb)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CompareChip(vm)
        for (preset in kind.presets) LChip(preset.name) {
            vm.lensEdit { l -> l?.put(effect.copy(p = effect.p + preset.values.mapValues { (_, v) -> LensParam(v) })) }
        }
    }
    if (kind.id == "dolly") DollyExtras(vm, clip, effect)
    else if (kind.usesDepth) {
        val scanned = vm.lensHasDepth(clip)
        val progress = vm.cinemaProgress
        Text(
            if (progress != null) "Scanning the clip… ${(progress * 100).toInt()}%"
            else if (scanned) "Scanned: depth map and AI subject tracking are ready. Choose what to focus on below."
            else "Not scanned: focus uses a flat 2D area. Scan once for depth (Near / Far) and AI subject tracking.",
            color = if (scanned) Palette.Accent else Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 4.dp),
        )
        if (scanned && kind.spec("focusMode") != null) RackRow(vm, clip, effect, srcNow)
        if (!scanned && progress == null) Row(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) { LChip("Scan clip") { vm.lensScanClip() } }
    }
    for (spec in kind.specs) if (spec.showIf?.invoke(effect) != false) SpecRow(vm, clip, effect, spec, srcNow)
    LNote("The diamond sets a keyframe at the playhead. Once a control has keyframes, moving it sets one wherever the playhead is.")
}

@Composable
private fun DollyExtras(vm: EditorViewModel, clip: Clip, effect: LensEffect) {
    fun preset(dolly: Float, zoom: Float) = vm.lensEdit { l ->
        l?.put(effect.with("dollyDir", LensParam(dolly)).with("zoomDir", LensParam(zoom)))
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LChip("Dolly in · zoom out", on = effect.param("dollyDir").base < 0.5f && effect.param("zoomDir").base < 0.5f) { preset(0f, 0f) }
        LChip("Dolly out · zoom in", on = effect.param("dollyDir").base >= 0.5f && effect.param("zoomDir").base >= 0.5f) { preset(1f, 1f) }
    }
    if (vm.lensHasDepth(clip)) {
        Text(
            "Depth-aware: uses the depth map from this clip's Cinema DOF analysis, so near and far are scaled by their real distance.",
            color = Palette.Accent, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 4.dp),
        )
    } else {
        Text(
            "2D approximation: this clip has no depth map. The area around the subject keeps its size and everything outside it is scaled together. It is not a true dolly zoom; for that, analyse the clip in Cinema DOF.",
            color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 4.dp),
        )
        Row(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) { LChip("Open Cinema DOF") { vm.closeLens(true); vm.openCinema() } }
    }
}

@Composable
private fun SpecRow(vm: EditorViewModel, clip: Clip, effect: LensEffect, spec: LensSpec, srcNow: Long) {
    val p = effect.param(spec.key)
    fun change(np: LensParam) = vm.lensEdit { l -> l?.put((l.get(effect.kind) ?: effect).with(spec.key, np)) }
    val choices = spec.choices
    if (choices != null) {
        Text(spec.label, color = Palette.Text, fontSize = 13.sp, modifier = Modifier.padding(start = 18.dp, top = 6.dp))
        Choice(choices, p.base.toInt().coerceIn(0, choices.size - 1), Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) { change(p.copy(base = it.toFloat())) }
        return
    }
    if (spec.time) {
        val rel = p.base - clip.inUs / 1e6f
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 14.dp).height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(spec.label, color = Palette.Text, fontSize = 13.sp, modifier = Modifier.width(84.dp))
            Text(String.format(java.util.Locale.US, "%.2f s into the clip", rel), color = Palette.Text, fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            LChip("Playhead") { change(p.copy(base = srcNow / 1e6f)) }
        }
        return
    }
    val value = p.at(srcNow)
    val here = p.hasKeyNear(srcNow)
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).height(38.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(spec.label, color = Palette.Text, fontSize = 12.sp, maxLines = 2, lineHeight = 13.sp, modifier = Modifier.width(84.dp))
        Slider(
            value = value.coerceIn(spec.min, spec.max), onValueChange = { change(p.set(srcNow, it)) }, valueRange = spec.min..spec.max,
            colors = SliderDefaults.colors(thumbColor = Palette.Accent, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line),
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
        )
        Text(
            String.format(java.util.Locale.US, "%.${spec.digits}f", value) + spec.unit, color = Palette.Text, fontSize = 11.sp,
            fontFamily = FontFamily.Monospace, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(58.dp),
        )
        Text(
            if (here) "◆" else "◇", color = if (here) Palette.Accent else if (p.keys.isNotEmpty()) Palette.Text else Palette.TextDim, fontSize = 18.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(34.dp).clickable { change(if (here) p.withoutKey(srcNow) else p.withKey(srcNow, value)) },
        )
    }
}

/** Rack focus: put the playhead somewhere, tap what should be sharp there; focus glides between these keyframes. */
@Composable
private fun RackRow(vm: EditorViewModel, clip: Clip, effect: LensEffect, srcNow: Long) {
    val context = androidx.compose.ui.platform.LocalContext.current
    fun key(v: Float) = vm.lensEdit { l ->
        val e = l?.get(effect.kind) ?: effect
        l?.put(e.with("focusMode", LensParam(com.graden.editor.LensScan.FOCUS_RACK.toFloat())).with("pull", e.param("pull").withKey(srcNow, v)))
    }
    LNote("Rack focus: move the playhead, then tap what should be sharp at that moment.")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LChip("◆ Near") { key(1f) }
        LChip("◆ Middle") { key(0.5f) }
        LChip("◆ Far") { key(0f) }
        LChip("◆ Subject") {
            val lens = vm.lensFor(clip)
            val frame = lens?.let { com.graden.editor.LensScan.frame(context, it.uri, it, srcNow, false) {} }
            if (frame == null) vm.say("Scan is still loading, tap again")
            else {
                val far = frame.depth.level(0.08f); val near = frame.depth.level(0.93f)
                key(((frame.d - far) / (near - far).coerceAtLeast(0.01f)).coerceIn(0f, 1f))
            }
        }
    }
}

/** Press and hold to see the picture without any lens effect. */
@Composable
private fun CompareChip(vm: EditorViewModel) {
    val on = vm.lensCompare
    Text(
        if (on) "Original" else "Hold: before", color = if (on) Palette.Accent else Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
        modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, if (on) Palette.Accent else Palette.Line, CircleShape)
            .pointerInput(Unit) { detectTapGestures(onPress = { vm.lensCompare = true; tryAwaitRelease(); vm.lensCompare = false }) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun LHead(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 2.dp))
}

@Composable
private fun LNote(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 4.dp))
}

@Composable
private fun LChip(text: String, on: Boolean = false, onClick: () -> Unit) {
    Text(
        text, color = if (on) Palette.Accent else Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
        modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, if (on) Palette.Accent else Palette.Line, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
    )
}
