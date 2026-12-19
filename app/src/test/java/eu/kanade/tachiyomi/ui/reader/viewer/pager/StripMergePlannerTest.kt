package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.setting.StripMergeMode
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class StripMergePlannerTest {

    private val page = PageSize(1000, 1500)
    private val strip = PageSize(1000, 150)

    private val blank = IntArray(StripMergePlanner.EDGE_SAMPLES) { 255 }
    private val art = IntArray(StripMergePlanner.EDGE_SAMPLES) { it * 4 }
    private val otherArt = IntArray(StripMergePlanner.EDGE_SAMPLES) { if (it % 2 == 0) 0 else 255 }

    private class Pages(val sizes: List<PageSize?>, val edges: List<PageEdges?> = emptyList()) {
        val sizesRead = mutableSetOf<Int>()
        val edgesRead = mutableSetOf<Int>()

        fun planner(mode: StripMergeMode) = StripMergePlanner(
            mode = mode,
            pageCount = sizes.size,
            size = {
                sizesRead += it
                sizes[it]
            },
            edges = {
                edgesRead += it
                edges.getOrNull(it)
            },
        )
    }

    @Test
    fun `joins a strip to the bottom of the previous page`() = runTest {
        val planner = Pages(listOf(page, strip, page)).planner(StripMergeMode.BOTTOM_OF_PREVIOUS)

        planner.plan(0) shouldBe StripMergePlan.Host(above = emptyList(), below = listOf(1))
        planner.plan(1) shouldBe StripMergePlan.Absorbed(host = 0)
        planner.plan(2) shouldBe StripMergePlan.Standalone
    }

    @Test
    fun `joins a strip to each side of the chosen page`() = runTest {
        val pages = Pages(listOf(page, strip, page))

        pages.planner(StripMergeMode.TOP_OF_NEXT).plan(2) shouldBe StripMergePlan.Host(listOf(1), emptyList())
        pages.planner(StripMergeMode.BOTTOM_OF_NEXT).plan(2) shouldBe StripMergePlan.Host(emptyList(), listOf(1))
        pages.planner(StripMergeMode.TOP_OF_PREVIOUS).plan(0) shouldBe StripMergePlan.Host(listOf(1), emptyList())
        pages.planner(StripMergeMode.TOP_OF_NEXT).plan(1) shouldBe StripMergePlan.Absorbed(host = 2)
    }

    @Test
    fun `leaves pages taller than the limit or of another width alone`() = runTest {
        val tall = Pages(listOf(page, PageSize(1000, 650), page)).planner(StripMergeMode.BOTTOM_OF_PREVIOUS)
        tall.plan(1) shouldBe StripMergePlan.Standalone
        tall.plan(0) shouldBe StripMergePlan.Standalone

        val narrow = Pages(listOf(page, PageSize(900, 100), page)).planner(StripMergeMode.BOTTOM_OF_PREVIOUS)
        narrow.plan(1) shouldBe StripMergePlan.Standalone
    }

    @Test
    fun `compares a strip at the width it's drawn at`() = runTest {
        // 1% narrower, so drawn about 603 high on the 1500 high page, over its 40% of 600
        val planner = Pages(listOf(page, PageSize(990, 597), page)).planner(StripMergeMode.BOTTOM_OF_PREVIOUS)

        planner.plan(1) shouldBe StripMergePlan.Standalone
    }

    @Test
    fun `joins the other neighbour when the chosen side has no page`() = runTest {
        val first = Pages(listOf(strip, page)).planner(StripMergeMode.BOTTOM_OF_PREVIOUS)
        first.plan(0) shouldBe StripMergePlan.Absorbed(host = 1)
        first.plan(1) shouldBe StripMergePlan.Host(above = listOf(0), below = emptyList())

        val last = Pages(listOf(page, strip)).planner(StripMergeMode.TOP_OF_NEXT)
        last.plan(1) shouldBe StripMergePlan.Absorbed(host = 0)
        last.plan(0) shouldBe StripMergePlan.Host(above = emptyList(), below = listOf(1))

        Pages(listOf(page, strip)).planner(StripMergeMode.BOTTOM_OF_NEXT).plan(0) shouldBe
            StripMergePlan.Host(above = listOf(1), below = emptyList())
    }

    @Test
    fun `joins the other neighbour when the chosen side is another width`() = runTest {
        // A two page spread with its strip, then single pages, as some sources send them
        val spread = PageSize(2246, 1500)
        val single = PageSize(1123, 1500)
        val pages = Pages(listOf(spread, PageSize(2246, 100), single, PageSize(1123, 100), single))
        val planner = pages.planner(StripMergeMode.TOP_OF_NEXT)

        planner.plan(0) shouldBe StripMergePlan.Host(above = emptyList(), below = listOf(1))
        planner.plan(1) shouldBe StripMergePlan.Absorbed(host = 0)
        planner.plan(2) shouldBe StripMergePlan.Standalone
        planner.plan(4) shouldBe StripMergePlan.Host(above = listOf(3), below = emptyList())
    }

    @Test
    fun `never joins a strip to a page that is joined elsewhere`() = runTest {
        val planner = Pages(listOf(PageSize(1000, 10000), PageSize(1000, 1000), PageSize(1000, 100)))
            .planner(StripMergeMode.BOTTOM_OF_PREVIOUS)

        planner.plan(0) shouldBe StripMergePlan.Host(emptyList(), listOf(1))
        planner.plan(1) shouldBe StripMergePlan.Absorbed(host = 0)
        planner.plan(2) shouldBe StripMergePlan.Standalone
    }

    @Test
    fun `off and default join nothing`() = runTest {
        val pages = Pages(listOf(page, strip, page))

        pages.planner(StripMergeMode.OFF).plan(1) shouldBe StripMergePlan.Standalone
        pages.planner(StripMergeMode.DEFAULT).plan(0) shouldBe StripMergePlan.Standalone
    }

    @Test
    fun `only reads the sizes of the next pages without strips`() = runTest {
        val pages = Pages(List(5) { page })

        pages.planner(StripMergeMode.AUTO).plan(2) shouldBe StripMergePlan.Standalone
        pages.sizesRead shouldBe setOf(1, 2, 3)
        pages.edgesRead shouldBe emptySet()
    }

    @Test
    fun `auto joins the bottom of the previous page when the edges can't tell`() = runTest {
        val pages = Pages(
            listOf(page, strip, page),
            listOf(PageEdges(blank, blank), PageEdges(blank, blank), PageEdges(blank, blank)),
        )

        pages.planner(StripMergeMode.AUTO).plan(1) shouldBe StripMergePlan.Absorbed(host = 0)
    }

    @Test
    fun `auto checks the bottom of the previous page first`() = runTest {
        val pages = Pages(
            listOf(page, strip, page),
            listOf(PageEdges(blank, art), PageEdges(art, art), PageEdges(art, blank)),
        )

        pages.planner(StripMergeMode.AUTO).placement(1) shouldBe StripPlacement.BOTTOM_OF_PREVIOUS
    }

    @Test
    fun `auto joins the top of the next page when the strip continues it`() = runTest {
        val pages = Pages(
            listOf(page, strip, page),
            listOf(PageEdges(blank, otherArt), PageEdges(art, art), PageEdges(art, blank)),
        )
        val planner = pages.planner(StripMergeMode.AUTO)

        planner.plan(1) shouldBe StripMergePlan.Absorbed(host = 2)
        planner.plan(2) shouldBe StripMergePlan.Host(above = listOf(1), below = emptyList())
    }

    @Test
    fun `auto joins a far edge only when the near ones don't continue`() = runTest {
        val pages = Pages(
            listOf(page, strip, page),
            listOf(PageEdges(blank, otherArt), PageEdges(art, otherArt), PageEdges(blank, art)),
        )

        pages.planner(StripMergeMode.AUTO).placement(1) shouldBe StripPlacement.BOTTOM_OF_NEXT
    }

    @Test
    fun `blank edges don't count as a match`() {
        StripMergePlanner.joinScore(blank, blank) shouldBe null
        StripMergePlanner.joinScore(art, art) shouldBe 0.0
        (StripMergePlanner.joinScore(art, otherArt)!! > StripMergePlanner.NEAR_EDGE_MAX_DIFFERENCE) shouldBe true
    }

    @Test
    fun `samples a row into even buckets`() {
        StripMergePlanner.sampleRow(IntArray(8) { it * 10 }, samples = 4).toList() shouldBe listOf(5, 25, 45, 65)
        StripMergePlanner.sampleRow(intArrayOf(7, 9), samples = 4).toList() shouldBe listOf(7, 7, 9, 9)
    }
}
