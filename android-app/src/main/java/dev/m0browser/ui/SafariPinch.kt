package dev.m0browser.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import dev.m0browser.BrowserViewModel

/** Measure both contacts in stationary window coordinates. A zoomed WebView owns the
 * entire pinch, even if it reaches minimum zoom part way through. For a fresh pinch
 * at the minimum, wait for the direction before cancelling native touch handling. */
@Composable
@Suppress("DEPRECATION") // WebView.canZoomOut is a capability check without changing scale.
internal fun Modifier.overviewPinch(
    motion: OverviewMotion, model: BrowserViewModel, session: OverviewSession?, viewport: State<Rect>,
    controls: IntState, enabled: Boolean, placeholder: Boolean,
): Modifier {
    val grid by rememberUpdatedState(session)
    val allowed by rememberUpdatedState(enabled)
    val startPage by rememberUpdatedState(placeholder)
    return pointerInput(motion, model) {
        val slop = viewConfiguration.touchSlop
        val minSpan = 28.dp.toPx()
        val pass = PointerEventPass.Initial
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            if (down.type != PointerType.Touch || !allowed || motion.dragging) return@awaitEachGesture
            val origin = model.uiState.value
            val opening = !origin.showTabsPanel
            if (motion.progress.floatValue != (if (opening) 0f else 1f)) return@awaitEachGesture
            val overview = grid
            val original = origin.selectedTab
            // Keep the full screen for the animation, but exclude both floating controls
            // and system gestures from two-finger starts.
            val pageArea = viewport.value.let { it.copy(bottom = it.bottom - controls.intValue) }
            if (opening && (original == null || !pageArea.contains(down.position))) return@awaitEachGesture
            var event = awaitPointerEvent(pass)
            while (event.changes.size == 1) {
                val finger = event.changes.first()
                if (!finger.pressed || (finger.position - down.position).getDistance() > slop) return@awaitEachGesture
                event = awaitPointerEvent(pass)
            }
            if (event.changes.size != 2 || event.changes.any { !it.pressed || it.type != PointerType.Touch }) {
                return@awaitEachGesture
            }
            val a = event.changes[0].position
            val b = event.changes[1].position
            val center = (a + b) / 2f
            val span = (a - b).getDistance()
            val group = overview?.privateGroup
            val card = if (opening) null else overview?.tiles?.entries?.firstOrNull { (_, rect) ->
                rect.contains(center) && rect.inflate(slop).contains(a) && rect.inflate(slop).contains(b) &&
                    overview.gridBounds.contains(center)
            }?.key
            if (opening && (!pageArea.contains(b) || !pageArea.contains(a) ||
                    (!startPage && model.selectedView()?.webView?.canZoomOut() == true))) return@awaitEachGesture
            fun valid(): Boolean {
                val state = model.uiState.value
                val current = state.selectedTab
                if (!allowed || state.showTabsPanel == opening || current?.tabId != original?.tabId ||
                    current?.navSeq != original?.navSeq || state.panel != null || state.appLink != null ||
                    state.downloadOffer != null) return false
                return if (opening) true else card != null && grid === overview && overview != null &&
                    overview.canSpread && overview.privateGroup == group && overview.closingId == null && !overview.adding &&
                    overview.tiles.containsKey(card) && state.tabs.any { it.tabId == card && (it.mode == 1u) == group }
            }
            // Do not forward two simultaneous taps to adjacent cards, links or close buttons.
            var owned = !opening || startPage
            var cancelled = span < minSpan || !valid()
            var tracking = false
            val travel = if (opening) (span * .64f).coerceAtLeast(58.dp.toPx())
                else (span * 1.18f).coerceIn(92.dp.toPx(), 195.dp.toPx())
            val tracker = VelocityTracker()
            var amount = 0f
            try {
                while (true) {
                    val changes = event.changes
                    val fingers = changes.count { it.pressed }
                    if (changes.size > 2 || !valid() || (tracking && !motion.dragging)) cancelled = true
                    if (!cancelled && fingers == 2) {
                        val distance = (changes[0].position - changes[1].position).getDistance()
                        val delta = if (opening) span - distance else distance - span
                        if (!tracking && delta < -slop) {
                            if (!owned) return@awaitEachGesture // a normal zoom-in on the document
                            cancelled = true
                        } else if (tracking || delta > slop) {
                            if (!tracking) {
                                tracking = true
                                owned = true
                                motion.begin(card)
                            }
                            amount = ((delta - slop) / travel).coerceIn(0f, .97f)
                            val position = if (opening) amount else 1f - amount
                            motion.drag(position)
                            tracker.addPosition(changes.first().uptimeMillis, Offset(position * travel, 0f))
                        }
                    }
                    if (owned) changes.forEach { it.consume() }
                    if (tracking && (cancelled || fingers < 2)) {
                        val released = !cancelled && fingers == 1 && event.type == PointerEventType.Release
                        tracker.addPosition(changes.first().uptimeMillis, Offset(motion.progress.floatValue * travel, 0f))
                        val speed = tracker.calculateVelocity().x / travel
                        val forward = if (opening) speed else -speed
                        val commit = released && (amount >= .42f || (amount > .16f && forward > 2.2f)) &&
                            (forward > -2.5f || amount >= .75f)
                        motion.finish(if (released) speed else 0f)
                        tracking = false
                        if (commit) {
                            if (opening) model.toggleTabsPanel(true)
                            else if (card != null && (card == original?.tabId || model.selectTab(card))) model.toggleTabsPanel(false)
                        }
                        cancelled = true
                    }
                    if (fingers < 2) cancelled = true
                    if (fingers == 0 || (!owned && cancelled)) break
                    event = awaitPointerEvent(pass)
                }
            } finally {
                if (tracking) motion.finish()
            }
        }
    }
}
