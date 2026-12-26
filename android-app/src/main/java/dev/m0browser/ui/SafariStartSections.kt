package dev.m0browser.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.m0browser.browser.core.TabInfoDto
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class StartSection(val title: String, val tag: String, val icon: ImageVector) {
    Home("起始页", "start_home", SafariIcons.Grid),
    Bookmarks("书签", "library", SafariIcons.Book),
    Reading("阅读列表", "reading", SafariIcons.Reading),
    History("历史记录", "history", SafariIcons.History),
}

/** Only normal start tabs have section state. The list holder saves positions, never
 * Activity references, drafts, URLs or copies of the history and bookmark rows. */
@Stable
internal class StartSections {
    private val current = mutableStateMapOf<String, StartSection>()

    operator fun get(tab: TabInfoDto?): StartSection =
        if (tab == null || tab.mode != 0u || tab.confirmedUrl.isNotBlank()) StartSection.Home
        else current[tab.tabId] ?: StartSection.Home

    fun select(tab: TabInfoDto?, section: StartSection) {
        if (tab != null && tab.mode == 0u && tab.confirmedUrl.isBlank()) current[tab.tabId] = section
    }

    fun track(tab: TabInfoDto) {
        if (tab.mode == 0u && tab.confirmedUrl.isBlank()) current.getOrPut(tab.tabId) { StartSection.Home }
    }

    fun prune(tabs: List<TabInfoDto>, discard: (String) -> Unit) {
        val retained = tabs.filter { it.mode == 0u && it.confirmedUrl.isBlank() }.mapTo(mutableSetOf()) { it.tabId }
        for (id in current.keys.toList()) if (id !in retained) {
            current.remove(id)
            discard(id)
        }
    }

    fun title(tab: TabInfoDto): String = when {
        tab.confirmedUrl.isNotBlank() -> tab.title.ifBlank { siteName(tab.confirmedUrl) }
        tab.loading -> "正在加载…"
        tab.mode == 1u -> "无痕浏览"
        else -> this[tab].title
    }

    companion object {
        val Saver = mapSaver(save = { pages: StartSections -> pages.current.mapValues { it.value.name } },
            restore = { saved -> StartSections().apply {
                for ((id, name) in saved) StartSection.entries.firstOrNull { it.name == name }?.let { current[id] = it }
            } })
    }
}

/** Keep the two lists on one track. Interruption can reverse the track, or finish
 * the shorter distance before bringing in a third list. Never stack three lists. */
@Stable
internal class SectionSlide(initial: StartSection) {
    var from by mutableStateOf(initial)
        private set
    var to by mutableStateOf(initial)
        private set
    private var progress by mutableFloatStateOf(0f)

    fun offset(page: StartSection): Float {
        val sign = if (to > from) 1f else -1f
        return (if (page == from) -progress else 1f - progress) * sign
    }

    private suspend fun land(end: Float, millis: Int) {
        val duration = (abs(end - progress) * millis).roundToInt().coerceAtLeast(1)
        animate(progress, end, animationSpec = tween(duration, easing = SafariMotion.section)) { value, _ ->
            progress = value
        }
        if (end == 1f) from = to else to = from
        progress = 0f
    }

    suspend fun moveTo(section: StartSection) {
        if (from != to && section != from && section != to) land(if (progress < .5f) 0f else 1f, 150)
        if (from == to) {
            if (section == from) return
            to = section
        }
        land(if (section == to) 1f else 0f, SafariMotion.sectionMs)
    }
}

@Composable
internal fun StartSectionPicker(section: StartSection, modifier: Modifier, onSelect: (StartSection) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val cursor = animateFloatAsState(section.ordinal.toFloat(), tween(SafariMotion.sectionMs, easing = SafariMotion.section),
        label = "start selection")
    Box(modifier.glass(3.dp).selectableGroup().testTag("start_sections")) {
        // One continuous selection, with fixed touch targets even while changing direction.
        Box(Modifier.matchParentSize()) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(1f / StartSection.entries.size).graphicsLayer {
                translationX = cursor.value * size.width * direction
            }.padding(4.dp).background(colors.background, CircleShape))
        }
        Row(Modifier.fillMaxWidth()) {
            StartSection.entries.forEach { item ->
                val source = remember { MutableInteractionSource() }
                val active = item == section
                val weight = animateFloatAsState(if (active) 1f else 0f, tween(145), label = "section icon")
                Box(Modifier.weight(1f).height(48.dp).testTag(item.tag)
                    .selectable(active, source, indication = null, role = Role.Tab, onClick = { onSelect(item) }),
                    contentAlignment = Alignment.Center) {
                    Icon(item.icon, item.title, Modifier.size(if (item == StartSection.Reading) 26.dp else 20.dp)
                        .pressFeedback(source, .88f).graphicsLayer {
                            alpha = .74f + .26f * weight.value
                            scaleX = .96f + .04f * weight.value
                            scaleY = scaleX
                        }, colors.onSurface)
                }
            }
        }
    }
}
