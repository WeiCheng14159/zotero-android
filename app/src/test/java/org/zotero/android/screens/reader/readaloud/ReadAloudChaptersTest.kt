package org.zotero.android.screens.reader.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.abstract
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.acknowledgments
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.appendix
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.background
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.body
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.conclusion
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.discussion
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.evaluation
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.frontMatter
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.introduction
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.method
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.other
import org.zotero.android.screens.reader.readaloud.ReadAloudChapterKind.references

class ReadAloudChaptersTest {

    /** One segment per block, with the given texts; blocks are their list positions. */
    private fun segments(vararg texts: String) =
        texts.mapIndexed { i, t -> ReadAloudSegment(text = t, pageIndex = 0, block = i) }

    private fun detected(title: String, block: Int) = ReadAloudOutlineEntry(title, depth = 0, block = block, native = false)

    private fun summary(chapters: List<ReadAloudChapter>) = chapters.map { Triple(it.title, it.kind, it.startIndex) }

    @Test
    fun `IEEE paper with flat detected outline keeps only top-level sections`() {
        val segs = segments(
            "Performance Analysis on Racetrack Memory", "Jane Doe, John Roe", "Some University",
            "Abstract—Racetrack memory has attracted attention.", "I. INTRODUCTION", "Intro text.",
            "II. BACKGROUND AND MOTIVATION", "A. Racetrack memory basics", "Basics.", "B. Motivation", "Why.",
            "III. DESIGN AND SIMULATION METHODOLOGY", "Design.", "IV. SYSTEM LEVEL EVALUATION", "A. Experimental setup",
            "Setup.", "VII. CONCLUSION", "Done.", "VIII. ACKNOWLEDGEMENTS", "Thanks.", "REFERENCES", "[1] A. Author.",
        )
        val outline = listOf(
            detected("Performance Analysis on Racetrack Memory", 0), detected("I. INTRODUCTION", 4),
            detected("II. BACKGROUND AND MOTIVATION", 6), detected("A. Racetrack memory basics", 7),
            detected("B. Motivation", 9), detected("III. DESIGN AND SIMULATION METHODOLOGY", 11),
            detected("IV. SYSTEM LEVEL EVALUATION", 13), detected("A. Experimental setup", 14),
            detected("VII. CONCLUSION", 16), detected("VIII. ACKNOWLEDGEMENTS", 18), detected("REFERENCES", 20),
        )
        assertEquals(
            listOf(
                Triple("", frontMatter, 0),
                Triple("Abstract", abstract, 3),
                Triple("Introduction", introduction, 4),
                Triple("Background and Motivation", background, 6),
                Triple("Design and Simulation Methodology", method, 11),
                Triple("System Level Evaluation", evaluation, 13),
                Triple("Conclusion", conclusion, 16),
                Triple("Acknowledgements", acknowledgments, 18),
                Triple("References", references, 20),
            ),
            summary(ReadAloudChapters.detect(segs, outline, emptyList())),
        )
    }

    @Test
    fun `arabic numbered sections with dotted subsections`() {
        val segs = segments(
            "Authors", "Abstract", "We propose.", "1. Introduction", "Intro.", "2. Related works", "Prior.",
            "3. Proposed Harmonic DenseNet", "3.1. Sparsification and weighting", "Detail.", "4. Experiments",
            "4.1. CamVid Dataset", "Numbers.", "5. Discussion", "Talk.", "6. Conclusion", "End.", "References", "[1] X.",
        )
        val outline = listOf(
            detected("Abstract", 1), detected("1. Introduction", 3), detected("2. Related works", 5),
            detected("3. Proposed Harmonic DenseNet", 7), detected("3.1. Sparsification and weighting", 8),
            detected("4. Experiments", 10), detected("4.1. CamVid Dataset", 11), detected("5. Discussion", 13),
            detected("6. Conclusion", 15), detected("References", 17),
        )
        assertEquals(
            listOf(frontMatter, abstract, introduction, background, method, evaluation, discussion, conclusion, references),
            ReadAloudChapters.detect(segs, outline, emptyList()).map { it.kind },
        )
    }

