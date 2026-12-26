package dev.m0browser.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.DownloadOffer
import dev.m0browser.browser.download.*
import dev.m0browser.browser.download.DownloadState.*
import kotlinx.coroutines.launch
import java.util.Locale

private fun String.hint(max: Int) = if (length > max) take(max - 1) + "…" else this

private fun bytes(value: Long): String {
    if (value < 0) return "大小未知"
    if (value < 1024) return "$value B"
    var n = value.toDouble()
    var i = 0
    while (n >= 1024 && i < 4) { n /= 1024; i++ }
    return String.format(Locale.ROOT, if (n >= 100) "%.0f %s" else "%.1f %s", n, listOf("B", "KB", "MB", "GB", "TB")[i])
}

private fun eta(p: DownloadProgress): String? {
    if (p.total <= p.bytes || p.bytesPerSecond <= 0) return null
    val seconds = 1 + (p.total - p.bytes - 1) / p.bytesPerSecond
    return when {
        seconds < 60 -> "约 $seconds 秒"
        seconds < 3600 -> "约 ${(seconds + 59) / 60} 分钟"
        else -> "约 ${(seconds + 3599) / 3600} 小时"
    }
}

@Composable
private fun visibleDownloads(state: BrowserUiState, model: BrowserViewModel): List<DownloadItem> {
    val rows by model.downloads.items.collectAsState()
    val tab = state.selectedTab ?: return emptyList()
    val session = if (tab.mode == 1u) model.profileController.sessionIdForTab(tab.tabId) ?: return emptyList() else null
    return rows.filter { it.session == session }
}

@Composable
internal fun DownloadShortcut(state: BrowserUiState, model: BrowserViewModel, modifier: Modifier, fallback: @Composable () -> Unit) {
    val rows = visibleDownloads(state, model)
    val active = rows.firstOrNull { it.active } ?: rows.firstOrNull { it.state != Completed }
    val colors = MaterialTheme.colorScheme
    val fraction = animateFloatAsState(active?.progress?.fraction ?: if (active == null) 1f else .06f,
        tween(260, easing = SafariMotion.settle), label = "download progress")
    val tint by animateColorAsState(if (active?.state == Failed) colors.error else colors.primary,
        tween(150), label = "download status")
    val action = updateTransition(rows.isNotEmpty(), label = "address action")
    val switching = action.isRunning || action.currentState != action.targetState
    action.AnimatedContent(modifier = modifier.blockWhen(switching), transitionSpec = {
        (fadeIn(tween(140, 45)) + scaleIn(tween(200, easing = SafariMotion.settle), initialScale = .72f)) togetherWith
            (fadeOut(tween(85)) + scaleOut(tween(125), targetScale = .8f))
    }) { show ->
        if (!show) Box(Modifier.fillMaxSize().blockWhen(rows.isNotEmpty()), contentAlignment = Alignment.Center) { fallback() }
        else Box(Modifier.fillMaxSize().blockWhen(rows.isEmpty()).clip(CircleShape).testTag("download_shortcut").semantics { contentDescription = "下载项目" }
            .safariTap(onClick = model::openDownloads), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(24.dp)) {
                val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint.copy(.22f), style = stroke)
                drawArc(tint, -90f, 360f * fraction.value.coerceAtLeast(.04f), false, style = stroke)
            }
            AnimatedContent(active?.state, transitionSpec = {
                (fadeIn(tween(135, 45)) + scaleIn(tween(185, easing = SafariMotion.settle), initialScale = .7f)) togetherWith
                    fadeOut(tween(80))
            }, label = "download glyph") { status ->
                Icon(when (status) {
                    Paused, Pausing -> SafariIcons.Pause
                    Failed -> SafariIcons.Warning
                    else -> SafariIcons.ArrowDown
                }, null, Modifier.size(17.dp), tint)
            }
        }
    }
}

@Composable
private fun Threads(count: Int, change: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("并发线程", Modifier.weight(1f), fontSize = 16.sp)
        CompositionLocalProvider(LocalContentColor provides colors.primary) {
            GlyphButton(SafariIcons.Minus, "减少线程", Modifier.testTag("download_minus"), count > 1, 18.dp) { change(count - 1) }
            AnimatedContent(count, transitionSpec = {
                val sign = if (targetState > initialState) 1 else -1
                (slideInVertically(tween(180, easing = SafariMotion.settle)) { sign * it / 2 } + fadeIn(tween(110))) togetherWith
                    (slideOutVertically(tween(100)) { -sign * it / 2 } + fadeOut(tween(85)))
            }, label = "threads") {
                Text("$it", Modifier.width(32.dp).testTag("download_count"), color = colors.onSurface,
                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            }
            GlyphButton(SafariIcons.Plus, "增加线程", Modifier.testTag("download_plus"), count < MAX_THREADS, 18.dp) { change(count + 1) }
        }
    }
}

