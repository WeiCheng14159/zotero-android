package org.zotero.android.screens.reader.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReadAloudTextTest {

    @Test
    fun `short text is returned as a single normalized piece`() {
        assertEquals(listOf("Hello world."), ReadAloudText.splitForSpeech("  Hello \n world.  ", 100))
    }

    @Test
    fun `blank text yields no pieces`() {
        assertEquals(emptyList<String>(), ReadAloudText.splitForSpeech(" \n\t ", 100))
    }

    @Test
    fun `long text is split at sentence boundaries`() {
        val text = "First sentence here. Second sentence here. Third sentence here."
        val pieces = ReadAloudText.splitForSpeech(text, 45)
        assertEquals(listOf("First sentence here. Second sentence here.", "Third sentence here."), pieces)
    }

    @Test
    fun `run without sentence breaks is split at word boundaries and never exceeds the limit`() {
        val text = (1..200).joinToString(" ") { "word$it" }
        val pieces = ReadAloudText.splitForSpeech(text, 50)
        assertTrue(pieces.all { it.length <= 50 })
        assertEquals(ReadAloudText.normalize(text), pieces.joinToString(" "))
    }

    @Test
    fun `a single huge token is hard cut`() {
        val pieces = ReadAloudText.splitForSpeech("x".repeat(120), 50)
        assertEquals(listOf(50, 50, 20), pieces.map { it.length })
    }

    @Test
    fun `duration scales inversely with speed`() {
        val normal = ReadAloudText.estimateDurationMs(1600, 1f)
        assertEquals(100_000L, normal)
        assertEquals(50_000L, ReadAloudText.estimateDurationMs(1600, 2f))
        assertEquals(0L, ReadAloudText.estimateDurationMs(0, 1f))
    }

    @Test
    fun `durations are formatted as minutes and seconds or hours`() {
        assertEquals("0:00", ReadAloudText.formatDuration(-5))
        assertEquals("0:07", ReadAloudText.formatDuration(7_900))
        assertEquals("12:05", ReadAloudText.formatDuration(725_000))
        assertEquals("1:02:03", ReadAloudText.formatDuration(3_723_000))
    }

    @Test
    fun `speeds cycle and wrap around`() {
        assertEquals(1.25f, ReadAloudText.nextSpeed(1.0f))
        assertEquals(0.75f, ReadAloudText.nextSpeed(2.0f))
        assertEquals(1.0f, ReadAloudText.nextSpeed(0.75f))
        assertEquals("1.0×", ReadAloudText.formatSpeed(1f))
        assertEquals("1.25×", ReadAloudText.formatSpeed(1.25f))
        assertEquals("1.5×", ReadAloudText.formatSpeed(1.5f))
    }

    @Test
    fun `segment index is found from a character offset`() {
        val starts = listOf(0, 10, 25, 40)
        assertEquals(0, ReadAloudText.segmentIndexForOffset(starts, 0))
        assertEquals(0, ReadAloudText.segmentIndexForOffset(starts, 9))
        assertEquals(1, ReadAloudText.segmentIndexForOffset(starts, 10))
        assertEquals(2, ReadAloudText.segmentIndexForOffset(starts, 39))
        assertEquals(3, ReadAloudText.segmentIndexForOffset(starts, 1000))
        assertEquals(-1, ReadAloudText.segmentIndexForOffset(emptyList(), 3))
    }

    @Test
    fun `english paper on a chinese device is read in english`() {
        val sample = "We propose a novel method for channel estimation in massive MIMO systems."
        assertEquals(Locale.ENGLISH, ReadAloudText.chooseLocale(sample, Locale.CHINA))
    }

    @Test
    fun `chinese text on a chinese device keeps the device language`() {
        val sample = "我们提出了一种用于大规模多输入多输出系统中信道估计的新方法，并进行了实验验证。"
        assertEquals(Locale.CHINA, ReadAloudText.chooseLocale(sample, Locale.CHINA))
    }

    @Test
    fun `latin script device language is always kept`() {
        assertEquals(Locale.GERMANY, ReadAloudText.chooseLocale("An English sentence that is long enough.", Locale.GERMANY))
    }
}
