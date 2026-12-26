package dev.m0browser.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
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
import androidx.compose.ui.layout.layout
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

    // A single handoff point keeps the two bottom bars from appearing on top of each other.
    private const val handoff = .23f
    fun hideControls(t: Float) = (t / handoff).coerceIn(0f, 1f)
    fun showOverview(t: Float) = ((t - handoff) / (1f - handoff)).coerceIn(0f, 1f)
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

/** The Column measures the controls before its weighted page. During a collapse or expansion,
 * measure Chromium at the taller viewport once and animate just the visible region. At rest,
 * always accept the actual constraints, including large fonts, keyboard and split-screen insets. */
internal fun Modifier.stableWebViewport(controlsHeight: IntState, resizing: Boolean): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val compact = CompactAddressHeight.roundToPx() + 2 * AddressVerticalPadding.roundToPx()
        val extra = if (resizing) (controlsHeight.intValue - compact).coerceAtLeast(0) else 0
        val height = constraints.maxHeight + extra
        val page = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
        layout(page.width, constraints.maxHeight) { page.place(0, 0) }
    }

/** Direct tab changes have no grid anchor. Never keep a second page or animate the first launch. */
@Composable
internal fun Modifier.arrivingTab(id: String?, inOverview: Boolean): Modifier {
    var previous by remember { mutableStateOf<String?>(null) }
    // Entering the grid takes ownership of the layer, even during a direct tab change.
    val arrival = remember(id, inOverview) {
        Animatable(if (previous != null && previous != id && id != null && !inOverview) 0f else 1f)
    }
    SideEffect { previous = id }
    LaunchedEffect(arrival) {
        if (arrival.value < 1f) arrival.animateTo(1f, tween(225, easing = SafariMotion.settle))
    }
    return graphicsLayer {
        val distance = 1f - arrival.value
        translationY = 15.dp.toPx() * distance
        scaleX = 1f - .019f * distance
        scaleY = scaleX
        alpha = 1f - .42f * distance
    }
}

/** Only UI state and geometry live here. No retained page, bitmap, or cross-group screenshot. */
@Stable
internal class OverviewSession(privateMode: Boolean, viewport: State<Rect>) {
    val pageBounds by viewport
    var privateGroup by mutableStateOf(privateMode)
    var adding by mutableStateOf(false)
    var closingId by mutableStateOf<String?>(null)
    var gridBounds by mutableStateOf(Rect.Zero)
    val tiles = mutableStateMapOf<String, Rect>()

    // The page and the grid must agree about the handoff. In short windows a uniformly
    // scaled document may not cover the card. In that case both layers dissolve normally.
    fun destination(tabId: String?): Rect? {
        if (adding || tabId == null) return null
        val bounds = tiles[tabId] ?: return null
        val page = pageBounds
        if (page.isEmpty || bounds.intersect(gridBounds).isEmpty) return null
        return bounds.takeIf { it.height <= page.height * it.width / page.width }
    }
}

private class PageClip(val bounds: Rect, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(bounds, CornerRadius(radius)))
}

/** Move the document independently of the stationary browser controls. The wallpaper shares
 * the document's transform but extends under the bars at rest. No per-frame WebView resize. */
internal fun Modifier.pageToTile(
    session: OverviewSession,
    tabId: String?,
    progress: State<Float>,
    wallpaper: Boolean = false,
    placeholder: Boolean = false,
): Modifier = graphicsLayer {
    val t = progress.value.coerceIn(0f, 1f)
    // A parked page should not observe the positions of scrolling tiles.
    if (t == 1f) {
        alpha = 0f
        return@graphicsLayer
    }
    val tile = session.destination(tabId)
    if (tile == null) {
        scaleX = 1f - .055f * t
        scaleY = scaleX
        translationY = 36.dp.toPx() * t
        alpha = (1f - t) * (1f - t)
        clip = true
        shape = PageClip(Rect(0f, 0f, size.width, size.height), 26.dp.toPx() * t)
    } else {
        val body = session.pageBounds
        val visible = tile.intersect(session.gridBounds)
        val scale = 1f + (tile.width / body.width - 1f) * t
        transformOrigin = TransformOrigin(0f, 0f)
        scaleX = scale
        scaleY = scale
        translationX = (tile.left - body.left) * t
        translationY = (tile.top - body.top) * t
        // Keep the document anchored to its full preview. Reveal only the visible slice of a
        // scrolled card so that the page never pops over the grid's header or bottom controls.
        val top = ((visible.top - tile.top) * t / scale).coerceAtMost(size.height)
        val bottom = (body.height + (visible.bottom - tile.top - body.height) * t) / scale
        val trim = SafariMotion.hideControls(t)
        val bounds = if (wallpaper) {
            translationX += body.left * (1f - scale)
            translationY += body.top * (1f - scale)
            Rect(body.left * trim, body.top * trim + top, size.width + (body.right - size.width) * trim,
                body.top + bottom + (size.height - body.bottom) * (1f - trim))
        } else Rect(0f, top, size.width, bottom.coerceIn(top, size.height))
        val radius = 13.dp.toPx() * (1f - (1f - t) * (1f - t) * (1f - t))
        clip = true
        shape = PageClip(bounds, radius / scale)
        if (!wallpaper) shadowElevation = 7.dp.toPx() * trim * (1f - t)
        // A translucent live document over the stationary preview produces duplicate text.
        // Only placeholders (whose cards are icons) dissolve. Web pages stay opaque to contact.
        if (placeholder) alpha = ((1f - t) / .14f).coerceIn(0f, 1f)
    }
}