    @Test
    fun `native outline depth decides levels and inline abstract is found in the front matter`() {
        val segs = segments(
            "Citation: Doe, J.", "Article", "A Novel Prediction Model", "Abstract: Cooperative networks are promising.",
            "Keywords: radio; sensing", "1. Introduction", "Intro.", "2. Materials and Methods", "A Stacking Model",
            "Selection.", "3. Results and Discussion", "Simulation.", "4. Conclusions", "End.", "References", "1. X.",
        )
        val outline = listOf(
            ReadAloudOutlineEntry("Introduction", 0, 5, true),
            ReadAloudOutlineEntry("Materials and Methods", 0, 7, true),
            ReadAloudOutlineEntry("A Stacking Model", 1, 8, true),
            ReadAloudOutlineEntry("Results and Discussion", 0, 10, true),
            ReadAloudOutlineEntry("Conclusions", 0, 12, true),
            ReadAloudOutlineEntry("References", 0, 14, true),
        )
        assertEquals(
            listOf(
                Triple("", frontMatter, 0),
                Triple("Abstract", abstract, 3),
                Triple("Introduction", introduction, 5),
                Triple("Materials and Methods", method, 7),
                Triple("Results and Discussion", discussion, 10),
                Triple("Conclusions", conclusion, 12),
                Triple("References", references, 14),
            ),
            summary(ReadAloudChapters.detect(segs, outline, emptyList())),
        )
    }

    @Test
    fun `section headings missing from a native outline are added`() {
        val segs = segments("Title", "ABSTRACT", "Text.", "CCS CONCEPTS", "1 INTRODUCTION", "Text.", "ACKNOWLEDGMENTS", "Thanks.", "REFERENCES", "[1]")
        val outline = listOf(
            ReadAloudOutlineEntry("Abstract", 0, 1, true),
            ReadAloudOutlineEntry("1 Introduction", 0, 4, true),
            ReadAloudOutlineEntry("References", 0, 8, true),
        )
        val headings = listOf(
            ReadAloudHeading("Title", 0), ReadAloudHeading("ABSTRACT", 1), ReadAloudHeading("CCS CONCEPTS", 3),
            ReadAloudHeading("1 INTRODUCTION", 4), ReadAloudHeading("ACKNOWLEDGMENTS", 6), ReadAloudHeading("REFERENCES", 8),
        )
        assertEquals(
            listOf("", "Abstract", "Introduction", "Acknowledgments", "References"),
            ReadAloudChapters.detect(segs, outline, headings).map { it.title },
        )
    }

    @Test
    fun `sections nested under a single title bookmark are used`() {
        val segs = segments("Title", "By me", "1 Introduction", "Text.", "2 Method", "Text.", "References", "[1]")
        val outline = listOf(
            ReadAloudOutlineEntry("A Paper Title", 0, 0, true),
            ReadAloudOutlineEntry("1 Introduction", 1, 2, true),
            ReadAloudOutlineEntry("2 Method", 1, 4, true),
            ReadAloudOutlineEntry("References", 1, 6, true),
        )
        assertEquals(
            listOf(frontMatter, introduction, method, references),
            ReadAloudChapters.detect(segs, outline, emptyList()).map { it.kind },
        )
    }

    @Test
    fun `abstract is only looked for near the start and needs a separator`() {
        val filler = List(60) { "Body sentence." }.toTypedArray()
        val segs = segments("Title", *filler, "Summary statistics are shown in Table 2.", *filler, "References", "[1]")
        val outline = listOf(detected("References", segs.size - 2))
        assertEquals(listOf(body, references), ReadAloudChapters.detect(segs, outline, emptyList()).map { it.kind })
    }