@Composable
private fun NotificationOption() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val permission = Manifest.permission.POST_NOTIFICATIONS
    var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        granted = result
        if (!result) Toast.makeText(context, "仍可在下载项目中查看进度", Toast.LENGTH_SHORT).show()
    }
    AnimatedVisibility(!granted, enter = fadeIn(), exit = fadeOut() + shrinkVertically()) {
        TextButton(onClick = { request.launch(permission) }) { Text("在通知栏显示下载进度", fontSize = 15.sp) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadPrompt(offer: DownloadOffer, model: BrowserViewModel) {
    val colors = MaterialTheme.colorScheme
    val request = offer.request
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val preferred by model.downloads.threads.collectAsState()
    var count by remember { mutableStateOf<Int?>(null) }
    var closing by remember { mutableStateOf(false) }
    fun close(save: Boolean) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheet.hide()
                if (!sheet.isVisible && model.uiState.value.downloadOffer === offer) {
                    if (!save || !model.confirmDownload(offer, count ?: preferred)) model.dismissDownloadOffer()
                }
            } finally { closing = false }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!closing) model.dismissDownloadOffer() }, sheetState = sheet,
        containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .testTag("download_prompt"), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(52.dp).background(colors.primary.copy(.11f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(SafariIcons.Download, null, Modifier.size(28.dp), colors.primary)
            }
            Text(request.name, Modifier.padding(top = 13.dp), color = colors.onSurface, fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Text("${request.source}  ·  ${bytes(request.sizeHint)}", Modifier.padding(vertical = 6.dp),
                fontSize = 14.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            if (request.insecure) Text("HTTP 明文连接，请确认来源可信", fontSize = 14.sp, color = colors.error)
            Surface(Modifier.padding(top = 16.dp), shape = RoundedCornerShape(17.dp), color = colors.surface) {
                Threads(count ?: preferred) { count = it }
            }
            Text(if (request.session != null) "关闭本次无痕会话会取消未完成的下载。已保存的文件仍会留在系统下载目录。"
                else "将保存到系统下载目录。服务器不支持分段时会自动使用单线程。",
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 10.dp), color = colors.onSurfaceVariant, fontSize = 14.sp)
            NotificationOption()
            Row(Modifier.padding(top = 6.dp, bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = { close(false) }, enabled = !closing,
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.surfaceVariant, contentColor = colors.onSurface),
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("download_decline")) { Text("取消", fontSize = 17.sp) }
                Button(onClick = { close(true) }, enabled = !closing,
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("download_confirm")) { Text("下载", fontSize = 17.sp) }
            }
        }
    }
}

