package dev.m0browser.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SuggestedIcon(name: String, side: Dp) {
    when (name) {
        "icloud.com" -> Canvas(Modifier.size(side * 1.26f)) {
            val w = size.width
            val blue = Brush.verticalGradient(listOf(Color(0xFF7AC9FE), Color(0xFF008DF0)), .16f * w, .88f * w)
            drawCircle(blue, .28f * w, Offset(.55f * w, .44f * w))
            drawCircle(blue, .18f * w, Offset(.29f * w, .49f * w))
            drawRoundRect(blue, Offset(0f, .44f * w), Size(w, .39f * w), androidx.compose.ui.geometry.CornerRadius(.2f * w))
        }
        "apple.com" -> {
            val path = remember { PathParser().parsePathString(
                "M12.2 5.6C12 3.2 13.6 1 16.8 .5C16.9 3 15.2 5.3 12.2 5.6Z " +
                    "M12 7.1C9.5 6.6 8.7 5.4 6 6.5C.6 8.9 2.3 16.8 5.6 21C8.7 25.6 9.2 22 12.4 22C15.7 22 16.3 25.3 19.4 20.9Q20.8 18.9 21.6 16.7C17.3 14.7 17.5 10.4 20.8 8.1C17.6 4.1 14.3 6.8 12 7.1Z",
            ).toPath() }
            Canvas(Modifier.size(side * 1.12f)) {
                scale(size.width / 24f, pivot = Offset.Zero) {
                    drawPath(path, Brush.verticalGradient(listOf(Color(0xFF87888C), Color(0xFF414145)), 0f, 24f))
                }
            }
        }
        "bing.com" -> {
            val stem = remember { PathParser().parsePathString("M5 1Q5 0 6 1L10 3Q11 4 11 6V19L7 21Q5 20 5 18Z").toPath() }
            val loop = remember { PathParser().parsePathString("M12 8Q11 6 13 7L18 9Q21 11 20 16Q20 18 18 19L11 23Q7 24 5 19Q7 21 10 18L17 14Q16 13 14 13Z").toPath() }
            Canvas(Modifier.size(side * 1.1f)) {
                scale(size.width / 24f, pivot = Offset.Zero) {
                    drawPath(stem, Brush.verticalGradient(listOf(Color(0xFF25CAFF), Color(0xFF163DCF)), 0f, 22f))
                    drawPath(loop, Brush.verticalGradient(listOf(Color(0xFF10CBCD), Color(0xFF1363DB)), 7f, 23f))
                }
            }
        }
        "sina.com.cn" -> {
            Canvas(Modifier.size(side)) {
                val w = size.width
                val red = Color(0xFFD12E24)
                drawOval(red, Offset(.25f * w, .07f * w), Size(w * .5f, w * .3f), style = Stroke(.066f * w))
                drawCircle(red, w * .085f, Offset(.5f * w, .22f * w))
            }
            Text("sina", fontSize = (side.value * .43f).sp, lineHeight = (side.value * .5f).sp,
                fontWeight = FontWeight.Black, fontStyle = FontStyle.Italic, color = Color(0xFF1B1515), maxLines = 1)
        }
    }
}
