package eu.kanade.tachiyomi.ui.reader.setting

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR

/**
 * Where the paged reader joins a thin strip, a page some sources cut off another one, to the page it belongs to.
 *
 * Stored per series in bits of the manga's viewer flags that upstream doesn't use, so it needs no database change
 * and survives backups in both directions.
 */
enum class StripMergeMode(val stringRes: StringResource, val flagValue: Int) {
    DEFAULT(MR.strings.label_default, 0x00000000),
    OFF(MR.strings.off, 0x00100000),
    AUTO(MR.strings.strip_merge_auto, 0x00200000),
    TOP_OF_PREVIOUS(MR.strings.strip_merge_top_of_previous, 0x00300000),
    BOTTOM_OF_PREVIOUS(MR.strings.strip_merge_bottom_of_previous, 0x00400000),
    TOP_OF_NEXT(MR.strings.strip_merge_top_of_next, 0x00500000),
    BOTTOM_OF_NEXT(MR.strings.strip_merge_bottom_of_next, 0x00600000),
    ;

    companion object {
        const val MASK = 0x00700000

        fun fromPreference(preference: Int?): StripMergeMode = entries.find { it.flagValue == preference } ?: DEFAULT
    }
}
