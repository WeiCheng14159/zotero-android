package org.zotero.android.screens.reader.readaloud

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Prints the chapters detected for real papers, for checking the heuristics by eye.
 * Skipped unless READ_ALOUD_CORPUS names a folder of JSON dumps in the shape the reader bridge
 * returns ({segments:[{t,b}], outline:[{t,d,b,s}], headings:[{t,b}]}); papers stay out of the repo.
 */
class ReadAloudChaptersCorpusTest {

    @Test
    fun `print chapters for local corpus`() {
        val dir = System.getenv("READ_ALOUD_CORPUS")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        dir!!.listFiles { f -> f.extension == "json" }!!.sorted().forEach { file ->
            val json = JsonParser.parseString(file.readText()).asJsonObject
            val segments = json.getAsJsonArray("segments").map {
                val o = it.asJsonObject
                ReadAloudSegment(o["t"].asString, pageIndex = null, block = o["b"].asInt)
            }
            val outline = json.getAsJsonArray("outline").map { it.asJsonObject }
                .filter { it.has("b") && !it["b"].isJsonNull }
                .map { ReadAloudOutlineEntry(it["t"].asString, it["d"].asInt, it["b"].asInt, it.str("s") == "native" || it["n"]?.asBoolean == true) }
            val headings = json.getAsJsonArray("headings").map {
                val o = it.asJsonObject
                ReadAloudHeading(o["t"].asString, o["b"].asInt)
            }
            val chapters = ReadAloudChapters.detect(segments, outline, headings)
            println("== ${file.name} (${segments.size} segments)")
            chapters.forEachIndexed { i, c ->
                val end = chapters.getOrNull(i + 1)?.startIndex ?: segments.size
                val first = segments[c.startIndex].text.take(60)
                println("  %4d-%4d %-16s %-40s | %s".format(c.startIndex, end - 1, c.kind, c.title.ifEmpty { "<${c.kind}>" }, first))
            }
        }
    }

    private fun JsonObject.str(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString
}
