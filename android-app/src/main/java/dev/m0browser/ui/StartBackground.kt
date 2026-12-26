package dev.m0browser.ui

import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

@Stable
internal class StartPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("start_page", Context.MODE_PRIVATE)
    var favorites by mutableStateOf(prefs.getBoolean("favorites", true))
    var frequent by mutableStateOf(prefs.getBoolean("frequent", true))
    var recent by mutableStateOf(prefs.getBoolean("recent", true))
    var suggestions by mutableStateOf(prefs.getBoolean("suggestions", true))
    var wallpaper by mutableStateOf(prefs.getString("wallpaper", "plain") ?: "plain")
    var intro by mutableStateOf(prefs.getBoolean("intro", true))
    var privacy by mutableStateOf(prefs.getBoolean("privacy", true))

    fun save() {
        prefs.edit().putBoolean("favorites", favorites).putBoolean("frequent", frequent)
            .putBoolean("recent", recent).putBoolean("suggestions", suggestions)
            .putBoolean("intro", intro).putBoolean("privacy", privacy)
            .putString("wallpaper", wallpaper).apply()
    }
}

@Composable
internal fun StartSettings(prefs: StartPreferences, onDone: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    fun setBackground(value: String) {
        val previous = prefs.wallpaper
        prefs.wallpaper = value
        prefs.save()
        if (previous.startsWith("content:") && value != previous) {
            runCatching { resolver.releasePersistableUriPermission(Uri.parse(previous), read) }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                resolver.takePersistableUriPermission(uri, read)
                setBackground(uri.toString())
            } catch (_: SecurityException) {
                Toast.makeText(context, "无法读取所选图片，请重新选择", Toast.LENGTH_SHORT).show()
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("编辑起始页", fontWeight = FontWeight.Bold, fontSize = 22.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onDone) { Text("完成", fontSize = 17.sp) }
        }
        SettingToggle("自定起始页提示", prefs.intro) { prefs.intro = it; prefs.save() }
        SettingToggle("个人收藏", prefs.favorites) { prefs.favorites = it; prefs.save() }
        AnimatedVisibility(visible = prefs.favorites, modifier = Modifier.blockWhen(!prefs.favorites),
            enter = fadeIn(tween(135)) + expandVertically(tween(200, easing = SafariMotion.settle)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(170, easing = SafariMotion.settle))) {
            SettingToggle("显示推荐网站", prefs.suggestions) { prefs.suggestions = it; prefs.save() }
        }
        SettingToggle("隐私报告", prefs.privacy) { prefs.privacy = it; prefs.save() }
        SettingToggle("经常访问", prefs.frequent) { prefs.frequent = it; prefs.save() }
        SettingToggle("最近访问", prefs.recent) { prefs.recent = it; prefs.save() }
        Text("背景", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            listOf("lake" to "山湖", "plain" to "纯色", "photo" to "选取照片").forEach { (key, name) ->
                val chosen = if (key == "photo") prefs.wallpaper.startsWith("content:") else key == prefs.wallpaper
                Column(Modifier.weight(1f).safariTap {
                    if (key == "photo") picker.launch(arrayOf("image/*")) else setBackground(key)
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                    val colors = MaterialTheme.colorScheme
                    val brush = if (key == "lake") Brush.verticalGradient(listOf(Color(0xFFA4D3FA), Color(0xFFFFCAA4), Color(0xFF195F97)))
                        else Brush.linearGradient(listOf(colors.surfaceVariant, colors.background))
                    Box(Modifier.size(54.dp).background(brush, CircleShape), contentAlignment = Alignment.Center) {
                        if (chosen) Icon(SafariIcons.Check, "已选中", tint = if (key == "lake") Color.Black else colors.primary)
                        else if (key == "photo") Icon(SafariIcons.Plus, null)
                    }
                    Text(name, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(label: String, value: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(value, role = Role.Switch, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 17.sp, modifier = Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = null)
    }
}

/** One decode per visible wallpaper. All start-page cards share the same immutable image. */
@Composable
internal fun rememberWallpaper(wallpaper: String, visible: Boolean): ImageBitmap? {
    if (!visible || !wallpaper.startsWith("content:")) return null
    val resolver = LocalContext.current.applicationContext.contentResolver
    return key(wallpaper) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) {
                try {
                    val source = ImageDecoder.createSource(resolver, Uri.parse(wallpaper))
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val scale = minOf(1f, 2048f / maxOf(info.size.width, info.size.height))
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                    }.asImageBitmap()
                } catch (_: Exception) { null }
            }
        }.value
    }
}

@Composable
internal fun StartBackground(wallpaper: String, photo: ImageBitmap?, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    Box(modifier.background(MaterialTheme.colorScheme.background)) {
        when {
            wallpaper == "plain" -> Unit
            wallpaper.startsWith("content:") -> {
                photo?.let {
                    Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    val tint = if (dark) Color.Black else Color.White
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint.copy(.78f), tint.copy(.04f)))))
                }
            }
            else -> LakeWallpaper(dark)
        }
    }
}

