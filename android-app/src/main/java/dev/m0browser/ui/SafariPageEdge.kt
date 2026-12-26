package dev.m0browser.ui

import android.webkit.WebView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/** Observe a single overscroll on the stationary parent. Leave ordinary WebView scrolling,
 * native zoom and two-finger overview events alone. Short documents can be lifted too. */
@Composable
internal fun Modifier.footerGesture(view: WebView?, enabled: Boolean, raised: Boolean, onChange: (Boolean) -> Unit): Modifier {
    if (!enabled || view == null) return this
    val change by rememberUpdatedState(onChange)
    return pointerInput(view, raised) {
        val pass = PointerEventPass.Initial
        val travel = 32.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            if (down.type != PointerType.Touch) return@awaitEachGesture
            var origin = down.position
            while (true) {
                val finger = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                if (!finger.pressed || !view.isShown) break
                if (!raised && view.canScrollVertically(1)) {
                    origin = finger.position
                    continue
                }
                val delta = finger.position - origin
                val dy = if (raised) delta.y else -delta.y
                if (abs(delta.x) > travel && abs(delta.x) > abs(dy)) break
                if (dy >= travel && dy > abs(delta.x)) {
                    change(!raised)
                    break
                }
            }
        }
    }
}

/** Keep Chromium full height. Translate the actual view (including its hit targets) to
 * expose fixed footers and the final line. Only during the lift, extend the bottom edge
 * below the document on the GPU. No bitmap, DOM mutation or second WebView. */
@Composable
internal fun Modifier.floatingPage(raised: Boolean, clearance: IntState): Modifier {
    val amount = animateFloatAsState(if (raised) 1f else 0f, tween(230, easing = SafariMotion.settle),
        label = "document end")
    fun lift() = (clearance.intValue * amount.value).roundToInt()
    return clipToBounds().offset { IntOffset(0, -lift()) }.drawWithCache {
        val page = obtainGraphicsLayer()
        val edge = obtainGraphicsLayer().apply { clip = true }
        val height = size.height
        val row = IntSize(size.width.roundToInt(), 1)
        onDrawWithContent {
            val extra = lift()
            if (extra <= 0 || row.width == 0 || height < 1f) {
                drawContent()
            } else {
                page.record { this@onDrawWithContent.drawContent() }
                drawLayer(page)
                edge.record(size = row) { translate(top = 1f - height) { drawLayer(page) } }
                translate(top = height) {
                    scale(1f, extra.toFloat(), pivot = Offset.Zero) { drawLayer(edge) }
                }
            }
        }
    }
}