    @Test
    fun `sentences that start with a number are not sections`() {
        val segs = segments("Title", "1 Introduction", "Text.", "1. We propose a new method that is fast.", "Text.", "2 Results", "Text.")
        val outline = listOf(
            detected("1 Introduction", 1), detected("1. We propose a new method that is fast.", 3), detected("2 Results", 5),
        )
        assertEquals(listOf("", "Introduction", "Results"), ReadAloudChapters.detect(segs, outline, emptyList()).map { it.title })
    }

    @Test
    fun `the same section found twice is kept once`() {
        val segs = segments("Title", "1 Introduction", "1 INTRODUCTION", "Text.", "2 Method", "Text.")
        val outline = listOf(ReadAloudOutlineEntry("1 Introduction", 0, 1, true), ReadAloudOutlineEntry("2 Method", 0, 4, true))
        val headings = listOf(ReadAloudHeading("1 INTRODUCTION", 2))
        assertEquals(listOf(0, 1, 4), ReadAloudChapters.detect(segs, outline, headings).map { it.startIndex })
    }

    @Test
    fun `segment blocks out of order still map to the right segment`() {
        // A paragraph continued across columns is emitted before the caption it skipped.
        val segs = listOf(
            ReadAloudSegment("Title", 0, 0), ReadAloudSegment("Para.", 0, 1), ReadAloudSegment("Continued.", 0, 4),
            ReadAloudSegment("Caption.", 0, 2), ReadAloudSegment("2 Method", 0, 3), ReadAloudSegment("Text.", 0, 5),
        )
        val outline = listOf(detected("1 Introduction", 1), detected("2 Method", 3))
        assertEquals(listOf(0, 1, 4), ReadAloudChapters.detect(segs, outline, emptyList()).map { it.startIndex })
    }

    @Test
    fun `junk detected headings are ignored`() {
        val segs = segments(
            "Title", "1 Introduction", "Text.", "Following Eq. 1, the prefill latency bound is", "More.",
            "1.Recovery error:", "Even more.", "1977. [See Section 3.1 on using gradient descent]", "∗Co-Primary Authors",
            "CCS CONCEPTS", "2 Evaluation", "Results.", "References", "[1] X.",
        )
        val outline = listOf(
            detected("Title", 0), detected("1 Introduction", 1), detected("Following Eq. 1, the prefill latency bound is", 3),
            detected("1.Recovery error:", 5), detected("1977. [See Section 3.1 on using gradient descent]", 7),
            detected("∗Co-Primary Authors", 8), detected("CCS CONCEPTS", 9), detected("2 Evaluation", 10),
            detected("References", 12),
        )
        assertEquals(
            listOf("", "Introduction", "Evaluation", "References"),
            ReadAloudChapters.detect(segs, outline, emptyList()).map { it.title },
        )
    }

    @Test
    fun `essay without sections starts with the main text rather than front matter`() {
        val segs = segments("Author name", "Blog", "Who Invented It?", "Body.", "Body.", "Acknowledgments", "Thanks.", "References", "[1]")
        val outline = listOf(detected("Who Invented It?", 2), detected("Acknowledgments", 5), detected("References", 7))
        assertEquals(
            listOf(Triple("", body, 0), Triple("Acknowledgments", acknowledgments, 5), Triple("References", references, 7)),
            summary(ReadAloudChapters.detect(segs, outline, emptyList())),
        )
    }

    @Test
    fun `headings are used when there is no outline`() {
        val segs = segments("Title", "ABSTRACT", "Short.", "1 INTRODUCTION", "Text.", "2 RELATED WORK", "Text.", "APPENDIX A", "More.")
        val headings = listOf(
            ReadAloudHeading("Title", 0), ReadAloudHeading("ABSTRACT", 1), ReadAloudHeading("1 INTRODUCTION", 3),
            ReadAloudHeading("2 RELATED WORK", 5), ReadAloudHeading("APPENDIX A", 7),
        )
        assertEquals(
            listOf(frontMatter, abstract, introduction, background, appendix),
            ReadAloudChapters.detect(segs, emptyList(), headings).map { it.kind },
        )
    }

