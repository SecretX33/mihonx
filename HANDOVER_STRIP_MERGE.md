# Handover: merge thin strips in the paged reader

Branch: `claude/friendly-dijkstra-w444bs`. No pull request was opened; the owner asked for the branch only.

## The problem

Some sources cut pages badly. The bottom 5 to 15% of a page, sometimes its top, arrives as a separate thin image, so the reader shows a random strip between two pages. In the paged reader, which the owner uses, that strip gets a whole screen to itself.

What the investigation found:

- Nothing in the app crops images. The images the source sends are already cut that way.
- Long strip mode without gaps hides the problem, because images sit flush. The owner reads in paged mode, so the fix targets **paged mode only**. The webtoon viewer is untouched.
- An unrelated bug, left alone on purpose: `ImageUtil.isWideImage` is just `width > height`, so a thin strip counts as a two-page spread, and "Split wide pages" or "Rotate wide pages to fit" would split or rotate it. The owner doesn't use those settings, and it isn't the cause. Merging runs before them, so with merging on, a strip never reaches them.

## Decisions agreed with the owner

1. **What a strip is:** an image at most **40%** as tall as the page it joins, compared at the height it's drawn at once scaled to that page's width, and about as wide (within **2%**). The owner first set 15%, then raised it to 25% and later to 40%; a taller piece isn't this problem.
2. **Where a strip goes:** a setting with these choices, in this order everywhere (enum, flag values, strings, UI):
   - Default (per series only)
   - Off (the global default)
   - Auto (edge detection)
   - Top of previous page
   - Bottom of previous page
   - Top of next page
   - Bottom of next page

   "Top of previous page" and "Bottom of next page" cover sites that save the pieces out of order. When the chosen neighbour can't take a strip (another width, or the chapter's edge), the strip joins the other neighbour in the same order relative to the pages: top of next and bottom of previous stand in for each other, as do top of previous and bottom of next. Mangabat sends a two page spread with its own strip, followed by single pages, and ends every chapter on a strip, so without this a "next page" mode leaves those strips alone.
3. **Auto checks the bottom of the previous page first**, because the owner says that's by far the most common case. It is also the fallback when the edges can't tell. Full order: bottom of previous, top of next, bottom of next, top of previous. The first join whose edges continue each other wins. The two far-edge joins need a closer match, because they're the most likely to match by accident.
4. **Scope:** set per series, exactly like reading mode and orientation, with a global default under Settings → Reader → Paged. Not per chapter.
5. **Order of processing:** strips are merged **before** borders are cropped (the owner asked for this explicitly) and before wide pages are split or rotated. In paged mode, `SubsamplingScaleImageView` crops borders when it displays the image, and the holder gives it the already merged image, so cropping runs once on the merged page.
6. **Page numbers:** the original page indices are kept. A merged page shows its host's number, so the count can skip one (for example 3, 5, 6). Bookmarks, progress and backups stay compatible with upstream.

## How it works

### Storage (no database change)

- `StripMergeMode` (`app/.../ui/reader/setting/StripMergeMode.kt`) is stored in bits `0x00700000` of the manga's `viewer_flags`, next to reading mode (`0x07`) and orientation (`0x38`). Values: DEFAULT 0, OFF 1, AUTO 2, TOP_OF_PREVIOUS 3, BOTTOM_OF_PREVIOUS 4, TOP_OF_NEXT 5, BOTTOM_OF_NEXT 6, each shifted left by 20.
- Backups already save and restore the whole `viewer_flags` value. Upstream only masks out the bits it knows, so the setting survives backups in both directions, as `AGENTS.md` requires. If upstream ever uses these bits, move ours.
- "Reset per-series reader settings" (Advanced settings) clears these bits too, because it zeroes the whole value.
- Global default: `ReaderPreferences.defaultStripMergeMode` (key `pref_default_strip_merge_mode`, default OFF).
- Per-series accessors follow the reading-mode pattern: `Manga.stripMergeMode`, `SetMangaViewerFlags.awaitSetStripMergeMode`, and `ReaderViewModel.getMangaStripMergeMode` / `setMangaStripMergeMode`. Changing the setting updates the manga in the reader state, which recreates the viewer, the same way a reading-mode change does.

### Decision logic (pure Kotlin, unit tested)

