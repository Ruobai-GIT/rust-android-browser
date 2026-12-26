package dev.m0browser.ui

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.sin

internal enum class StartSection(val title: String, val tag: String, val icon: ImageVector) {
    Home("起始页", "start_home", SafariIcons.Grid),
    Bookmarks("书签", "library", SafariIcons.Book),
    Reading("阅读列表", "reading", SafariIcons.Reading),
    History("历史记录", "history", SafariIcons.History),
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
                val stretch = sin(cursor.value * Math.PI).toFloat()
                scaleX = 1f + .075f * stretch * stretch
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
