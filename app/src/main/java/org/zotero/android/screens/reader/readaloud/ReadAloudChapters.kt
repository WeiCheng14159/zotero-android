package org.zotero.android.screens.reader.readaloud

/** What part of a paper a chapter is, for labels and for marking parts listeners often skip. */
enum class ReadAloudChapterKind {
    /** Title, authors, affiliations, copyright: everything before the abstract or first section. */
    frontMatter,
    /** Untitled main text of a document without sections. */
    body,
    abstract,
    introduction,
    background,
    method,
    evaluation,
    discussion,
    conclusion,
    acknowledgments,
    references,
    appendix,
    other;

    val isSkippable: Boolean
        get() = this == frontMatter || this == acknowledgments || this == references || this == appendix
}

/**
 * A top-level section of the document, starting at segment [startIndex].
 * [title] is empty for synthesized chapters (front matter, untitled body), which are labeled by [kind].
 */
data class ReadAloudChapter(
    val title: String,
    val kind: ReadAloudChapterKind,
    val startIndex: Int,
)

/** Outline (table of contents) entry from the structured document text. */
data class ReadAloudOutlineEntry(
    val title: String,
    val depth: Int,
    /** Top-level content block the entry points to. */
    val block: Int,
    /** Authored in the PDF (bookmarks) rather than detected from the layout. */
    val native: Boolean,
)

/** Heading block from the structured document text. */
data class ReadAloudHeading(val title: String, val block: Int)

/**
 * Splits a paper into top-level chapters for the player's progress bar.
 *
 * Sources, in order of trust:
 * 1. The document outline: native PDF bookmarks (with real depth), enriched by the reader's
 *    layout analysis with detected headings, which come as a flat list.
 * 2. Heading blocks the outline doesn't cover.
 * 3. The text itself, for inline abstracts ("Abstract—…", "Abstract: …").
 *
 * Detected entries are kept only if they look like a top-level section: numbered "I.", "2", "3."
 * (not "3.1" or "A."), or a well-known unnumbered section name (Abstract, References, …).
 * This drops subsections and stray "headings" such as equations or list items. Whatever comes
 * before the first chapter becomes front matter (title, authors), or untitled main text when
 * the first chapter is already back matter.
 */
object ReadAloudChapters {

    // "3.1", "2.1.1", "A." (but not the Roman numerals I., V., X.), "a)"
    private val SUBSECTION = Regex("""^(\d{1,2}(\.\d{1,2})+\.?|[A-HJ-UWYZ]\.|[a-z]\))\s*\p{L}""")
    private val ROMAN = Regex("""^[IVX]{1,6}\.?\s+(?=\p{L})""")
    private val ARABIC = Regex("""^(\d{1,2})\.?\s+(?=\p{L})""")
    private val NUMBERING = Regex("""^(\d{1,2}(\.\d{1,2})*\.?|[IVX]{1,6}\.)\s+""")
    private val INLINE_ABSTRACT = Regex("""^\s*(abstract|summary)\s*([:.\u2014\u2013-]|$)""", RegexOption.IGNORE_CASE)
    private val KNOWN_SECTION = Regex(
        """^(abstract|summary|introduction|background|related work|prior work|preliminaries|motivation|""" +
            """overview|methods?|methodology|materials and methods|approach|results?|experiments?|evaluation|""" +
            """discussion|limitations|future work|conclusions?|concluding remarks|acknowledge?ments?|""" +
            """references|bibliography|works cited|literature cited|appendix|appendices|supplementary)\b""",
        RegexOption.IGNORE_CASE,
    )
    private const val MAX_TITLE_LENGTH = 100
    private const val MAX_TITLE_WORDS = 12
    /** The abstract is looked for only this early, so body text ("Summary statistics…") can't match. */
    private const val ABSTRACT_SEARCH_SEGMENTS = 80
    /** The same section found by two sources lands within this many segments. */
    private const val DUPLICATE_DISTANCE = 3
    private const val MAX_SECTION_NUMBER = 30
    private val SMALL_WORDS = setOf("a", "an", "and", "as", "at", "by", "for", "in", "of", "on", "or", "the", "to", "vs", "with")