@Composable
internal fun DownloadPanel(state: BrowserUiState, model: BrowserViewModel, onDismiss: () -> Unit) {
    val rows = visibleDownloads(state, model)
    val privateMode = state.selectedTab?.mode == 1u
    val manager = model.downloads
    val preferred by manager.threads.collectAsState()
    val colors = MaterialTheme.colorScheme
    var settings by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().fillMaxHeight(.78f).testTag("downloads_panel")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (privateMode) "无痕下载" else "下载项目", Modifier.weight(1f).padding(start = 6.dp), fontSize = 23.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!privateMode) CompositionLocalProvider(LocalContentColor provides colors.primary) {
                GlyphButton(SafariIcons.Sliders, "下载设置", Modifier.testTag("download_settings"), size = 21.dp) { settings = !settings }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("download_done")) {
                Text("完成", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (settings && !privateMode) item(key = "settings") {
                Column(Modifier.animateItem().background(colors.surface, RoundedCornerShape(18.dp)).padding(vertical = 4.dp)) {
                    Threads(preferred, manager::setThreads)
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    Text("适用于新下载。小文件或不支持分段的网站会自动减少线程。",
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = colors.onSurfaceVariant, fontSize = 14.sp)
                    Box(Modifier.padding(start = 8.dp)) { NotificationOption() }
                }
            }
            if (rows.isEmpty()) item(key = "empty") {
                Column(Modifier.animateItem().fillParentMaxWidth().fillParentMaxHeight(.60f),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Box(Modifier.size(70.dp).background(colors.primary.copy(.09f), CircleShape), contentAlignment = Alignment.Center) {
                        Icon(SafariIcons.Download, null, Modifier.size(32.dp), colors.primary)
                    }
                    Text("还没有下载项目", Modifier.padding(top = 15.dp), fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    Text("在网页中点按下载链接，确认后即可在这里查看进度。", Modifier.padding(horizontal = 36.dp, vertical = 8.dp),
                        fontSize = 15.sp, textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                }
            }
            items(rows, key = { it.id }) { item ->
                Box(Modifier.animateItem(placementSpec = spring(dampingRatio = .93f, stiffness = 450f))) {
                    DownloadRow(item, manager) { confirm = item.id }
                }
            }
        }
        HorizontalDivider()
        Text(if (privateMode) "会话结束后清除记录并取消未完成的任务，已下载的文件会保留。"
            else "文件保存在系统下载目录。左滑移除记录会保留文件。",
            Modifier.padding(horizontal = 20.dp, vertical = 14.dp), color = colors.onSurfaceVariant, fontSize = 14.sp)
    }
    rows.find { it.id == confirm && it.state != Completed && it.state != Saving }?.let { item ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("取消下载？") },
            text = { Text("将移除“${item.name.hint(52)}”的未完成数据。") },
            confirmButton = { TextButton(onClick = { manager.remove(item.id); confirm = null },
                modifier = Modifier.testTag("download_stop_confirm")) { Text("取消下载", color = colors.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("保留任务") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadRow(item: DownloadItem, manager: BrowserDownloads, cancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(19.dp)
    val context = LocalContext.current
    val completed = item.state == Completed
    val remove by rememberUpdatedState { if (completed) manager.remove(item.id) else cancel() }
    val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
        if (value == SwipeToDismissBoxValue.EndToStart) remove()
        false
    })
    SwipeToDismissBox(state = swipe, modifier = Modifier.clip(shape).testTag("download_row"),
        enableDismissFromStartToEnd = false, enableDismissFromEndToStart = completed,
        backgroundContent = {
            // Keep the destructive background inside the card's antialiased edge while at rest.
            Box(Modifier.fillMaxSize().padding(1.dp).clip(shape).background(colors.error).padding(end = 20.dp), contentAlignment = Alignment.CenterEnd) {
                Icon(SafariIcons.Trash, null, Modifier.size(21.dp), colors.onError)
            }
        }) {
        Column(Modifier.fillMaxWidth().background(colors.surface).padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp)
            .animateContentSize(tween(185, easing = SafariMotion.settle))) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val open = if (completed) Modifier.safariTap("打开文件") { openFile(context, item) } else Modifier
                Row(Modifier.weight(1f).then(open).heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    Box(Modifier.size(38.dp).background(colors.primary.copy(.1f), RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(if (completed) SafariIcons.File else SafariIcons.Download, null, Modifier.size(21.dp), colors.primary)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(item.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val p = item.progress
                        val label = when (item.state) {
                            Queued -> "等待下载"
                            Pausing -> "正在暂停"
                            Paused -> if (p.resumable) "已暂停 · ${bytes(p.bytes)}" else "已暂停 · 继续时重新下载"
                            Running -> if (p.total < 0) bytes(p.bytes) else "${bytes(p.bytes)} / ${bytes(p.total)}"
                            Saving -> "正在保存"
                            Completed -> "${bytes(p.bytes)} · 已完成"
                            Failed -> item.error ?: "下载中断"
                            Cancelling -> "正在取消"
                        }
                        Text(label, Modifier.padding(top = 2.dp), fontSize = 13.sp,
                            color = if (item.state == Failed) colors.error else colors.onSurfaceVariant)
                    }
                }
                CompositionLocalProvider(LocalContentColor provides colors.primary) {
                    when (item.state) {
                        Running, Queued -> GlyphButton(SafariIcons.Pause, "暂停下载", Modifier.testTag("download_pause"),
                            size = 18.dp) { manager.pause(item.id) }
                        Paused, Failed -> GlyphButton(if (item.state == Failed) SafariIcons.Reload else SafariIcons.Resume,
                            if (item.state == Failed) "重试下载" else "继续下载", Modifier.testTag("download_resume"),
                            size = 20.dp) { manager.resume(item.id) }
                        else -> Unit
                    }
                }
                if (item.state != Saving) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                    GlyphButton(if (completed) SafariIcons.Trash else SafariIcons.Close, if (completed) "移除记录" else "取消下载",
                        Modifier.testTag("download_remove"), size = 17.dp, onClick = remove)
                }
            }
            if (!completed && item.state != Failed) ProgressDetail(item)
        }
    }
}

@Composable
private fun ProgressDetail(item: DownloadItem) {
    val colors = MaterialTheme.colorScheme
    val p = item.progress
    val fraction = p.fraction
    val progress = animateFloatAsState(fraction ?: 0f, tween(280, easing = SafariMotion.settle), label = "file bytes")
    Column(Modifier.padding(top = 10.dp, end = 10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        val bar = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
        if (fraction == null && item.state == Running) LinearProgressIndicator(bar, trackColor = colors.surfaceVariant)
        else LinearProgressIndicator(progress = { progress.value }, modifier = bar, trackColor = colors.surfaceVariant)
        if (item.state == Running) Row(verticalAlignment = Alignment.CenterVertically) {
            val info = listOfNotNull(if (p.lanes > 0) "${p.lanes} 线程" else "连接中",
                if (p.bytesPerSecond > 0) "${bytes(p.bytesPerSecond)}/秒" else null, eta(p)).joinToString("  ·  ")
            Text(info, Modifier.weight(1f), color = colors.onSurfaceVariant, fontSize = 13.sp)
            if (fraction != null) Text("${(fraction * 100).toInt()}%", color = colors.primary, fontSize = 13.sp)
        }
    }
}

private fun openFile(context: Context, item: DownloadItem) {
    val uri = item.uri ?: return
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, item.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (_: RuntimeException) {
        Toast.makeText(context, "请在系统下载目录中查看该文件", Toast.LENGTH_SHORT).show()
    }
}
