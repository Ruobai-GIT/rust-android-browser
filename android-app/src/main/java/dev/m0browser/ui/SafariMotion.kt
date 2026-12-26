package dev.m0browser.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal object SafariMotion {
    val settle = CubicBezierEasing(.2f, .8f, .23f, 1f)
    val travel = CubicBezierEasing(.32f, .04f, .16f, 1f)
    const val chromeMs = 220
    const val overviewMs = 315
}

/** The visual moves inside the clickable area, so a press never shrinks the hit target. */
@Composable
internal fun Modifier.pressFeedback(source: MutableInteractionSource, down: Float = .94f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) down else 1f,
        if (pressed) tween(85, easing = SafariMotion.settle) else spring(dampingRatio = .8f, stiffness = 650f),
        label = "press")
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

@Composable
internal fun Modifier.safariTap(label: String? = null, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    return clickable(interactionSource = source, indication = null, role = Role.Button,
        onClickLabel = label, onClick = onClick).pressFeedback(source, .955f)
}

/** A layer with zero opacity can still receive clicks and accessibility actions. */
internal fun Modifier.blockWhen(inactive: Boolean): Modifier = if (!inactive) this else
    clearAndSetSemantics { }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

/** Only UI state and geometry live here. No retained page, bitmap, or cross-group screenshot. */
@Stable
internal class OverviewSession(privateMode: Boolean) {
    var privateGroup by mutableStateOf(privateMode)
    var adding by mutableStateOf(false)
    var closingId by mutableStateOf<String?>(null)
    val tiles = mutableStateMapOf<String, Rect>()
}

private class PageClip(val top: Float, val height: Float, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(Rect(0f, top, size.width, top + height), CornerRadius(radius)))
}

/** Move the single live browser surface into the measured preview. The layer clips the bottom
 * instead of stretching text or resizing the WebView on every frame. Read progress at draw time. */
internal fun Modifier.pageToTile(
    session: OverviewSession,
    tabId: String?,
    progress: State<Float>,
    topInset: Int,
): Modifier = graphicsLayer {
    val t = progress.value.coerceIn(0f, 1f)
    val tile = tabId?.let { session.tiles[it] }
    if (session.adding || tile == null || tile.width <= 0f || size.width <= 0f ||
        tile.height > (size.height - topInset) * tile.width / size.width ||
        tile.bottom <= 0f || tile.top >= size.height) {
        // New tabs and off-screen cards have no visible source rectangle.
        val scale = 1f - .055f * t
        scaleX = scale
        scaleY = scale
        translationY = 36.dp.toPx() * t
        alpha = 1f - t
        clip = true
        shape = PageClip(0f, size.height, 26.dp.toPx() * t)
    } else {
        val scale = 1f + (tile.width / size.width - 1f) * t
        transformOrigin = TransformOrigin(0f, 0f)
        scaleX = scale
        scaleY = scale
        translationX = tile.left * t
        val top = topInset * t
        translationY = tile.top * t - top * scale
        val height = (size.height + (tile.height - size.height) * t) / scale
        clip = true
        shape = PageClip(top, height.coerceIn(0f, size.height - top), 13.dp.toPx() * t / scale)
        // Hand off to the small cached preview only near the end of the movement.
        alpha = ((1f - t) / .12f).coerceIn(0f, 1f)
    }
}
