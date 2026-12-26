package dev.m0browser.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal object SafariIcons {
    private fun outline(name: String, path: String, stroke: Float = 1.65f): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }.build()

    val Download = outline("Download", "M12 3V16M6.5 10.5 12 16l5.5-5.5M4 20H20", 1.9f)
    val Page = outline("Page", "M4 4H20V12H4ZM4 16H20M4 20H14", 1.8f)
    val Mic = outline("Mic", "M8 6a4 4 0 0 1 8 0v5a4 4 0 0 1 -8 0ZM4.8 10.5v.5a7.2 7.2 0 0 0 14.4 0v-.5M12 18.3V22M8.7 22H15.3", 1.9f)
    val Reading = outline("Reading", "M10 12a4 4 0 1 1 -8 0a4 4 0 1 1 8 0M22 12a4 4 0 1 1 -8 0a4 4 0 1 1 8 0M10 12Q12 10.5 14 12M1 11H2M22 11H23", 1.7f)
    val Grid = outline("Grid", "M4.4 4.4h.1M12 4.4h.1M19.6 4.4h.1M4.4 12h.1M12 12h.1M19.6 12h.1M4.4 19.6h.1M12 19.6h.1M19.6 19.6h.1", 5.2f)
    val Shield = outline("Shield", "M12 2L21 5V11Q21 17 12 22Q3 17 3 11V5ZM12 2V22", 1.8f)
    val OpenApp = outline("OpenApp", "M11 4H6Q3 4 3 7V18Q3 21 6 21H17Q20 21 20 18V13M13 2.9H21V11M21 3L10 14", 1.95f)
    val ArrowDown = outline("ArrowDown", "M12 5V18M6.5 12.5 12 18l5.5-5.5", 2f)
    val Pause = outline("Pause", "M8 5V19M16 5V19", 3.1f)
    val Resume = outline("Resume", "M7 4L20 12L7 20Z", 2f)
    val File = outline("File", "M14 2H6Q4 2 4 4V20Q4 22 6 22H18Q20 22 20 20V8L14 2V8H20M8 13H16M8 17H13")
    val Back = outline("Back", "M15.8 3.3 7 12l8.8 8.7", 2f)
    val Forward = outline("Forward", "M8.2 3.3 17 12l-8.8 8.7", 2f)
    val Share = outline("Share", "M7.8 8H5.5Q3.8 8 3.8 9.8V20Q3.8 21.6 5.5 21.6H18.5Q20.2 21.6 20.2 20V9.8Q20.2 8 18.5 8H16.2 M12 14V1.8 M8.5 5.3 12 1.8l3.5 3.5")
    val Book = outline("Book", "M12 6.2Q7 3.3 1.7 5.4V20Q7 18 12 20.5Q17 18 22.3 20V5.4Q17 3.3 12 6.2V20.5")
    val Tabs = outline("Tabs", "M2 14.5V5Q2 2 5 2H14.5Q17.4 2 17.4 5V6.6M2 14.5Q2 17.4 5 17.4H6.6 M9.6 6.6H19Q22 6.6 22 9.6V19Q22 22 19 22H9.6Q6.6 22 6.6 19V9.6Q6.6 6.6 9.6 6.6Z")
    val Reload = outline("Reload", "M19 7A8.5 8.5 0 1 0 20.4 13M19.1 2V7.6H13.5", 1.9f)
    val Search = outline("Search", "M17 10a7 7 0 1 1 -14 0a7 7 0 1 1 14 0M15 15l6 6", 2f)
    val Lock = outline("Lock", "M7.5 10V7a4.5 4.5 0 0 1 9 0V10 M6.5 10H17.5Q19 10 19 12V19Q19 21 17 21H7Q5 21 5 19V12Q5 10 6.5 10Z M12 14V17", 2.05f)
    val Warning = outline("Warning", "M10.6 4.3Q12 2 13.4 4.3L22 19Q23 21 20.5 21H3.5Q1 21 2 19Z M12 9V14 M12 17.4V17.5", 2f)
    val Plus = outline("Plus", "M3 12H21M12 3V21", 1.9f)
    val Close = outline("Close", "M5 5L19 19M5 19L19 5", 2.2f)
    val Enter = outline("Enter", "M4 12H20M13 5L20 12L13 19", 2.2f)
    val Bookmark = outline("Bookmark", "M5.5 21V4.5Q5.5 2.5 7.5 2.5H16.5Q18.5 2.5 18.5 4.5V21L12 16.5Z")
    val History = outline("History", "M21.5 12A9.5 9.5 0 1 1 2.5 12A9.5 9.5 0 1 1 21.5 12M12 6.2V12L16 14.5")
    val Private = outline("Private", "M2 9Q2 6 5 7L10 8Q12 8.5 14 8L19 7Q22 6 22 9V12Q21.7 18 16 18Q14 18 12.8 15Q12 13.5 11.2 15Q10 18 8 18Q2.3 18 2 12Z M5.2 11.4Q7.3 10.7 9.3 12.8Q6.7 14 5.2 11.4Z M18.8 11.4Q16.7 10.7 14.7 12.8Q17.3 14 18.8 11.4Z", 1.45f)
    val Check = outline("Check", "M4 12L9.4 17.5L20 6.4", 2.3f)
    val Trash = outline("Trash", "M3 6H21M9 6V3H15V6M5.5 6L6.5 19Q6.6 21 8.5 21H15.5Q17.4 21 17.5 19L18.5 6M10 10V17M14 10V17")
    val Sliders = outline("Sliders", "M3 7H7M13 7H21M3 17H11M17 17H21M13 7a3 3 0 1 1 -6 0a3 3 0 1 1 6 0M17 17a3 3 0 1 1 -6 0a3 3 0 1 1 6 0")
    val Minus = outline("Minus", "M4 12H20", 2f)
    val More = outline("More", "M5 12H5.1M12 12H12.1M19 12H19.1", 3.2f)
}

@Composable
internal fun GlyphButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 23.dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(48.dp), interactionSource = interaction) {
        Icon(icon, label, Modifier.size(size).pressFeedback(interaction, .84f), tint = LocalContentColor.current)
    }
}
