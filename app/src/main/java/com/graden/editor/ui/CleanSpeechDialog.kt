package com.graden.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.graden.editor.EditorViewModel

/**
 * Clean up speech: cuts the silences between sentences and/or the filler words out of the selected clip, and closes
 * the gaps (see EditorViewModel.cleanSpeech).
 */
@Composable
fun CleanSpeechDialog(vm: EditorViewModel) {
    if (!vm.cleanOpen) return
    var silence by remember { mutableStateOf(true) }
    var gap by remember { mutableStateOf(1) }
    var fillers by remember { mutableStateOf(false) }
    val gaps = listOf(500, 800, 1200)
    val shape = RoundedCornerShape(22.dp)
    Dialog(onDismissRequest = { vm.closeClean() }) {
        Column(Modifier.fillMaxWidth().clip(shape).background(Kit.Sheet).border(1.dp, Kit.Rim, shape).padding(18.dp)) {
            Text("Clean up speech", color = Kit.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text("Cuts what you choose out of this clip and closes the gaps. One undo puts it all back.", color = Kit.Dim, fontSize = 12.sp, lineHeight = 16.sp)
            Spacer(Modifier.height(14.dp))

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Silences", color = Kit.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("The pauses between sentences", color = Kit.Dim, fontSize = 12.sp)
                }
                Switch(checked = silence, onCheckedChange = { silence = it }, enabled = !vm.cleanBusy)
            }
            if (silence) {
                Spacer(Modifier.height(8.dp))
                Text("Cut pauses longer than", color = Kit.Dim, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((i, ms) in gaps.withIndex()) {
                        val on = gap == i
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                .background(if (on) Palette.Accent.copy(alpha = 0.28f) else Color(0x14FFFFFF))
                                .clickable(enabled = !vm.cleanBusy) { gap = i }.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) { Text("%.1f s".format(ms / 1000f), color = if (on) Palette.Accent else Kit.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Filler words", color = Kit.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("um, uh, hmm… English only. Needs the speech model from Captions; finds most, not all", color = Kit.Dim, fontSize = 12.sp, lineHeight = 16.sp)
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = fillers, onCheckedChange = { fillers = it }, enabled = !vm.cleanBusy)
            }

            val msg = vm.cleanMessage
            if (msg != null) {
                Spacer(Modifier.height(12.dp))
                Text(msg, color = Palette.Danger, fontSize = 12.sp, lineHeight = 16.sp)
            }
            if (vm.cleanBusy) {
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x22FFFFFF))) {
                    Box(Modifier.fillMaxWidth(vm.cleanProgress.coerceIn(0.02f, 1f)).fillMaxHeight().background(Palette.Accent))
                }
                Spacer(Modifier.height(6.dp))
                Text("Listening… keep Graden open", color = Kit.Dim, fontSize = 12.sp)
            }

            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Color(0x14FFFFFF))
                        .clickable { vm.closeClean() }.padding(vertical = 13.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Cancel", color = Kit.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                Box(
                    Modifier.weight(1f).alpha(if (vm.cleanBusy || (!silence && !fillers)) 0.4f else 1f).clip(RoundedCornerShape(14.dp)).background(Palette.Accent)
                        .clickable(enabled = !vm.cleanBusy && (silence || fillers)) { vm.cleanSpeech(silence, gaps[gap], fillers) }.padding(vertical = 13.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(if (vm.cleanBusy) "Working…" else "Clean up", color = Color.Black, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