    /** Kinds recognised anywhere in a title, checked in this order. */
    private val FIXED_KINDS = listOf(
        ReadAloudChapterKind.abstract to Regex("""^(abstract|summary)$"""),
        ReadAloudChapterKind.introduction to Regex("""introduction"""),
        ReadAloudChapterKind.references to Regex("""references|bibliograph|works cited|literature cited"""),
        ReadAloudChapterKind.acknowledgments to Regex("""acknowledg"""),
        ReadAloudChapterKind.appendix to Regex("""appendi|supplement"""),
        ReadAloudChapterKind.conclusion to Regex("""conclu|future work|outlook"""),
    )

    /** Kinds decided by the heading's main noun, i.e. the last match ("System Level Evaluation"). */
    private val NOUN_KINDS = listOf(
        ReadAloudChapterKind.background to Regex("""background|related work|prior work|preliminar|motivation|literature review|state of the art"""),
        ReadAloudChapterKind.evaluation to Regex("""experiment|evaluation|results?\b|case\s*stud|benchmark|simulation|measurement|validation"""),
        ReadAloudChapterKind.discussion to Regex("""discussion|limitation"""),
        ReadAloudChapterKind.method to Regex("""method|approach|design|architecture|system|implementation|framework|algorithm|proposed|formulation|materials|model\b"""),
    )

    fun detect(
        segments: List<ReadAloudSegment>,
        outline: List<ReadAloudOutlineEntry>,
        headings: List<ReadAloudHeading>,
    ): List<ReadAloudChapter> {
        if (segments.isEmpty()) return emptyList()
        // Bookmarks often nest every section under one entry for the paper's title.
        val nativeRoots = outline.count { it.native && it.depth == 0 }
        val nativeTopDepth = if (nativeRoots <= 1 && outline.any { it.native && it.depth == 1 }) 1 else 0
        val kept = outline.filter { isTopLevel(it, nativeTopDepth) }
        // Headings the outline doesn't cover (e.g. "Acknowledgments" missing from PDF bookmarks)
        // are added as detected entries, so they still have to look like a top-level section.
        val keptBlocks = kept.mapTo(HashSet()) { it.block }
        val candidates = kept + headings
            .filter { it.block !in keptBlocks }
            .map { ReadAloudOutlineEntry(it.title, depth = 0, block = it.block, native = false) }
            .filter { isTopLevel(it, nativeTopDepth) }
        val chapters = candidates
            .mapNotNull { entry ->
                val start = firstSegmentAtBlock(segments, entry.block) ?: return@mapNotNull null
                ReadAloudChapter(displayTitle(entry.title), kindOf(entry.title), start)
            }
            .toMutableList()

        if (chapters.none { it.kind == ReadAloudChapterKind.abstract }) {
            // Only among the first segments of the first pages, before any section.
            val searchEnd = minOf(chapters.minOfOrNull { it.startIndex } ?: segments.size, ABSTRACT_SEARCH_SEGMENTS)
            val abstractStart = (0 until minOf(searchEnd, segments.size)).firstOrNull {
                val page = segments[it].pageIndex
                (page == null || page <= 1) && INLINE_ABSTRACT.containsMatchIn(segments[it].text)
            }
            if (abstractStart != null) {
                chapters += ReadAloudChapter("Abstract", ReadAloudChapterKind.abstract, abstractStart)
            }
        }
        if (chapters.isEmpty()) return emptyList()

        val ordered = mutableListOf<ReadAloudChapter>()
        for (chapter in chapters.sortedBy { it.startIndex }) {
            val previous = ordered.lastOrNull()
            val isDuplicate = previous != null && (
                previous.startIndex == chapter.startIndex ||
                    (chapter.startIndex - previous.startIndex <= DUPLICATE_DISTANCE &&
                        previous.kind == chapter.kind && previous.title.equals(chapter.title, ignoreCase = true))
                )
            if (!isDuplicate) ordered += chapter
        }
        if (ordered.first().startIndex > 0) {
            ordered.add(0, ReadAloudChapter("", leadingKind(ordered.first().kind), 0))
        }
        return if (ordered.size >= 2) ordered else emptyList()
    }

