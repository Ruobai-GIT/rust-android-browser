package dev.m0browser.browser

import android.net.Uri
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader.PathHandler
import java.io.ByteArrayInputStream

/**
 * Self-contained HTTPS test origin served through WebViewAssetLoader:
 * https://appassets.androidplatform.net/test/...
 * Never contacts external servers and uses a valid origin so localStorage, IndexedDB, Cookies and Cache API work.
 */
object TestPages {
    const val ORIGIN = "https://appassets.androidplatform.net"
    const val BASE = "$ORIGIN/test/"

    @Volatile
    private var testOverride: ((String) -> WebResourceResponse?)? = null

    /** Test-only override hook (null in normal app runtime; never set by production code). */
    internal fun setTestResponseOverrideForInstrumentation(override: ((String) -> WebResourceResponse?)?) {
        testOverride = override
    }

    fun response(path: String): WebResourceResponse? {
        val custom = testOverride?.invoke(path)
        if (custom != null) return custom
        val cleanPath = path.substringBefore('?').trimStart('/')
        return when {
            cleanPath == "isolation.html" || cleanPath == "" -> html(buildIsolationHtml())
            Regex("p(\\d+)\\.html").matches(cleanPath) -> {
                val n = Regex("\\d+").find(cleanPath)!!.value
                html("<!doctype html><html><head><meta charset='utf-8'><title>Page$n</title></head><body>Page $n content</body></html>")
            }
            cleanPath == "redirect/one" -> redirect("$BASE/redirect/two")
            cleanPath == "redirect/two" -> redirect("$BASE/redirect/final")
            cleanPath == "redirect/final" -> html(
                "<!doctype html><html><head><meta charset='utf-8'><title>RedirectFinal</title></head><body>redirect ok</body></html>"
            )
            cleanPath == "missing.png" -> notFound()
            cleanPath == "subresource404.html" -> html(
                "<!doctype html><html><head><meta charset='utf-8'><title>Sub404</title></head><body><img src='$BASE/missing.png'></body></html>"
            )
            cleanPath == "http404.html" -> htmlWithStatus(
                404, "Not Found",
                "<!doctype html><html><head><meta charset='utf-8'><title>Err404</title></head><body>404</body></html>"
            )
            cleanPath == "ssl-test-notice.html" -> html("<!doctype html><title>SSLNotice</title><body>ssl notice</body>")
            cleanPath == "js-navigate.html" -> html(
                "<!doctype html><html><head><meta charset=\"utf-8\"><title>JsNavStart</title></head><body><h1>js-nav-ready</h1></body></html>"
            )
            else -> null
        }
    }

    private fun buildIsolationHtml(): String = """
        <!doctype html>
        <html>
        <head><meta charset="utf-8"><title>IsolationProbe</title></head>
        <body>
        <h3 id="status">ready</h3>
        <script>
        // Storage harness used by T03/T04 tests; markers are never logged by app.
        window.__probe = {
          origin: location.origin,
          ready: true
        };
        </script>
        </body>
        </html>
    """.trimIndent()

    private fun html(body: String): WebResourceResponse {
        return htmlWithStatus(200, "OK", body)
    }

    private fun htmlWithStatus(code: Int, reason: String, body: String): WebResourceResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return WebResourceResponse(
            "text/html", "utf-8", code, reason,
            mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(bytes),
        )
    }

    private fun redirect(location: String): WebResourceResponse {
        return WebResourceResponse(
            "text/plain", "utf-8", 302, "Found",
            mapOf("Location" to location, "Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    private fun notFound(): WebResourceResponse = htmlWithStatus(
        404, "Not Found", "<html><body>not found</body></html>"
    )
}