    @Test
    fun `chapters map to the first segment at or after their block`() {
        // Blocks 2 and 4 have no segments of their own (e.g. figures).
        val segs = listOf(
            ReadAloudSegment("Title", 0, block = 0), ReadAloudSegment("By me", 0, block = 1),
            ReadAloudSegment("Intro.", 0, block = 3), ReadAloudSegment("Method.", 1, block = 5),
        )
        val outline = listOf(detected("1 Introduction", 2), detected("2 Method", 4))
        assertEquals(listOf(0, 2, 3), ReadAloudChapters.detect(segs, outline, emptyList()).map { it.startIndex })
    }

    @Test
    fun `too little structure yields no chapters`() {
        val segs = segments("Just", "some", "text")
        assertTrue(ReadAloudChapters.detect(segs, emptyList(), emptyList()).isEmpty())
        assertTrue(ReadAloudChapters.detect(segs, listOf(detected("Random words here", 1)), emptyList()).isEmpty())
    }

    @Test
    fun `titles are cleaned for display`() {
        assertEquals("Introduction", ReadAloudChapters.displayTitle("I. INTRODUCTION"))
        assertEquals("Related Work", ReadAloudChapters.displayTitle("2 RELATED WORK"))
        assertEquals("MIMORPH Architecture", ReadAloudChapters.displayTitle("2 MIMORPH Architecture"))
        assertEquals("Conclusions and Future Work", ReadAloudChapters.displayTitle("6  CONCLUSIONS AND FUTURE WORK"))
        assertEquals("Materials and Methods", ReadAloudChapters.displayTitle("2. Materials and Methods:"))
    }

    @Test
    fun `kinds follow the heading's main noun`() {
        val cases = mapOf(
            "Background and Motivation" to background,
            "Design and Simulation Methodology" to method,
            "System Level Evaluation" to evaluation,
            "Results and Discussion" to discussion,
            "Conclusions and Future Work" to conclusion,
            "Proposed Harmonic DenseNet" to method,
            "CASESTUDY1: LLAMA3.2-1B" to evaluation,
            "Related Work" to background,
            "Hybrid Ports Optimization" to other,
            "Bibliography" to references,
            "Supplementary Material" to appendix,
        )
        cases.forEach { (title, kind) -> assertEquals(title, kind, ReadAloudChapters.kindOf(title)) }
    }

    @Test
    fun `back matter kinds are skippable`() {
        assertTrue(listOf(frontMatter, acknowledgments, references, appendix).all { it.isSkippable })
        assertTrue(listOf(abstract, introduction, method, evaluation, conclusion, body, other).none { it.isSkippable })
    }

    @Test
    fun `seeking near a section start snaps to it`() {
        val starts = listOf(0f, 0.1f, 0.5f)
        assertEquals(1, ReadAloudChapters.snapIndex(starts, 0.115f, tolerance = 0.02f))
        assertEquals(2, ReadAloudChapters.snapIndex(starts, 0.49f, tolerance = 0.02f))
        assertEquals(-1, ReadAloudChapters.snapIndex(starts, 0.3f, tolerance = 0.02f))
        assertEquals(0, ReadAloudChapters.snapIndex(starts, 0.005f, tolerance = 0.02f))
        assertEquals(-1, ReadAloudChapters.snapIndex(emptyList(), 0.1f, tolerance = 0.02f))
    }

    @Test
    fun `current chapter is the last one starting at or before a segment`() {
        val chapters = listOf(ReadAloudChapter("", frontMatter, 0), ReadAloudChapter("Intro", introduction, 5))
        assertEquals(0, ReadAloudChapters.indexAt(chapters, 4))
        assertEquals(1, ReadAloudChapters.indexAt(chapters, 5))
        assertEquals(1, ReadAloudChapters.indexAt(chapters, 99))
        assertEquals(-1, ReadAloudChapters.indexAt(emptyList(), 3))
    }
}
