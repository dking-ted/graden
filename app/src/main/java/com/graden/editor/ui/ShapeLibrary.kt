package com.graden.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.ShapeLib

/**
 * The shape library: splits first, then the plain figures, then a few fun ones. A tap on one hands it to [onPick],
 * which puts it on the picture as a free shape. Used on the Key page's Shapes tab and on the Mask page.
 */
@Composable
fun ShapeLibraryPanel(onPick: (ShapeLib.Entry) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        for ((title, list) in ShapeLib.groups) {
            Text(
                title, color = Palette.TextDim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 10.dp, bottom = 6.dp),
            )
            for (row in list.chunked(4)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (e in row) ShapeTile(e, Modifier.weight(1f)) { onPick(e) }
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun ShapeTile(e: ShapeLib.Entry, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(11.dp)
    Column(
        modifier.clip(shape).background(Color(0xFF23242B)).border(1.dp, Color(0x1FFFFFFF), shape).clickable(onClick = onClick).padding(vertical = 8.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(Modifier.size(28.dp)) {
            val w = size.width
            val h = size.height
            val path = androidx.compose.ui.graphics.Path()
            e.glyph().forEachIndexed { i, (x, y) ->
                if (i == 0) path.moveTo(x * w, y * h) else path.lineTo(x * w, y * h)
            }
            path.close()
            if (e.onFrame) {
                // A split: the picture's outline, and the part it keeps filled.
                clipRect(0f, 0f, w, h) { drawPath(path, Color(0x66F0872B)) }
                drawRect(Color(0xCCFFFFFF), Offset(0.5f, 0.5f), Size(w - 1f, h - 1f), style = Stroke(1.2.dp.toPx()))
            } else {
                drawPath(path, Color(0x44F0872B))
                drawPath(path, Color.White, style = Stroke(1.4.dp.toPx()))
            }
        }
        Text(e.name, color = Palette.Text, fontSize = 9.5.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}
