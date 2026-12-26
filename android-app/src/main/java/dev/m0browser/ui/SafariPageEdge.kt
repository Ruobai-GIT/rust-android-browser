package dev.m0browser.ui

import android.webkit.WebView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlin.math.abs
import kotlin.math.roundToInt

/** Observe a single overscroll on the stationary parent. Leave ordinary WebView scrolling,
 * native zoom and two-finger overview events alone. Short documents can be lifted too. */
@Composable
internal fun Modifier.footerGesture(view: WebView?, enabled: Boolean, raised: Boolean, onChange: (Boolean) -> Unit): Modifier {
    if (!enabled || view == null) return this
    val change by rememberUpdatedState(onChange)
    val isRaised by rememberUpdatedState(raised)
    return pointerInput(view) {
        val pass = PointerEventPass.Initial
        val travel = 32.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            if (down.type != PointerType.Touch) return@awaitEachGesture
            val lifting = !isRaised
            // A document with its own nested scroller can look like a one-screen page.
            // In that case only take over a pull near the bottom of the screen.
            if (lifting && down.position.y < size.height * .65f &&
                !view.canScrollVertically(1) && !view.canScrollVertically(-1)) return@awaitEachGesture
            var origin = down.position
            while (true) {
                val finger = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                if (!finger.pressed || finger.isConsumed || !view.isShown) break
                if (lifting && view.canScrollVertically(1)) {
                    origin = finger.position
                    continue
                }
                val delta = finger.position - origin
                val dy = if (lifting) -delta.y else delta.y
                if (abs(delta.x) > travel && abs(delta.x) > abs(dy)) break
                if (dy >= travel && dy > abs(delta.x)) {
                    // Cancel Chromium's drag before moving its local coordinate system.
                    // Otherwise the translated pointer can scroll the last line away.
                    finger.consume()
                    change(lifting)
                    do {
                        val remaining = awaitPointerEvent(pass).changes
                        remaining.forEach { it.consume() }
                    } while (remaining.any { it.pressed })
                    break
                }
            }
        }
    }
}

/** Keep Chromium full height during normal browsing and move its actual hit targets
 * with the footer. With a web keyboard, resize from the bottom so the first field
 * stays visible. Extend just the document's last row under the floating controls. */
@Composable
internal fun Modifier.floatingPage(raised: Boolean, keyboard: Boolean, clearance: IntState, overview: State<Float>): Modifier {
    val amount = animateFloatAsState(if (raised) 1f else 0f, tween(230, easing = SafariMotion.settle),
        label = "document end")
    val lifted by remember(amount) { derivedStateOf { amount.value > 0f } }
    if (!keyboard && !lifted) return this
    fun space(): Int {
        if (keyboard) return clearance.intValue
        // Match the unshifted tab preview before the live document reaches its card.
        val visible = 1f - SafariMotion.hideControls(overview.value)
        return (clearance.intValue * amount.value * visible).roundToInt()
    }
    return clipToBounds().layout { measurable, constraints ->
        val reserve = if (keyboard) space().coerceAtMost(constraints.maxHeight) else 0
        val content = measurable.measure(constraints.offset(vertical = -reserve))
        layout(content.width, content.height + reserve) {
            content.place(0, if (keyboard) 0 else -space())
        }
    }.drawWithCache {
        // Rasterize the document once. Replaying the WebView draw commands with
        // a one-pixel clip can cause Chromium to discard tiles in the visible page.
        val page = obtainGraphicsLayer().apply { compositingStrategy = CompositingStrategy.Offscreen }
        val edge = obtainGraphicsLayer().apply { clip = true }
        val height = size.height
        val row = IntSize(size.width.roundToInt(), 1)
        onDrawWithContent {
            val extra = space()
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
