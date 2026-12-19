package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.setting.StripMergeMode
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Where a thin strip is joined, relative to the pages around it in reading order.
 */
enum class StripPlacement(val joinsPrevious: Boolean) {
    TOP_OF_PREVIOUS(true),
    BOTTOM_OF_PREVIOUS(true),
    TOP_OF_NEXT(false),
    BOTTOM_OF_NEXT(false),
    ;

    /** The join on the other neighbour that keeps the strip in the same order relative to the pages around it. */
    val otherSide: StripPlacement
        get() = when (this) {
            TOP_OF_PREVIOUS -> BOTTOM_OF_NEXT
            BOTTOM_OF_PREVIOUS -> TOP_OF_NEXT
            TOP_OF_NEXT -> BOTTOM_OF_PREVIOUS
            BOTTOM_OF_NEXT -> TOP_OF_PREVIOUS
        }
}

class PageSize(val width: Int, val height: Int)

/**
 * Brightness samples taken across the first and last rows of a page, used to tell which page a strip continues.
 */
class PageEdges(val top: IntArray, val bottom: IntArray)

sealed interface StripMergePlan {
    /** The page is shown as it is. */
    data object Standalone : StripMergePlan

    /** The page is a strip shown as part of the page at [host]. */
    data class Absorbed(val host: Int) : StripMergePlan

    /** The page is shown with the strips at [above] stacked over it and the ones at [below] under it. */
    data class Host(val above: List<Int>, val below: List<Int>) : StripMergePlan
}

/**
 * Decides which pages of a chapter are thin strips and where each one is joined.
 *
 * A strip is a page at most [MAX_STRIP_HEIGHT_RATIO] as tall as the page it joins, and about as wide. A page that is
 * itself a strip never takes another one, so a strip can't vanish into a page that is joined elsewhere.
 *
 * Pages are looked up by their position, so only the ones a decision needs are loaded: deciding about a page usually
 * needs only the sizes of the pages next to it, and pages further away or their edges only around actual strips.
 */
