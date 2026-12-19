package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.StripMergeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Joins the thin strips some sources cut off a page back onto the page they belong to, so the pager doesn't show
 * them as pages of their own. [StripMergePlanner] decides where each strip goes, this loads what it needs to know
 * about the pages and stacks the images.
 */
class PagerStripMerger(private val mode: StripMergeMode) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Keyed by page, as a chapter that is loaded again gets new pages
    private val sizes = ConcurrentHashMap<ReaderPage, Deferred<PageSize?>>()
    private val edges = ConcurrentHashMap<ReaderPage, Deferred<PageEdges?>>()

    /**
     * What to show for [page]: the page itself, nothing because it's part of another page, or the page with strips
     * stacked on it. Waits for the pages the decision needs to load.
     */
    suspend fun plan(page: ReaderPage): ResolvedPlan {
        if (page is InsertPage) return ResolvedPlan.Standalone
        val pages = page.chapter.navigablePages ?: return ResolvedPlan.Standalone
        val index = pages.indexOf(page)
        if (index == -1) return ResolvedPlan.Standalone

        val planner = StripMergePlanner(
            mode = mode,
            pageCount = pages.size,
            size = { sizeOf(pages[it]) },
            edges = { edgesOf(pages[it]) },
        )
        return when (val plan = planner.plan(index)) {
            StripMergePlan.Standalone -> ResolvedPlan.Standalone
            is StripMergePlan.Absorbed -> ResolvedPlan.Absorbed(pages[plan.host])
            is StripMergePlan.Host -> ResolvedPlan.Host(plan.above.map(pages::get), plan.below.map(pages::get))
        }
    }

    /**
     * Stacks the [above] and [below] strips onto the [host] image, scaled to its width.
     */
    fun stack(host: BufferedSource, above: List<ReaderPage>, below: List<ReaderPage>): BufferedSource {
        val hostBitmap = BitmapFactory.decodeStream(host.peek().inputStream()) ?: return host
        val parts = buildList {
            above.mapNotNull(::decode).let(::addAll)
            add(hostBitmap)
            below.mapNotNull(::decode).let(::addAll)
        }
        val width = hostBitmap.width
        val heights = parts.map { (it.height.toLong() * width / it.width).toInt().coerceAtLeast(1) }

        val result = createBitmap(width, heights.sum())
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        result.applyCanvas {
            // Pages are opaque, but a transparent strip would otherwise turn black once compressed
            drawColor(Color.WHITE)
            var top = 0
            parts.forEachIndexed { i, part ->
                drawBitmap(part, null, Rect(0, top, width, top + heights[i]), paint)
                top += heights[i]
            }
        }
        parts.forEach(Bitmap::recycle)

        val output = Buffer()
        result.compress(Bitmap.CompressFormat.JPEG, 100, output.outputStream())
        result.recycle()
        return output
    }

    /**
     * Forgets the pages of chapters other than [loadedChapters], which would otherwise stay in memory with their
     * chapter until the viewer is destroyed.
     */
    fun prune(loadedChapters: Set<ReaderChapter>) {
        listOf(sizes, edges).forEach { cache ->
            cache.entries.removeIf { (page, result) ->
                (page.chapter !in loadedChapters).also { if (it) result.cancel() }
            }
        }
    }

    fun destroy() {
        scope.cancel()
        sizes.clear()
        edges.clear()
    }

    private fun decode(page: ReaderPage): Bitmap? {
        return try {
            page.stream?.invoke()?.use(BitmapFactory::decodeStream)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to decode strip ${page.number}" }
            null
        }
    }

    private suspend fun sizeOf(page: ReaderPage): PageSize? =
        sizes.computeIfAbsent(page) { scope.async { readSize(page) } }.await()

    private suspend fun edgesOf(page: ReaderPage): PageEdges? =
        edges.computeIfAbsent(page) { scope.async { readEdges(page) } }.await()

    private suspend fun readSize(page: ReaderPage): PageSize? {
        val stream = awaitStream(page) ?: return null
        return try {
            val buffer = stream().use { Buffer().readFrom(it) }
            // An animated page isn't joined, as stacking keeps only its first frame
            if (ImageUtil.isAnimatedAndSupported(buffer)) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(buffer.inputStream(), null, options)
            PageSize(options.outWidth, options.outHeight).takeIf { it.width > 0 && it.height > 0 }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read the size of page ${page.number}" }
            null
        }
    }

    private suspend fun readEdges(page: ReaderPage): PageEdges? {
        val size = sizeOf(page) ?: return null
        val stream = awaitStream(page) ?: return null
        return try {
            // A sampled decode is enough to compare edges and much cheaper for full pages
            var sampleSize = 1
            while (size.width / (sampleSize * 2) >= MIN_EDGE_WIDTH && size.height / (sampleSize * 2) >= 2) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = stream().use { BitmapFactory.decodeStream(it, null, options) } ?: return null
            val edges = PageEdges(top = bitmap.rowLuminance(0), bottom = bitmap.rowLuminance(bitmap.height - 1))
            bitmap.recycle()
            edges
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read the edges of page ${page.number}" }
            null
        }
    }

    private fun Bitmap.rowLuminance(y: Int): IntArray {
        val row = IntArray(width)
        getPixels(row, 0, width, 0, y, width, 1)
        val luminance = IntArray(width) { x ->
            val color = row[x]
            (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
        }
        return StripMergePlanner.sampleRow(luminance)
    }

    /**
     * Waits until [page] is loaded, asking its loader for it if nothing else is loading it, and returns its stream,
     * or null if it failed or its chapter was unloaded.
     */
    private suspend fun awaitStream(page: ReaderPage): (() -> InputStream)? {
        val chapter = page.chapter
        // Unloading a chapter leaves its pages' status as it was, so only the chapter's state tells it's gone
        val state = combine(page.statusFlow, chapter.stateFlow) { state, chapterState -> state to chapterState }
            .first { (state, chapterState) ->
                val loader = chapter.pageLoader
                if (chapterState !is ReaderChapter.State.Loaded || loader == null) return@first true
                if (state == Page.State.Queue) loader.preloadPage(page)
                state == Page.State.Ready || state is Page.State.Error
            }
            .first
        return if (state == Page.State.Ready && chapter.state is ReaderChapter.State.Loaded) page.stream else null
    }

    sealed interface ResolvedPlan {
        data object Standalone : ResolvedPlan
        data class Absorbed(val host: ReaderPage) : ResolvedPlan
        data class Host(val above: List<ReaderPage>, val below: List<ReaderPage>) : ResolvedPlan {
            val strips get() = above + below
        }
    }
}

// Edges are compared over a few dozen samples, so a decode much wider than that is wasted
private const val MIN_EDGE_WIDTH = 256