/** Layered ridges share a horizon. Paths stay cached while the page scrolls or the keyboard animates. */
@Composable
private fun LakeWallpaper(dark: Boolean) {
    Box(Modifier.fillMaxSize().drawWithCache {
        val w = size.width
        val h = size.height
        val sky = Brush.verticalGradient(
            if (dark) listOf(Color(0xFF0A1228), Color(0xFF24325D), Color(0xFF646095), Color(0xFF232F59))
            else listOf(Color(0xFFB9DAFF), Color(0xFFDCEFFF), Color(0xFFFFE4D0), Color(0xFFB8D5EB)),
            endY = h * .72f,
        )
        val water = Brush.verticalGradient(
            if (dark) listOf(Color(0xFF474675), Color(0xFF172750), Color(0xFF091328))
            else listOf(Color(0xFF9EC8E4), Color(0xFF5EA7D4), Color(0xFF235CA1)),
            startY = h * .63f,
        )
        val sun = Offset(w * .69f, h * .456f)
        val halo = Brush.radialGradient(listOf(Color(0xFFFFDAB3).copy(if (dark) .18f else .84f), Color.Transparent), sun, w * .52f)
        val random = Random(32)
        fun ridge(vararg heights: Float): Path = Path().apply {
            moveTo(0f, .77f * h)
            val dx = w / (heights.size - 1)
            for (i in 0 until heights.lastIndex) {
                for (j in 0..11) {
                    val fraction = j / 12f
                    val y = heights[i] + fraction * (heights[i + 1] - heights[i])
                    lineTo((i + fraction) * dx, h * y + w * .005f * random.nextFloat())
                }
            }
            lineTo(w, h * heights.last())
            lineTo(w, h * .77f)
            close()
        }
        val far = ridge(.48f, .496f, .47f, .5f, .525f, .517f, .47f, .445f, .48f, .502f, .515f, .496f, .47f, .50f)
        val middle = ridge(.493f, .528f, .535f, .505f, .557f, .575f, .56f, .537f, .545f, .519f, .511f, .474f, .456f)
        val near = ridge(.498f, .53f, .54f, .58f, .593f, .606f, .595f, .57f, .575f, .536f, .51f)
        val coast = ridge(.555f, .59f, .595f, .613f, .627f, .644f, .632f, .616f, .597f, .592f, .572f)
        val ripples = Path().apply {
            repeat(88) {
                val y = h * (.635f + .32f * random.nextFloat())
                val x = w * random.nextFloat()
                moveTo(x, y)
                lineTo(x + w * .1f * random.nextFloat(), y)
            }
        }
        val stars = List(58) { Offset(random.nextFloat() * w, random.nextFloat() * h * .45f) }
        onDrawBehind {
            drawRect(sky)
            drawRect(halo)
            if (dark) stars.forEach { drawCircle(Color.White.copy(.52f), .65.dp.toPx(), it) }
            drawCircle(if (dark) Color(0xFFD4E6FF) else Color(0xFFFFFAE1), size.minDimension * .078f, sun)
            drawPath(far, if (dark) Color(0xFF474D7E) else Color(0xFFACBDE3))
            drawPath(middle, if (dark) Color(0xFF303961) else Color(0xFF7499CD))
            drawPath(near, if (dark) Color(0xFF202952) else Color(0xFF477DB5))
            drawPath(coast, if (dark) Color(0xFF111B3D) else Color(0xFF215986))
            drawRect(water, topLeft = Offset(0f, h * .635f))
            drawPath(ripples, Color.White.copy(.20f), style = Stroke(width = .65.dp.toPx()))
            val boat = Path().apply {
                moveTo(.652f * w, .716f * h)
                lineTo(.697f * w, .716f * h)
                lineTo(.697f * w, .674f * h)
                close()
                moveTo(.705f * w, .716f * h)
                lineTo(.705f * w, .683f * h)
                lineTo(.732f * w, .716f * h)
                close()
                moveTo(.64f * w, .721f * h)
                lineTo(.738f * w, .721f * h)
                lineTo(.723f * w, .727f * h)
                lineTo(.656f * w, .727f * h)
                close()
            }
            drawPath(boat, Color.White.copy(if (dark) .79f else .98f))
        }
    })
}
