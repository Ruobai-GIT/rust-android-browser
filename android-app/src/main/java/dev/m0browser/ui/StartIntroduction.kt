package dev.m0browser.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun StartIntroduction(edit: (() -> Unit)? = null, dismiss: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surface.copy(.96f), RoundedCornerShape(25.dp))
        .then(if (edit != null) Modifier.testTag("start_intro") else Modifier), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().padding(top = 6.dp, end = 4.dp), contentAlignment = Alignment.Center) {
            Text("起始页", Modifier.padding(horizontal = 50.dp), color = colors.onSurface,
                fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Box(Modifier.align(Alignment.CenterEnd).size(48.dp).clip(CircleShape)
                .then(if (dismiss != null) Modifier.testTag("dismiss_intro").safariTap("关闭起始页提示", dismiss) else Modifier),
                contentAlignment = Alignment.Center) {
                Icon(SafariIcons.Close, "关闭提示", Modifier.size(21.dp)
                    .background(colors.onSurfaceVariant.copy(.70f), CircleShape).padding(4.dp), colors.surface)
            }
        }
        Box(Modifier.padding(top = 8.dp).widthIn(max = 380.dp).fillMaxWidth(.82f).aspectRatio(2.47f),
            contentAlignment = Alignment.BottomCenter) {
            WallpaperSample(0, Modifier.align(Alignment.BottomStart))
            WallpaperSample(2, Modifier.align(Alignment.BottomEnd))
            WallpaperSample(1, Modifier)
        }
        Text("自定壁纸和创建新标签页时显示的部分。", color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 11.dp),
            textAlign = TextAlign.Center, fontSize = 16.sp, lineHeight = 21.sp)
        Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().clip(CircleShape).background(Color(0xFF226FD8))
            .then(if (edit != null) Modifier.testTag("customize_start").safariTap(onClick = edit) else Modifier)
            .heightIn(min = 40.dp).padding(6.dp),
            contentAlignment = Alignment.Center) {
            Text("自定起始页", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(19.dp))
    }
}

/** Stacked miniature home screens. These never request favicons or access user photos. */
@Composable
private fun WallpaperSample(index: Int, modifier: Modifier) {
    val center = index == 1
    val shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
    val palette = when (index) {
        0 -> listOf(Color(0xFFC79D9E), Color(0xFFF5B183), Color(0xFFE28D89))
        1 -> listOf(Color(0xFFBCBFD5), Color(0xFFB2CCEF), Color(0xFF528AE0))
        else -> listOf(Color(0xFFCA8394), Color(0xFFECA2AB), Color(0xFFC17191))
    }
    Box(modifier.fillMaxWidth(.37f).fillMaxHeight(if (center) 1f else .85f)
        .then(if (center) Modifier.shadow(7.dp, shape) else Modifier.clip(shape))
        .background(Brush.verticalGradient(palette))) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            fun wave(a: Float, b: Float, c: Float, color: Color) {
                drawPath(Path().apply {
                    moveTo(0f, h * a)
                    cubicTo(w * .37f, h * b, w * .48f, h * (c + .12f), w, h * c)
                    lineTo(w, h); lineTo(0f, h); close()
                }, color)
            }
            when (index) {
                0 -> repeat(6) { i -> wave(.32f + i * .13f, .1f + i * .13f, .22f + i * .13f,
                    if (i < 3) Color(0x22FFDC92) else Color(0x24614C89)) }
                1 -> {
                    wave(.4f, .5f, .21f, Color(0x77F3EBDD))
                    wave(.75f, .54f, .39f, Color(0x995F91DD))
                    wave(.91f, .64f, .53f, Color(0x7791BBFF))
                    wave(.96f, .79f, .78f, Color(0xFF3E6DD4))
                }
                else -> {
                    wave(.12f, .63f, .76f, Color(0xFF328E7C))
                    wave(.43f, .70f, .89f, Color(0xFFF5C0AD))
                }
            }
            val block = w * .153f
            val start = h * if (center) .30f else .35f
            for (row in 0..1) for (col in 0..3) {
                drawRoundRect(Color.White.copy(if (center) .32f else .16f),
                    Offset(w * (.096f + col * .216f), start + row * block * 1.5f),
                    Size(block, block), CornerRadius(block * .28f))
            }
            if (center) {
                drawRoundRect(Color.White.copy(.66f), Offset(.097f * w, h * .19f), Size(w * .41f, h * .032f), CornerRadius(2.dp.toPx()))
                drawRoundRect(Color.White.copy(.66f), Offset(.097f * w, h * .83f), Size(w * .23f, h * .032f), CornerRadius(2.dp.toPx()))
                repeat(2) { drawRoundRect(Color.White.copy(.29f), Offset((.096f + .42f * it) * w, h * .92f),
                    Size(w * .37f, h * .2f), CornerRadius(4.dp.toPx())) }
            }
        }
    }
}
