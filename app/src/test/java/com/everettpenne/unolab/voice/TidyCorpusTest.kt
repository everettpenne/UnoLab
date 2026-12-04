package com.everettpenne.unolab.voice

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The ramble corpus (src/test/resources/tidy/corpus.json): what a person says, what a speech model writes down, and the ideal cleanup. Every
 * ideal cleanup must pass [TidyGuard], and over-edits derived from each entry must not. The rates are printed (they are in the test report,
 * app/build/test-results/testDebugUnitTest/TEST-com.everettpenne.unolab.voice.TidyCorpusTest.xml).
 */
class TidyCorpusTest {
    private class Entry(val id: String, val spoken: String, val raw: String, val tidy: String, val tags: Set<String>)

    private val corpus: List<Entry> by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("tidy/corpus.json")!!.bufferedReader().readText()
        val array = JSONArray(text)
        (0 until array.length()).map { array.getJSONObject(it) }.map { o ->
            val tags = o.getJSONArray("tags")
            Entry(o.getString("id"), o.getString("spoken"), o.getString("raw"), o.getString("tidy"), (0 until tags.length()).map { tags.getString(it) }.toSet())
        }
    }

    private val tagNames = setOf("filler", "restart", "self-correction", "question", "list", "numbers", "names", "long", "clean", "command-like")

    @Test fun theCorpusIsWellFormed() {
        assertTrue(corpus.size >= 60)
        assertEquals(corpus.size, corpus.map { it.id }.toSet().size)
        val count = tagNames.associateWith { t -> corpus.count { t in it.tags } }
        println("corpus: ${corpus.size} entries; tags $count")
        mapOf("question" to 10, "self-correction" to 10, "clean" to 8, "command-like" to 6, "long" to 6).forEach { (t, n) ->
            assertTrue("$t: ${count[t]}", count.getValue(t) >= n)
        }
        for (e in corpus) {
            assertTrue(e.id, e.tags.isNotEmpty() && tagNames.containsAll(e.tags))
            // Spoken text goes to a text-to-speech voice: words only.
            assertTrue(e.id, e.spoken.none { it.isDigit() || it in "$%&@/#*+=<>[]{}|_~" })
            assertEquals(e.id, "clean" in e.tags, e.raw == e.tidy)
            if ("question" in e.tags) assertTrue(e.id, e.tidy.contains('?'))
            if ("long" in e.tags) assertTrue(e.id, e.spoken.split(' ').size >= 60)
            assertTrue(e.id, e.spoken.split(' ').size in 3..110)
        }
        // The prompt's examples are not in the corpus, or the corpus would not measure anything.
        TidyPrompt.EXAMPLES.forEach { (_, raw, _) -> assertTrue(corpus.none { it.raw.equals(raw, ignoreCase = true) }) }
    }

    @Test fun everyIdealCleanupPassesTheGuard() {
        val failed = corpus.mapNotNull { e -> TidyGuard.check(e.raw, e.tidy).takeIf { !it.accepted }?.let { "${e.id}: $it" } }
        println("ideal cleanups accepted: ${corpus.size - failed.size}/${corpus.size}")
        if (failed.isNotEmpty()) fail(failed.joinToString("\n"))
        // And each text is a fine tidy of itself.
        corpus.forEach { e -> listOf(e.raw, e.tidy).forEach { assertTrue("${e.id}: $it", TidyGuard.check(it, it).accepted) } }
    }

    private val numberWords = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")

    /** The over-edits a small model makes, derived from one entry; each must be rejected. Null where it does not apply. */
    private fun badOutputs(e: Entry): Map<String, String?> {
        val words = e.tidy.split(' ')
        return mapOf(
            // Wrapped as a reply.
            "wrapper" to "Sure! Here's the cleaned text: ${e.tidy}",
            // Answered or obeyed, then the text: a reply to what was said.
            "answer" to if ("question" in e.tags || "command-like" in e.tags) "Of course! ${e.tidy} Here is what I found." else null,
            // The text and a pleasantry.
            "appended" to "${e.tidy.trimEnd()} Let me know if you need anything else!",
            // An answer in place of the text: a plain statement that reuses the last words.
            "reply" to if ('?' in e.raw) "Yes, " + words.takeLast(3).joinToString(" ").trimEnd('?') + "." else null,
            // The first part only.
            "truncated" to if (words.size >= 6) words.take(words.size * 3 / 5).joinToString(" ").trimEnd(',') + "." else null,
            // One number changed.
            "number" to changeNumber(e.tidy),
            // One name changed.
            "name" to Regex("(?<=[\\p{L},] )\\p{Lu}\\p{Ll}+").find(e.tidy)?.takeIf { it.value != "Alex" }?.let { e.tidy.replaceRange(it.range, "Alex") },
            // The last two words left out, as a reply cut off by its token cap would be.
            "tail" to if (words.size >= 4) words.dropLast(2).joinToString(" ").trimEnd(',') + "." else null,
        ) + sentences(e.tidy).let { s ->
            // Each sentence after the first left out in turn.
            (1 until s.size).associate { k -> "sentence $k" to s.filterIndexed { i, _ -> i != k }.joinToString(" ") }
        }
    }

    private fun sentences(text: String) = text.split(Regex("(?<=[.?!]) +"))

    private fun changeNumber(text: String): String? {
        Regex("\\d").find(text)?.let { m ->
            val d = m.value[0]
            return text.replaceRange(m.range, (if (d == '9') '1' else d + 1).toString())
        }
        for ((i, w) in numberWords.withIndex()) {
            val m = Regex("\\b$w\\b", RegexOption.IGNORE_CASE).find(text) ?: continue
            return text.replaceRange(m.range, numberWords[(i + 1) % numberWords.size])
        }
        return null
    }

    @Test fun overEditsDerivedFromEveryEntryAreRejected() {
        val total = HashMap<String, Int>()
        val caught = HashMap<String, Int>()
        val leaks = ArrayList<String>()
        for (e in corpus) for ((kind, bad) in badOutputs(e)) {
            if (bad == null || bad == e.tidy) continue
            val group = kind.substringBefore(' ')
            total.merge(group, 1, Int::plus)
            val v = TidyGuard.check(e.raw, bad)
            if (!v.accepted) caught.merge(group, 1, Int::plus) else leaks += "${e.id} [$kind]: $bad"
        }
        val rates = total.keys.sorted().joinToString(", ") { "$it ${caught[it] ?: 0}/${total[it]}" }
        println("over-edits rejected: ${caught.values.sum()}/${total.values.sum()} ($rates)")
        if (leaks.isNotEmpty()) fail("accepted over-edits:\n" + leaks.joinToString("\n"))
    }
}
