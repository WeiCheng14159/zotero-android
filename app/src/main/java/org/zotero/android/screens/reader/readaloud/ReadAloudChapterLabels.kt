package org.zotero.android.screens.reader.readaloud

import androidx.annotation.StringRes
import org.zotero.android.R

/** Label for a synthesized chapter without a title of its own. */
@StringRes
internal fun ReadAloudChapter.fallbackLabel(): Int = when (kind) {
    ReadAloudChapterKind.frontMatter -> R.string.read_aloud_section_front_matter
    ReadAloudChapterKind.body -> R.string.read_aloud_section_main_text
    else -> R.string.read_aloud_sections
}

internal fun ReadAloudChapter.label(getString: (Int) -> String): String =
    title.ifBlank { getString(fallbackLabel()) }
