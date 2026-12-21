package com.graden.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Camera3
import com.graden.editor.EditorViewModel
import com.graden.editor.P3

/**
 * 3D: makes the selected text or picture a 3D layer (depth and tilt), and moves the one camera that looks at all the
 * 3D layers. A slider moved on the camera sets a keyframe at the playhead; the move between keyframes is smooth.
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
        CamHead("THIS LAYER")
        if (clip == null) CamNote("Pick a text or a clip on the timeline first, then open 3D.")
        else {
            Choice(listOf("Flat", "3D layer"), if (p3 == null) 0 else 1, Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) { vm.setP3(if (it == 0) null else P3()) }
            if (p3 != null) {
                CamRow("Depth", p3.depth, -0.8f..4f, "", 2) { vm.setP3(p3.copy(depth = it)) }
                CamRow("Tilt X", p3.rx, -90f..90f, "°", 0) { vm.setP3(p3.copy(rx = it)) }
                CamRow("Turn Y", p3.ry, -90f..90f, "°", 0) { vm.setP3(p3.copy(ry = it)) }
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
        CamNote("Moving a slider sets a keyframe at the playhead. Move the playhead and move it again to animate. Forward past a layer's depth takes the camera through it.")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cam.hasKeyAt(vm.playheadUs)) CamChip("Delete key here") { vm.camDeleteKey() }
            if (!cam.isEmpty) CamChip("Clear camera") { vm.camClear() }
            for (k in cam.keys) CamChip("◆ " + String.format(java.util.Locale.US, "%.1fs", k.us / 1e6f), on = kotlin.math.abs(k.us - vm.playheadUs) <= Camera3.NEAR_US) { vm.seek(k.us) }
        }
    }
}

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