    /** Index in [chapters] of the chapter containing segment [segmentIndex], or -1. */
    fun indexAt(chapters: List<ReadAloudChapter>, segmentIndex: Int): Int =
        chapters.indexOfLast { it.startIndex <= segmentIndex }

    /** Index of the section start in [starts] nearest to [fraction] within [tolerance], or -1. */
    fun snapIndex(starts: List<Float>, fraction: Float, tolerance: Float): Int =
        starts.indices
            .filter { kotlin.math.abs(starts[it] - fraction) <= tolerance }
            .minByOrNull { kotlin.math.abs(starts[it] - fraction) }
            ?: -1

    fun displayTitle(raw: String): String {
        val title = raw.replace(Regex("""\s+"""), " ").trim()
            .replace(NUMBERING, "")
            .trimEnd(':', '.', ' ')
        val letters = title.filter { it.isLetter() }
        val isShouting = letters.isNotEmpty() && letters.count { it.isUpperCase() } >= letters.length * 0.8
        return if (isShouting) titleCase(title) else title
    }

    fun kindOf(title: String): ReadAloudChapterKind {
        val text = displayTitle(title).lowercase()
        FIXED_KINDS.firstOrNull { (_, pattern) -> pattern.containsMatchIn(text) }?.let { return it.first }
        return NOUN_KINDS
            .mapNotNull { (kind, pattern) -> pattern.findAll(text).lastOrNull()?.let { kind to it.range.first } }
            .maxByOrNull { it.second }
            ?.first
            ?: ReadAloudChapterKind.other
    }

    private fun isTopLevel(entry: ReadAloudOutlineEntry, nativeTopDepth: Int): Boolean {
        val title = entry.title.replace(Regex("""\s+"""), " ").trim()
        if (title.isEmpty() || title.length > MAX_TITLE_LENGTH || title.none { it.isLetter() }) return false
        if (SUBSECTION.containsMatchIn(title)) return false
        if (entry.native) return entry.depth == nativeTopDepth
        // Sentences and numbered list items mistaken for headings.
        if (title.endsWith('.') || title.split(' ').size > MAX_TITLE_WORDS) return false
        if (ROMAN.containsMatchIn(title)) return true
        ARABIC.find(title)?.let { return it.groupValues[1].toInt() in 1..MAX_SECTION_NUMBER }
        return KNOWN_SECTION.containsMatchIn(title)
    }

    private fun leadingKind(firstChapter: ReadAloudChapterKind): ReadAloudChapterKind =
        if (firstChapter.isSkippable && firstChapter != ReadAloudChapterKind.frontMatter) {
            ReadAloudChapterKind.body
        } else {
            ReadAloudChapterKind.frontMatter
        }

    /** Segment blocks are not strictly increasing: paragraphs continued across columns come out whole. */
    private fun firstSegmentAtBlock(segments: List<ReadAloudSegment>, block: Int): Int? =
        segments.indexOfFirst { it.block == block }.takeIf { it >= 0 }
            ?: segments.indexOfFirst { it.block > block }.takeIf { it >= 0 }

    private fun titleCase(text: String): String =
        text.split(' ').mapIndexed { i, word ->
            when {
                word.any { it.isDigit() } -> word
                i > 0 && word.lowercase() in SMALL_WORDS -> word.lowercase()
                else -> word.lowercase().replaceFirstChar { it.titlecase() }
            }
        }.joinToString(" ")
}