`StripMergePlanner` (`app/.../ui/reader/viewer/pager/StripMergePlanner.kt`) answers, for a page's position among the chapter's `navigablePages` (so filler pages are respected):

- `Standalone`: shown as it is.
- `Absorbed(host)`: a strip shown as part of the page at `host`.
- `Host(above, below)`: shown with strips stacked above and below it.

Details:

- It looks pages up lazily through `size(index)` and `edges(index)`. A normal page needs only the sizes of the pages next to it, which are header reads. Pages two away, and edge decodes, are only needed around real strips. A test checks this.
- **Guard:** a page that is itself a strip never takes another strip, so a strip can't disappear into a page that is merged elsewhere. Strips only merge within one chapter.
- **Edge matching:** each edge is sampled into 64 brightness buckets. The score is the mean absolute difference between the upper image's bottom row and the lower image's top row. If both edges are blank (deviation under 6), the score is "inconclusive", so a cut through white space between panels doesn't count as a match. Thresholds: 20 out of 255 for the near joins, 10 for the far joins. These are first guesses that haven't been tested on real images yet.

### Android side

- `PagerStripMerger` (`app/.../ui/reader/viewer/pager/PagerStripMerger.kt`):
  - Caches each page's size and edges in a `Deferred`, keyed by `ReaderPage`.
  - Waits for neighbouring pages to load, and asks for them through the new `PageLoader.preloadPage`.
  - Animated images are never merged.
  - `stack()` draws the strips at the host's width onto a white background and compresses the result as JPEG 100, the same quality `ImageUtil.splitAndMerge` uses.
- `PageLoader.preloadPage` is new, with an override in `HttpPageLoader` that calls `launchLoadOnce`. Calling `loadPage` for a neighbour would move the rolling download window and cancel other downloads, so it's avoided. Local loaders already mark their pages as ready.
- `PagerPageHolder.setImage` runs the plan before `process()` (split or rotate):
  - An absorbed page reports itself and returns without showing anything.
  - A host stacks its strips and reports them.
- `PagerViewer`:
  - Creates the merger unless the mode is Off.
  - `onStripsMerged` takes strips out of the adapter. If the page on screen was a strip, it moves to the host without briefly selecting the page after it.
  - `moveToPage` sends a strip to its host.
  - If a strip is the chapter's last page, selecting its host marks the chapter as completed, including when the host was already selected before its strips were known.
- `PagerViewerAdapter` keeps a strip-to-host map. Strips stay out of the page list when chapters are set again, and entries are pruned for chapters that are no longer loaded.

### UI

- In the reader settings sheet, under "For this series", there's a "Merge thin strips" chip row. It only appears in paged modes.
- Settings → Reader → Paged has the global default as a list.
- Strings were added to the end of `i18n/.../base/strings.xml`.
- There's an entry in `CHANGELOG_MIHONX.md`.

## Known limitations and ideas

- A page next to a strip appears only once its neighbours have loaded.
- A page that's already on screen re-renders once when a neighbour's merge resolves. For example, if you land on a strip, it disappears and the viewer moves to the host.
- Thresholds (40%, 2%, deviation 6, scores 20 and 10) should be checked against a real source. Mangabat (EN) cuts pages: 1123x1500 pages each followed by a 1123x100 strip, with spreads at 2246 wide.
- Image formats `BitmapFactory` can't read, such as AVIF or JXL on older Android versions, report no size, so they are never merged.
- The merged image is a full ARGB bitmap, which is fine for ordinary manga pages.

## Build and test status

- Unit tests: `app/src/test/java/eu/kanade/tachiyomi/ui/reader/viewer/pager/StripMergePlannerTest.kt`. Run with `./gradlew :app:testDebugUnitTest --tests '*StripMergePlannerTest*'`.
- The cloud session that wrote this had to install the Android SDK and remove `toolchainVendor=JETBRAINS` from `gradle/gradle-daemon-jvm.properties` locally. That edit isn't committed. A normal local setup shouldn't need it.
- Verified in that session: the app compiles, `./gradlew spotlessCheck` passes, and all 136 app unit tests pass, including the 14 strip merge tests.
- Nothing has been tried on a device yet. Next step: open a series from a source that cuts pages, set "Merge thin strips" to Auto, and check where the strips land.
