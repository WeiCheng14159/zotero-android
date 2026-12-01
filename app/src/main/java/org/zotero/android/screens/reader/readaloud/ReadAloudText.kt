package org.zotero.android.screens.reader.readaloud

import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure helpers for Read Aloud: splitting text into utterances the TTS engine accepts,
 * estimating listening time and formatting it, and picking a voice language.
 */
object ReadAloudText {

    /** Playback speeds offered by the speed button, in cycling order. */
    val SPEEDS: List<Float> = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    /**
     * Average characters spoken per second at 1x by typical engines
     * (~165 words per minute at ~5.8 characters per word, including spaces).
     */
    private const val CHARS_PER_SECOND_AT_1X = 16.0

    private val SENTENCE_BREAK = Regex("""(?<=[.!?;:])\s+""")
    private val WHITESPACE = Regex("""\s+""")

    /** Languages whose default voice would butcher an English paper. */
    private val NON_LATIN_LANGUAGES = setOf(
        "zh", "ja", "ko", "ru", "uk", "bg", "sr", "el", "ar", "fa", "he", "hi", "bn", "th",
        "ta", "te", "ml", "kn", "mr", "gu", "pa", "ka", "hy", "am", "my", "km", "lo", "ne", "si",
    )

    fun normalize(text: String): String = text.replace(WHITESPACE, " ").trim()

    /**
     * Splits [text] into pieces of at most [maxLength] characters, preferring sentence
     * boundaries, then word boundaries, then a hard cut. Blank input yields no pieces.
     */
    fun splitForSpeech(text: String, maxLength: Int): List<String> {
        require(maxLength > 0) { "maxLength must be positive" }
        val normalized = normalize(text)
        if (normalized.isEmpty()) return emptyList()
        if (normalized.length <= maxLength) return listOf(normalized)

        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in normalized.split(SENTENCE_BREAK)) {
            for (part in splitLongRun(sentence, maxLength)) {
                val needed = if (current.isEmpty()) part.length else current.length + 1 + part.length
                if (needed > maxLength) {
                    pieces += current.toString()
                    current.setLength(0)
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(part)
            }
        }
        if (current.isNotEmpty()) pieces += current.toString()
        return pieces
    }

    private fun splitLongRun(run: String, maxLength: Int): List<String> {
        if (run.length <= maxLength) return listOf(run)
        val result = mutableListOf<String>()
        var rest = run
        while (rest.length > maxLength) {
            val cut = rest.lastIndexOf(' ', maxLength).takeIf { it > 0 } ?: maxLength
            result += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) result += rest
        return result
    }

    /** Estimated time to speak [characters] at [speed]x, in milliseconds. */
    fun estimateDurationMs(characters: Int, speed: Float): Long {
        if (characters <= 0) return 0L
        val effectiveSpeed = if (speed > 0f) speed else 1f
        return (characters / (CHARS_PER_SECOND_AT_1X * effectiveSpeed) * 1000.0).roundToLong()
    }

    /** Formats a duration as m:ss, or h:mm:ss when it is an hour or longer. */
    fun formatDuration(ms: Long): String {
        val totalSeconds = max(0L, ms) / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun formatSpeed(speed: Float): String {
        val text = if (speed % 1f == 0f) {
            String.format(Locale.US, "%.1f", speed)
        } else {
            String.format(Locale.US, "%.2f", speed).trimEnd('0')
        }
        return "$text×"
    }

    fun nextSpeed(current: Float): Float {
        val index = SPEEDS.indexOfFirst { it >= current - 0.001f }
        return if (index == -1 || index == SPEEDS.lastIndex) SPEEDS.first() else SPEEDS[index + 1]
    }

    /**
     * Index of the segment that contains character [charOffset] of the document,
     * given the cumulative character offset at which each segment starts.
     */
    fun segmentIndexForOffset(segmentStarts: List<Int>, charOffset: Int): Int {
        if (segmentStarts.isEmpty()) return -1
        var low = 0
        var high = segmentStarts.lastIndex
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (segmentStarts[mid] <= charOffset) low = mid else high = mid - 1
        }
        return low
    }

    /**
     * The device language is used unless the text is clearly Latin-script while the
     * device language uses another script, in which case English is a far better guess.
     */
    fun chooseLocale(sample: String, deviceLocale: Locale): Locale {
        if (deviceLocale.language !in NON_LATIN_LANGUAGES) return deviceLocale
        var letters = 0
        var latin = 0
        for (char in sample) {
            if (!char.isLetter()) continue
            letters++
            if (char in 'a'..'z' || char in 'A'..'Z') latin++
        }
        if (letters < 20) return deviceLocale
        return if (latin.toDouble() / letters >= 0.9) Locale.ENGLISH else deviceLocale
    }
}
