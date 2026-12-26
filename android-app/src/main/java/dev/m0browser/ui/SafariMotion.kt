package dev.m0browser.ui

import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

internal object SafariMotion {
    val settle = CubicBezierEasing(.2f, .8f, .23f, 1f)
    val edit = CubicBezierEasing(.22f, .38f, .25f, 1f)
    val travel = CubicBezierEasing(.25f, .08f, .16f, 1f)
    val collapse = CubicBezierEasing(.31f, .06f, .26f, 1f)
    val section = CubicBezierEasing(.24f, .50f, .20f, 1f)
    const val sectionMs = 260
    const val chromeMs = 220
    const val overviewMs = 320

    // A single handoff point keeps the two bottom bars from appearing on top of each other.
    private const val handoff = .23f
    fun hideControls(t: Float) = (t / handoff).coerceIn(0f, 1f)
    fun showOverview(t: Float) = ((t - handoff) / (1f - handoff)).coerceIn(0f, 1f)
}

/** Fade the face and its shadow together. Reserve room inside the compositing layer only,
 * keeping the original control bounds and hit targets. Per-draw alpha exposes the shadow's
 * interior through the translucent glass, while a tightly bounded layer cuts off its edges. */
internal fun Modifier.glassLayer(transform: GraphicsLayerScope.() -> Unit): Modifier {
    val outset = 16.dp
    return layout { measurable, constraints ->
        val pad = outset.roundToPx()
        val extra = pad * 2
        val layer = measurable.measure(constraints.offset(extra, extra))
        layout(layer.width - extra, layer.height - extra) { layer.place(-pad, -pad) }
    }.graphicsLayer(transform).padding(outset)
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

/** Accumulate real scroll distance. Tiny reversals don't flip the entire bar mid-fling. */
@Composable
internal fun rememberBarCollapse(view: WebView?, page: String, enabled: Boolean, paused: Boolean): MutableFloatState {
    val fraction = remember(view, page, enabled) { mutableFloatStateOf(0f) }
    val distance = with(LocalDensity.current) { 64.dp.toPx() }
    DisposableEffect(view, enabled, paused, fraction, distance) {
        if (view != null && enabled && !paused) {
            var previousHeight = view.height
            var noise = 0f
            view.setOnScrollChangeListener { source, _, y, _, old ->
                val gain = source.height - previousHeight
                previousHeight = source.height
                // At the very end Chromium clamps scrollY when the viewport grows.
                if (fraction.floatValue > 0f && gain > 0 && old - y in 1..(gain + 1) &&
                    y > 0 && !source.canScrollVertically(1)) return@setOnScrollChangeListener
                if (y <= 0) {
                    noise = 0f
                    fraction.floatValue = 0f
                } else {
                    val delta = (y - old).toFloat()
                    if (delta * noise < 0f) noise = 0f
                    noise += delta
                    if (kotlin.math.abs(noise) >= distance / 12f) {
                        val travel = if (noise > 0f) distance else distance * .72f
                        fraction.floatValue = (fraction.floatValue + noise / travel).coerceIn(0f, 1f)
                        noise = 0f
                    }
                }
            }
        }
        onDispose { view?.setOnScrollChangeListener(null) }
    }
    val target = fraction.floatValue
    LaunchedEffect(fraction, target) {
        if (target > 0f && target < 1f) {
            delay(130)
            fraction.floatValue = if (target < .5f) 0f else 1f
        }
    }
    return fraction
}

/** All inputs drive the same page geometry. Gestures take over directly, then release
 * from the last displayed position and velocity. A cancelled spread never selects a tab. */
@Stable
internal class OverviewMotion(initiallyOpen: Boolean) {
    // A hardware Back can arrive in the same frame as the first MOVE. Compose's
    // BackHandler has not seen the new dragging state yet. Leave ordinary Back to the host.
    val gestureBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = finish()
    }
    val progress = mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
    var dragging by mutableStateOf(false)
        private set
    var spreadId by mutableStateOf<String?>(null)
        private set
    var release by mutableIntStateOf(0)
        private set
    private var speed = 0f
    private var fromGesture = false

    fun begin(card: String? = null) {
        gestureBack.isEnabled = true
        dragging = true
        spreadId = card
    }

    fun drag(fraction: Float) {
        if (dragging) progress.floatValue = fraction.coerceIn(0f, 1f)
    }

    fun finish(velocity: Float = 0f) {
        if (!dragging) return
        dragging = false
        speed = velocity
        fromGesture = true
        // An entire gesture can arrive between two frames.
        release++
    }

    suspend fun settle(open: Boolean) {
        if (dragging) return
        gestureBack.isEnabled = false
        val end = if (open) 1f else 0f
        val start = progress.floatValue
        val manual = fromGesture
        fromGesture = false
        if (start != end) {
            val spec = if (manual) spring<Float>(dampingRatio = 1f, stiffness = 525f, visibilityThreshold = .001f)
                else tween<Float>(if (open) SafariMotion.overviewMs else 295, easing = SafariMotion.travel)
            val velocity = if (manual && speed * (end - start) > 0f) speed.coerceIn(-5f, 5f) else 0f
            animate(start, end, initialVelocity = velocity, animationSpec = spec) { value, _ ->
                if (!dragging) progress.floatValue = value.coerceIn(0f, 1f)
            }
        }
        if (!dragging) {
            progress.floatValue = end
            spreadId = null
        }
    }
}

/** Observe the capsule from the common stationary parent. Transparent gaps in the bar
 * belong to the underlying document. Only take over after an upward drag crosses slop. */
internal fun Modifier.liftToOverview(lift: OverviewMotion, address: State<Rect>, enabled: Boolean,
    onOpen: () -> Unit): Modifier = pointerInput(lift, enabled) {
    if (!enabled) return@pointerInput
    val distance = 242.dp.toPx()
    val slop = viewConfiguration.touchSlop
    val pass = PointerEventPass.Initial
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
        if (!address.value.contains(down.position) || lift.dragging) return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var started = false
        try {
            while (true) {
                val event = awaitPointerEvent(pass)
                val change = event.changes.singleOrNull() ?: break
                if (change.isConsumed || (started && !lift.dragging)) break
                val delta = down.position - change.position
                if (!started) {
                    if (!change.pressed || delta.y < -slop || kotlin.math.abs(delta.x) > maxOf(delta.y, slop)) break
                    if (delta.y <= slop) continue
                    lift.begin()
                    started = true
                }
                tracker.addPosition(change.uptimeMillis, change.position)
                change.consume()
                val amount = ((delta.y - slop) / distance).coerceIn(0f, .92f)
                lift.drag(amount)
                if (!change.pressed) {
                    val speed = tracker.calculateVelocity().y
                    val commit = event.type == PointerEventType.Release &&
                        (amount > .34f || (amount > .09f && speed < -720.dp.toPx()))
                    lift.finish(-speed / distance)
                    if (commit) onOpen()
                    break
                }
            }
        } finally {
            if (started) lift.finish()
        }
    }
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
internal class OverviewSession(privateMode: Boolean, viewport: State<Rect>, val motion: OverviewMotion) {
    val pageBounds by viewport
    var privateGroup by mutableStateOf(privateMode)
    var canSpread = false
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
