package dev.m0browser.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.AppLinkOffer
import dev.m0browser.browser.AppTarget
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppLinkPrompt(offer: AppLinkOffer, model: BrowserViewModel) {
    val colors = MaterialTheme.colorScheme
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    fun choose(target: AppTarget?) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheet.hide()
                if (!sheet.isVisible) model.resolveAppLink(offer, target)
            } finally { closing = false }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!closing) model.dismissAppLink() }, sheetState = sheet,
        containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(Modifier.fillMaxWidth().testTag("app_link_prompt").verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(48.dp).background(colors.primary.copy(.12f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(SafariIcons.OpenApp, null, Modifier.size(24.dp), colors.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text("在 App 中打开？", fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    Text("来自 " + Uri.parse(offer.source).authority.orEmpty(), fontSize = 14.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                }
            }
            val target = offer.link.uri
            Text("打开链接  " + (target.host?.let { "${target.scheme}://$it" } ?: "${target.scheme}:"),
                fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(if (offer.privateMode) "无痕保护仅在浏览器内有效。打开后，应用将收到链接并可能保留记录。"
                else "所选应用将收到此链接。", fontSize = 15.sp, color = colors.onSurfaceVariant)
            offer.targets.forEachIndexed { index, target ->
                Button(onClick = { choose(target) }, enabled = !closing,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp).testTag("app_link_open_$index"),
                    shape = RoundedCornerShape(18.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("打开 " + target.label, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(target.packageName, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            TextButton(onClick = { choose(null) }, enabled = !closing,
                modifier = Modifier.fillMaxWidth().testTag("app_link_web")) {
                Text(if (offer.link.webUrl != null) "继续浏览网页版" else "留在当前网页", fontSize = 17.sp)
            }
        }
    }
}
