package dev.m0browser.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import android.webkit.WebView
import androidx.compose.runtime.mutableIntStateOf
import dev.m0browser.browser.core.TabInfoDto

/** Small, memory-only snapshots. Never re-create a discarded WebView just to show a card. */
internal class TabPreviews {
    private data class Preview(val url: String, val bitmap: Bitmap)
    // A drag composes the grid before the live page is captured on release.
    // Expose cache changes to those already composed cards, including evictions.
    private val revision = mutableIntStateOf(0)

    private val images = object : LruCache<String, Preview>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Preview) = value.bitmap.allocationByteCount
    }

    fun capture(tab: TabInfoDto, view: WebView) {
        if (tab.confirmedUrl.isBlank() || tab.loading || !view.isShown || view.width <= 0 || view.height <= 0) return
        val scale = minOf(1f, 352f / view.width, 460f / view.height)
        val width = (view.width * scale).toInt().coerceAtLeast(1)
        val height = (view.height * scale).toInt().coerceAtLeast(1)
        try {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(scale, scale)
            canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            view.draw(canvas)
            images.put(tab.tabId, Preview(tab.confirmedUrl, bitmap))
        } catch (_: RuntimeException) {
            // Some hardware-backed content can't draw to a software canvas. Use the site tile.
            images.remove(tab.tabId)
        }
        revision.intValue++
    }

    fun get(tab: TabInfoDto): Bitmap? {
        revision.intValue
        return images[tab.tabId]?.takeIf { it.url == tab.confirmedUrl }?.bitmap
    }

    fun retain(tabs: List<TabInfoDto>) {
        for ((id, preview) in images.snapshot()) {
            if (tabs.none { it.tabId == id && it.confirmedUrl == preview.url }) images.remove(id)
        }
    }

    fun clear() {
        images.evictAll()
        revision.intValue++
    }
}