class StripMergePlanner(
    private val mode: StripMergeMode,
    private val pageCount: Int,
    private val size: suspend (Int) -> PageSize?,
    private val edges: suspend (Int) -> PageEdges?,
) {

    suspend fun plan(index: Int): StripMergePlan {
        placement(index)?.let { placement ->
            return StripMergePlan.Absorbed(if (placement.joinsPrevious) index - 1 else index + 1)
        }

        val above = mutableListOf<Int>()
        val below = mutableListOf<Int>()
        if (isStripOf(index - 1, index)) {
            when (placement(index - 1)) {
                StripPlacement.TOP_OF_NEXT -> above += index - 1
                StripPlacement.BOTTOM_OF_NEXT -> below += index - 1
                else -> {}
            }
        }
        if (isStripOf(index + 1, index)) {
            when (placement(index + 1)) {
                StripPlacement.TOP_OF_PREVIOUS -> above += index + 1
                StripPlacement.BOTTOM_OF_PREVIOUS -> below += index + 1
                else -> {}
            }
        }

        return if (above.isEmpty() && below.isEmpty()) StripMergePlan.Standalone else StripMergePlan.Host(above, below)
    }

    /**
     * Where the page at [index] is joined, or null if it stays a page of its own. A strip the chosen neighbour can't
     * take, like one next to a page of another width or at the chapter's edge, joins the other neighbour instead.
     */
    suspend fun placement(index: Int): StripPlacement? {
        val previousFits = isStripOf(index, index - 1) && !isStrip(index - 1)
        val nextFits = isStripOf(index, index + 1) && !isStrip(index + 1)
        if (!previousFits && !nextFits) return null

        return when (mode) {
            StripMergeMode.DEFAULT, StripMergeMode.OFF -> null
            StripMergeMode.AUTO -> detectPlacement(index, previousFits, nextFits)
            StripMergeMode.TOP_OF_PREVIOUS -> StripPlacement.TOP_OF_PREVIOUS.orOtherSide(previousFits)
            StripMergeMode.BOTTOM_OF_PREVIOUS -> StripPlacement.BOTTOM_OF_PREVIOUS.orOtherSide(previousFits)
            StripMergeMode.TOP_OF_NEXT -> StripPlacement.TOP_OF_NEXT.orOtherSide(nextFits)
            StripMergeMode.BOTTOM_OF_NEXT -> StripPlacement.BOTTOM_OF_NEXT.orOtherSide(nextFits)
        }
    }

    private fun StripPlacement.orOtherSide(fits: Boolean) = if (fits) this else otherSide

    /**
     * Picks the first join, in order of how often sites cut pages that way, whose edges continue each other. The
     * joins on a neighbour's far edge only happen when a site saved the pieces out of order, so they need a closer
     * match. When no edge settles it, like a cut through a plain gap between panels, the strip joins the bottom of
     * the previous page, or the top of the next one if there's no previous page to join.
     */
    private suspend fun detectPlacement(index: Int, previousFits: Boolean, nextFits: Boolean): StripPlacement {
        val strip = edges(index)
        val previous = if (previousFits) edges(index - 1) else null
        val next = if (nextFits) edges(index + 1) else null

        if (strip != null) {
            val candidates = listOf(
                Triple(StripPlacement.BOTTOM_OF_PREVIOUS, previous?.bottom, strip.top),
                Triple(StripPlacement.TOP_OF_NEXT, strip.bottom, next?.top),
                Triple(StripPlacement.BOTTOM_OF_NEXT, next?.bottom, strip.top),
                Triple(StripPlacement.TOP_OF_PREVIOUS, strip.bottom, previous?.top),
            )
            for ((placement, upper, lower) in candidates) {
                if (upper == null || lower == null) continue
                val score = joinScore(upper, lower) ?: continue
                val isFarEdge =
                    placement == StripPlacement.BOTTOM_OF_NEXT || placement == StripPlacement.TOP_OF_PREVIOUS
                if (score <= if (isFarEdge) FAR_EDGE_MAX_DIFFERENCE else NEAR_EDGE_MAX_DIFFERENCE) return placement
            }
        }

        return if (previousFits) StripPlacement.BOTTOM_OF_PREVIOUS else StripPlacement.TOP_OF_NEXT
    }

    /**
     * Whether the page at [index] is a strip of either page next to it.
     */
    private suspend fun isStrip(index: Int): Boolean = isStripOf(index, index - 1) || isStripOf(index, index + 1)

    private suspend fun isStripOf(strip: Int, page: Int): Boolean {
        if (strip !in 0..<pageCount || page !in 0..<pageCount) return false
        val stripSize = size(strip) ?: return false
        val pageSize = size(page) ?: return false
        return isStripOf(stripSize, pageSize)
    }

    companion object {
        const val MAX_STRIP_HEIGHT_RATIO = 0.40
        const val MAX_WIDTH_DIFFERENCE_RATIO = 0.02

        /** How many brightness samples are taken across an edge. */
        const val EDGE_SAMPLES = 64

        /** Edges whose brightness varies less than this are blank and can't tell which page a strip continues. */
        const val FLAT_EDGE_DEVIATION = 6.0

        /** The mean brightness difference, out of 255, under which two edges continue each other. */
        const val NEAR_EDGE_MAX_DIFFERENCE = 20.0
        const val FAR_EDGE_MAX_DIFFERENCE = 10.0

        fun isStripOf(strip: PageSize, page: PageSize): Boolean {
            if (strip.width <= 0 || strip.height <= 0 || page.width <= 0 || page.height <= 0) return false
            // Compare at the width the strip is drawn at, as it's scaled to the page's width
            val drawnHeight = strip.height.toDouble() * page.width / strip.width
            return drawnHeight <= page.height * MAX_STRIP_HEIGHT_RATIO &&
                abs(strip.width - page.width) <= page.width * MAX_WIDTH_DIFFERENCE_RATIO
        }

        /**
         * The mean brightness difference between the bottom edge of the [upper] image and the top edge of the
         * [lower] one, or null if both are blank and so would match anything.
         */
        fun joinScore(upper: IntArray, lower: IntArray): Double? {
            if (upper.isEmpty() || upper.size != lower.size) return null
            if (upper.deviation() < FLAT_EDGE_DEVIATION && lower.deviation() < FLAT_EDGE_DEVIATION) return null
            return upper.indices.sumOf { abs(upper[it] - lower[it]) }.toDouble() / upper.size
        }

        /**
         * Averages the brightness of a row of pixels into [samples] evenly spread buckets.
         */
        fun sampleRow(luminance: IntArray, samples: Int = EDGE_SAMPLES): IntArray {
            if (luminance.isEmpty()) return IntArray(0)
            return IntArray(samples) { bucket ->
                val start = (bucket.toLong() * luminance.size / samples).toInt()
                val end = ((bucket + 1L) * luminance.size / samples).toInt().coerceAtLeast(start + 1)
                var sum = 0L
                for (i in start..<end.coerceAtMost(luminance.size)) sum += luminance[i]
                (sum / (end.coerceAtMost(luminance.size) - start).coerceAtLeast(1)).toInt()
            }
        }

        private fun IntArray.deviation(): Double {
            val mean = average()
            return sqrt(sumOf { (it - mean) * (it - mean) } / size)
        }
    }
}
