package dev.m0browser.browser

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.WebResourceRequest
import dev.m0browser.browser.core.ViewBindingDto
import java.net.URI

/** Only these values survive parsing. Never forward an intent, flags, component or extras from a site. */
data class AppLink(val uri: Uri, val packageHint: String?, val webUrl: String?) {
    fun intent(targetPackage: String? = packageHint): Intent = Intent(Intent.ACTION_VIEW, uri)
        .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(targetPackage)
}

data class AppTarget(val packageName: String, val label: String)

class AppLinkOffer(
    val binding: ViewBindingDto,
    val source: String,
    val link: AppLink,
    val targets: List<AppTarget>,
    val privateMode: Boolean,
)

object AppLinks {
    private val packagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(?:[.][A-Za-z_][A-Za-z0-9_]*)+")
    private val schemePattern = Regex("[a-z][a-z0-9+.\\-]{1,62}")
    private val forbidden = setOf("file", "content", "data", "javascript", "blob", "about", "android.resource",
        "android-app", "intent", "chrome", "chrome-native", "chrome-extension", "devtools", "view-source",
        "filesystem", "jar", "ftp", "ws", "wss", "resource", "local", "vbscript")

    fun eligible(request: WebResourceRequest): Boolean = request.isForMainFrame && request.hasGesture() &&
        !request.isRedirect && request.method == "GET"

    private fun validWeb(raw: String): Boolean {
        if (!NavigationSecurityPolicy.isAllowedExternalViewUri(raw)) return false
        val parsed = runCatching { URI(raw) }.getOrNull() ?: return false
        return !parsed.host.isNullOrBlank() && parsed.rawUserInfo == null && parsed.port in -1..65535
    }

    fun parse(raw: String): AppLink? {
        if (raw.length !in 1..8192 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val intentForm = raw.startsWith("intent:")
        val parsed = if (intentForm) {
            if (!raw.contains("#Intent;") || !raw.endsWith(";end")) return null
            runCatching { Intent.parseUri(raw, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
        } else null
        if (parsed != null && (parsed.selector != null || parsed.component != null || parsed.action != Intent.ACTION_VIEW)) return null
        val hint = parsed?.`package`
        if (hint != null && !packagePattern.matches(hint)) return null
        val data = (if (intentForm) parsed?.data else Uri.parse(raw))?.normalizeScheme() ?: return null
        val scheme = data.scheme ?: return null
        if (!schemePattern.matches(scheme) || scheme in forbidden || data.schemeSpecificPart.isNullOrBlank()) return null
        if (data.toString().any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return null
        if (scheme == "http" || scheme == "https") {
            if (!validWeb(data.toString())) return null
            return AppLink(data, hint, data.toString())
        }
        if (data.userInfo != null || (!data.isHierarchical && scheme !in setOf("mailto", "tel", "sms", "smsto", "geo"))) return null
        if (scheme in setOf("tel", "sms", "smsto") && (data.schemeSpecificPart.contains('*') ||
                data.schemeSpecificPart.contains('#') || data.fragment != null)) return null
        val fallback = parsed?.getStringExtra("browser_fallback_url")?.takeIf {
            NavigationSecurityPolicy.isHttps(it) && validWeb(it)
        }
        return AppLink(data, hint, fallback)
    }

    /** Ask only for apps that have a filter for this host. Other general browsers stay out of the list. */
    @Suppress("DEPRECATION")
    fun targets(context: Context, link: AppLink): List<AppTarget> {
        val pm = context.packageManager
        val web = NavigationSecurityPolicy.isWebUrl(link.uri.toString())
        val flags = PackageManager.GET_RESOLVED_FILTER or PackageManager.MATCH_DEFAULT_ONLY
        return runCatching {
            pm.queryIntentActivities(link.intent(), flags).asSequence().filter { result ->
                val info = result.activityInfo
                info != null && info.exported && info.enabled && info.packageName != context.packageName &&
                    (link.packageHint == null || link.packageHint == info.packageName) &&
                    (info.permission.isNullOrEmpty() || context.checkSelfPermission(info.permission) == PackageManager.PERMISSION_GRANTED) &&
                    (!web || result.filter?.let { filter ->
                        (0 until filter.countDataAuthorities()).any { index ->
                            val rule = filter.getDataAuthority(index)
                            rule.host != "*" && rule.match(link.uri) >= 0
                        }
                    } == true)
            }.distinctBy { it.activityInfo.packageName }.map { result ->
                val info = result.activityInfo
                val label = info.applicationInfo.loadLabel(pm).toString().filterNot {
                    it.isISOControl() || it.category == CharCategory.FORMAT
                }.take(45).ifBlank { info.packageName }
                AppTarget(info.packageName, label)
            }.toList()
        }.getOrDefault(emptyList())
    }
}
