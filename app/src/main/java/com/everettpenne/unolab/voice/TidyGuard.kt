package com.everettpenne.unolab.voice

/**
 * Decides whether the small model's tidied text may replace what the speech model wrote down. The rewrite is meant to take out fillers
 * ("um", "you know"), stutters and false starts, apply the speaker's own corrections ("Tuesday, no wait, Thursday") and fix punctuation, and
 * nothing else. A 0.8–2B model sometimes does more: it answers a dictated question, obeys a dictated request, drops a clause, invents a word
 * or "improves" the wording. This check is deterministic and conservative: a false reject only means the person keeps the raw text, while a
 * false accept loses their words. Pure, so it is unit-tested against a hand-written corpus (src/test/resources/tidy/corpus.json).
 *
 * How it works. Both texts are cut into atoms, the same way on both sides: lower case, contractions spelled out ("I'm" is "i am"), number
 * words read as numbers ("seven forty-five" is 7 45, as "7:45" is), "$25" as 25 dollars, "15%" as 15 percent, "p.m." as pm, links and email
 * addresses as their parts. Words the other side joins or splits ("every day" and "everyday", "e-mail" and "email", "twenty twenty six" and
 * "2026") are joined. The atoms are then aligned in order (a longest common subsequence that, when a word repeats, keeps the later copy, as
 * a cleanup keeps the restarted version). Then:
 *
 * - Every tidy atom must be aligned with the raw text. An unaligned one that the raw text has elsewhere is a reordering (a question turned
 *   into a statement, "is it" into "it is"); a new number, name or link is a change; a new negation is never allowed; and other new words
 *   are allowed only from a short list of grammar words ([ADDABLE]: articles, "and", "to", "is"…), at most one in ten tidy words and four
 *   in all. Anything else new (an answer, a summary, a paraphrase, a pleasantry) is rejected.
 * - Every raw atom must survive, unless it is excused: a filler ("um", "uh", and in context "like", "so", "well", "okay", "you know", "sort
 *   of", "kind of", "basically"), a repeat of a word kept within five words of it (stutters and restarts), a correction cue ("no wait",
 *   "sorry", "actually", "I mean", "scratch that", "make that", "or rather"…) or a word just before one (the retracted side). A dropped
 *   number, name (a capitalised word not at a sentence start), link or negation that is not excused rejects the text. Of the rest, a few
 *   grammar words may go ([FUNCTION], two or a fifth of them) and at most [MAX_CONTENT_LOSS] of the content words (none below 13). Where
 *   they go matters too: a whole sentence, two content words from one sentence, or either of the last two words (a reply cut off by its
 *   token cap) is a reject however long the text.
 * - A correction retracts only a few words: no more than two more than its replacement has (six at most, inside its sentence), or the
 *   previous sentence for "scratch that", "never mind" and "no wait" at a sentence start. "Sorry", "no" and "actually" are cues only after
 *   a pause (a comma) mid-sentence,
 *   and a retracted number or name is excused only if the replacement has one of the same kind: "Tuesday, no wait, Thursday" may lose
 *   Tuesday, but "50 dollars, actually that's fine" may not lose the 50.
 * - Very short input (four words or fewer, fillers aside) may only lose fillers and gain nothing.
 * - Before any of that: empty output, chat-format tokens, markdown, labels ("Output:"), new brackets or line breaks, a reply wrapper ("Sure,
 *   here is…", "Here's the cleaned text"), a question mark lost, or output more than a tenth (plus eight characters) longer than the raw
 *   text are rejected.
 *
 * Known gaps (see TidyGuardTest): a grammar word swapped for another ("is" for "was"), one content word dropped mid-sentence from a long
 * text, "like" dropped where it meant "similar to", and a plausible-looking retraction ("I love you, actually I'm busy") are still accepted.
 * Known false rejects: a correction spliced into the middle ("a dozen eggs, make that two dozen" as "two dozen eggs") and spelling fixes
 * the speech model got wrong ("its" to "it's", "lets" to "let's").
 */
object TidyGuard {
    enum class Reason {
        /** Nothing to check, or nothing came back. */
        EMPTY,
        /** Too long to align cheaply; keep the raw text. */
        UNCHECKABLE,
        /** Chat-format tokens, markdown, labels, new brackets or line breaks. */
        ARTIFACT,
        /** The model replied ("Sure, here is…") instead of returning the text. */
        REPLY,
        /** Longer than the raw text by more than a small margin. */
        TOO_LONG,
        /** The raw text asked something and the tidy text no longer does. */
        QUESTION_LOST,
        /** A word the raw text does not have (an answer, an invention, a paraphrase), or too many grammar words. */
        ADDED,
        /** A number, name, link or negation that the raw text does not have. */
        CHANGED,
        /** Raw words in a different order. */
        REORDERED,
        /** A number, name, link or negation dropped outside a correction. */
        KEY_DROPPED,
        /** Too many words dropped that are not fillers, repeats or retracted. */
        TOO_SHORT,
    }

    sealed interface Verdict {
        val accepted: Boolean

        data object Accept : Verdict {
            override val accepted = true
        }

        data class Reject(val reason: Reason, val detail: String) : Verdict {
            override val accepted = false
        }
    }

    /** At most this share of the raw text's content words may be dropped without an excuse (so none below 13 content words). */
    const val MAX_CONTENT_LOSS = .08

    /** Inputs this short (in atoms that are not fillers) may only lose fillers. */
    const val SHORT = 4

    /** A dropped word is a stutter or restart if the same word is kept this close to it. */
    const val TWIN_DISTANCE = 5

    /** The alignment is quadratic: longer texts are not checked (a few minutes of speech is about 600). */
    const val MAX_ATOMS = 1500

    /** The tidy text may be this much longer than the raw text (punctuation, capitals), plus [LENGTH_SLACK] characters. */
    const val LENGTH_MARGIN = .1
    const val LENGTH_SLACK = 8

    fun check(raw: String, tidy: String): Verdict = try {
        verdict(raw, tidy)
    } catch (e: RuntimeException) {
        Verdict.Reject(Reason.UNCHECKABLE, e.toString())
    }

    private fun reject(reason: Reason, detail: String) = Verdict.Reject(reason, detail)

    private fun verdict(rawText: String, tidyText: String): Verdict {
        val rawT = rawText.trim()
        val tidyT = tidyText.trim()
        if (rawT.isEmpty() || tidyT.isEmpty()) return reject(Reason.EMPTY, "blank")
        artifact(rawT, tidyT)?.let { return reject(Reason.ARTIFACT, it) }
        reply(rawT, tidyT)?.let { return reject(Reason.REPLY, it) }
        if (tidyT.length > rawT.length * (1 + LENGTH_MARGIN) + LENGTH_SLACK) return reject(Reason.TOO_LONG, "${tidyT.length} > ${rawT.length}")
        if (tidyT.count { it == '?' } < rawT.count { it == '?' }) return reject(Reason.QUESTION_LOST, "question mark gone")

        val raw = numbers(atoms(rawT))
        val tidy = numbers(atoms(tidyT))
        if (tidy.isEmpty()) return reject(Reason.EMPTY, "no words")
        if (raw.isEmpty()) return reject(Reason.ADDED, "raw has no words")
        if (raw.size > MAX_ATOMS || tidy.size > MAX_ATOMS) return reject(Reason.UNCHECKABLE, "${raw.size} atoms")
        val rawSet = raw.mapTo(HashSet()) { it.text }
        val tidySet = tidy.mapTo(HashSet()) { it.text }
        join(raw, tidySet, rawSet)
        join(tidy, rawSet, tidySet)

        val filler = fillers(raw)
        val cues = cues(raw, filler)
        val cueWord = BooleanArray(raw.size)
        val window = arrayOfNulls<Set<Kind>>(raw.size)
        for (cue in cues) {
            for (k in cue.start until cue.end) cueWord[k] = true
            for (k in cue.windowStart until cue.start) if (window[k] == null) window[k] = cue.kinds else window[k] = window[k]!! + cue.kinds
        }
        val strict = raw.indices.count { !filler[it] } <= SHORT

        val (rawHit, tidyHit) = align(raw, tidy)

        // What was left out of the raw text, and whether it is excused.
        val unexcused = HashMap<String, Int>()
        val lost = BooleanArray(raw.size)
        val excused = BooleanArray(raw.size)
        var functionDrops = 0
        var contentDrops = 0
        var content = 0
        for (i in raw.indices) {
            val a = raw[i]
            val kind = a.key()
            if (rawHit[i]) {
                if (!filler[i] && kind == null && a.text !in FUNCTION && !a.negation()) content++
                continue
            }
            if (filler[i]) continue
            if (!strict) {
                val w = window[i]
                if (cueWord[i] || twin(raw, rawHit, i) || (w != null && (kind == null || kind in w))) { excused[i] = true; continue }
            }
            unexcused.merge(a.text, 1, Int::plus)
            lost[i] = true
            when {
                kind != null || a.negation() -> return reject(Reason.KEY_DROPPED, a.text)
                strict -> return reject(Reason.TOO_SHORT, "short input lost \"${a.text}\"")
                a.text in FUNCTION -> functionDrops++
                else -> { contentDrops++; content++ }
            }
        }

        // What the tidy text has that is not aligned with the raw text.
        var added = 0
        for (j in tidy.indices) {
            if (tidyHit[j]) continue
            val b = tidy[j]
            val left = unexcused[b.text] ?: 0
            when {
                left > 0 -> return reject(Reason.REORDERED, b.text)
                raw.any { it.text == b.text } && b.text !in ADDABLE -> return reject(Reason.REORDERED, b.text)
                b.negation() -> return reject(Reason.CHANGED, b.text)
                b.key() != null -> return reject(Reason.CHANGED, b.text)
                b.text in ADDABLE && !strict -> added++
                else -> return reject(Reason.ADDED, b.text)
            }
        }
        if (added > minOf(4, maxOf(1, tidy.size / 10))) return reject(Reason.ADDED, "$added grammar words added")
        structure(raw, filler, excused, lost)?.let { return reject(Reason.TOO_SHORT, it) }
        val functionCount = raw.indices.count { !filler[it] && raw[it].text in FUNCTION }
        if (functionDrops > maxOf(2, functionCount / 5)) return reject(Reason.TOO_SHORT, "$functionDrops grammar words dropped")
        if (contentDrops > (content * MAX_CONTENT_LOSS).toInt()) return reject(Reason.TOO_SHORT, "$contentDrops of $content content words dropped")
        return Verdict.Accept
    }

    /**
     * Where the unexcused drops are, beside how many: a whole sentence gone, two content words from one sentence, or either of the last two
     * words (what a reply cut off by its token cap, or stopped early, looks like) are each enough to reject, however long the text.
     */
    private fun structure(raw: List<Atom>, filler: BooleanArray, excused: BooleanArray, lost: BooleanArray): String? {
        val tail = raw.indices.filter { !filler[it] }.takeLast(2)
        tail.firstOrNull { lost[it] }?.let { return "the end (\"${raw[it].text}\") dropped" }
        for ((sentence, idx) in raw.indices.filter { !filler[it] && !excused[it] }.groupBy { raw[it].sentence }) {
            if (idx.all { lost[it] }) return "sentence ${sentence + 1} dropped"
            if (idx.count { lost[it] && raw[it].text !in FUNCTION } >= 2) return "two content words dropped from sentence ${sentence + 1}"
        }
        return null
    }

    // ---- Surface checks, on the strings.

    private val ARTIFACTS = listOf(
        Regex("<\\|"), Regex("(?i)<\\s*/?\\s*think"), Regex("(?i)im_start|im_end|endoftext"), Regex("```"), Regex("\\*\\*"),
        Regex("(?i)<\\s*/?\\s*(dictation|before|text)\\s*>"), Regex("(?m)^\\s*#{1,6}\\s"),
    )
    private val LINE_MARKS = Regex("(?m)^\\s*([-*•]|\\d+[.)])\\s")
    private val LABEL = Regex("(?im)^\\s*(raw|clean|cleaned|cleaned text|cleaned up|tidy|tidied|output|input|text|dictation|answer|result|corrected|corrected text)\\s*:")

    private fun artifact(raw: String, tidy: String): String? {
        ARTIFACTS.firstOrNull { it.containsMatchIn(tidy) }?.let { return it.pattern }
        if (LINE_MARKS.containsMatchIn(tidy) && !LINE_MARKS.containsMatchIn(raw)) return "list marks"
        LABEL.find(tidy)?.let { m -> if (!raw.lowercase().contains(m.groupValues[1])) return "label ${m.value.trim()}" }
        if (tidy.count { it == '\n' } > raw.count { it == '\n' }) return "line breaks"
        // Brackets, markdown, emoji and other symbols the raw text does not have; sentence punctuation and "$20", "15%", "a@b.com" may come.
        var k = 0
        while (k < tidy.length) {
            val cp = tidy.codePointAt(k)
            k += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp) || Character.isWhitespace(cp) || cp.toChar() in TIDY_PUNCTUATION) continue
            if (!raw.contains(String(Character.toChars(cp)))) return "'${String(Character.toChars(cp))}'"
        }
        return null
    }

    private const val TIDY_PUNCTUATION = ".,;:!?'\"’‘“”()-–—…$£€%&/@"

    private val REPLY_START = Regex(
        "(?i)^\\W*(sure|certainly|of course|absolutely|okay|ok|alright|got it|no problem|happy to help|great question|good question|" +
            "here(?:'s| is| are| you go)|i(?:'ve| have)? (?:cleaned|corrected|fixed|removed|tidied|rewritten|rewrote)|the cleaned|cleaned|" +
            "corrected|tidied|as an ai|as a language model|i(?:'m| am) (?:sorry|an ai|not able|unable)|i can(?:'t|not)|unfortunately)\\b",
    )
    private val REPLY_ANYWHERE = listOf(
        "cleaned text", "cleaned-up", "cleaned up version", "corrected text", "corrected version", "here is the", "here's the",
        "i hope this helps", "let me know if you need", "as an ai", "language model", "the text you provided", "your text", "the dictation",
    )

    private val LEAD_SKIP = setOf("so", "well", "like", "anyway", "hey")

    private fun reply(raw: String, tidy: String): String? {
        val r = raw.lowercase().replace('’', '\'')
        val t = tidy.lowercase().replace('’', '\'')
        REPLY_START.find(t)?.let { m ->
            val first = m.groupValues[1].substringBefore(' ')
            val lead = Regex("[\\p{L}']+").findAll(r).map { it.value }.filter { it !in FILLERS && it !in LEAD_SKIP }.take(4).toList()
            if (first !in lead) return "starts \"${m.groupValues[1]}\""
        }
        return REPLY_ANYWHERE.firstOrNull { it in t && it !in r }
    }

    // ---- Atoms.

    enum class Kind { NUMBER, NAME, LINK }

    private class Atom(
        var text: String,
        val number: Boolean,
        val link: Boolean,
        val name: Boolean,
        val sentence: Int,
        val sentenceStart: Boolean,
        val commaBefore: Boolean,
        var commaAfter: Boolean,
    ) {
        /** The kind of key token this is, if it is one: never to be lost or changed outside a correction. */
        fun key(): Kind? = when {
            number -> Kind.NUMBER
            link -> Kind.LINK
            name -> Kind.NAME
            else -> null
        }

        fun negation() = text in NEGATIONS
    }

    private val ABBREVIATION = Regex("^(\\p{L}\\.)+\\p{L}\\.?$")
    private val LINK = Regex("(?i)(@|://|^www\\.|^[\\p{L}\\d-]+(\\.[\\p{L}\\d-]+)*\\.(com|org|net|io|co|uk|edu|gov|app|dev|ca|au|de|me|ly)(/|$))")

    /** Cuts text into atoms with their sentence and pause marks; numbers are read in [numbers]. */
    private fun atoms(text: String): MutableList<Atom> {
        val out = ArrayList<Atom>()
        var sentence = 0
        var start = true
        var pause = false
        for (chunk in text.replace('’', '\'').replace('‘', '\'').split(Regex("\\s+"))) {
            if (chunk.isEmpty()) continue
            var s = 0
            var e = chunk.length
            while (s < e && !chunk[s].isLetterOrDigit() && chunk[s] !in "$£€") s++
            while (e > s && !chunk[e - 1].isLetterOrDigit() && chunk[e - 1] != '%') e--
            val core = chunk.substring(s, e)
            val lead = chunk.substring(0, s)
            var trail = chunk.substring(e)
            if (lead.any { it in ",;:—–-(" }) pause = true
            if (core.isEmpty()) {
                if (chunk.any { it in ".?!…" }) { sentence++; start = true } else pause = true
                continue
            }
            // "p.m." keeps its dot: it does not end a sentence.
            if (ABBREVIATION.matches(core + trail.take(1)) && trail.startsWith(".")) trail = trail.drop(1)
            val first = core.firstOrNull { it.isLetterOrDigit() }
            val lower = core.lowercase()
            val name = !start && first != null && first.isUpperCase() && lower != "i" && !lower.startsWith("i'")
            val pieces = pieces(core)
            pieces.forEachIndexed { k, (t, number, link) ->
                out += Atom(t, number, link, name && !number, sentence, start && k == 0, pause && k == 0, false)
            }
            if (pieces.isNotEmpty()) { start = false; pause = false }
            if (trail.any { it in ".?!…" }) {
                out.lastOrNull()?.commaAfter = true
                sentence++
                start = true
            } else if (trail.any { it in ",;:—–-)\"" }) {
                out.lastOrNull()?.commaAfter = true
                pause = true
            }
        }
        return out
    }

    private data class Piece(val text: String, val number: Boolean, val link: Boolean)

    private fun pieces(core: String): List<Piece> {
        val out = ArrayList<Piece>()
        var s = core.lowercase()
        if (LINK.containsMatchIn(s)) {
            val word = StringBuilder()
            fun flush() { if (word.isNotEmpty()) { out += Piece(word.toString(), false, true); word.clear() } }
            for (c in s) when (c) {
                '.' -> { flush(); out += Piece("dot", false, true) }
                '@' -> { flush(); out += Piece("at", false, true) }
                '/' -> { flush(); out += Piece("slash", false, true) }
                ':' -> flush()
                else -> word.append(c)
            }
            flush()
            return out
        }
        if (ABBREVIATION.matches(s)) return listOf(Piece(s.replace(".", ""), false, false))
        var unit: String? = null
        when (s.first()) {
            '$' -> unit = "dollars"
            '£' -> unit = "pounds"
            '€' -> unit = "euros"
        }
        if (unit != null) s = s.drop(1)
        if (s.endsWith("%")) { unit = "percent"; s = s.dropLast(1) }
        s = s.replace(Regex("(?<=\\d),(?=\\d{3})"), "").replace(Regex("(\\d):00\\b"), "$1")
        for (part in s.split(Regex("[^\\p{L}\\d']+|(?<=\\d)\\.(?=\\d)"))) {
            val p = part.trim('\'')
            if (p.isEmpty()) continue
            val ordinal = ORDINAL_DIGITS.matchEntire(p)
            val mixed = DIGITS_LETTERS.matchEntire(p)
            when {
                ordinal != null -> out += Piece("#" + ordinal.groupValues[1].trimStart('0').ifEmpty { "0" }, true, false)
                p.all { it.isDigit() } -> out += Piece(p.trimStart('0').ifEmpty { "0" }, true, false)
                mixed != null -> {
                    out += Piece(mixed.groupValues[1].trimStart('0').ifEmpty { "0" }, true, false)
                    out += Piece(mixed.groupValues[2], false, false)
                }
                else -> expand(p).forEach { out += Piece(it, false, false) }
            }
        }
        if (unit != null) out += Piece(unit, false, false)
        return out
    }

    private val ORDINAL_DIGITS = Regex("(\\d+)(st|nd|rd|th)")
    private val DIGITS_LETTERS = Regex("(\\d+)(\\p{L}+)")

    private val WHOLE = mapOf(
        "can't" to listOf("can", "not"), "cannot" to listOf("can", "not"), "won't" to listOf("will", "not"), "shan't" to listOf("shall", "not"),
        "ain't" to listOf("is", "not"), "let's" to listOf("let", "us"), "gonna" to listOf("going", "to"), "wanna" to listOf("want", "to"),
        "gotta" to listOf("got", "to"), "kinda" to listOf("kind", "of"), "sorta" to listOf("sort", "of"), "y'all" to listOf("you", "all"),
        "o'clock" to listOf("oclock"), "ok" to listOf("okay"), "alright" to listOf("all", "right"), "dollar" to listOf("dollars"),
        "bucks" to listOf("bucks"), "pound" to listOf("pounds"), "euro" to listOf("euros"), "per" to listOf("per"),
    )
    private val IS_AFTER = setOf(
        "it", "that", "what", "there", "here", "he", "she", "who", "where", "how", "when", "why", "this", "everything", "nothing", "something",
        "someone", "everyone", "everybody", "somebody", "nobody",
    )

    /** Spells out a contraction ("don't" is "do not", "it's" is "it is"); a possessive ("John's") stays one word. */
    private fun expand(w: String): List<String> {
        WHOLE[w]?.let { return it }
        return when {
            w.endsWith("n't") -> listOf(w.dropLast(3), "not")
            w.endsWith("'re") -> listOf(w.dropLast(3), "are")
            w.endsWith("'ve") -> listOf(w.dropLast(3), "have")
            w.endsWith("'ll") -> listOf(w.dropLast(3), "will")
            w.endsWith("'d") -> listOf(w.dropLast(2), "would")
            w.endsWith("'m") -> listOf(w.dropLast(2), "am")
            w.endsWith("'s") && w.dropLast(2) in IS_AFTER -> listOf(w.dropLast(2), "is")
            else -> listOf(w)
        }.filter { it.isNotEmpty() }
    }

    // ---- Number words.

    private val ONES = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine").withIndex().associate { (i, w) -> w to i + 1 }
    private val TEENS = listOf("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
        .withIndex().associate { (i, w) -> w to i + 10 }
    private val TENS = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety").withIndex().associate { (i, w) -> w to (i + 2) * 10 }
    private val SCALES = mapOf("thousand" to 1_000L, "million" to 1_000_000L, "billion" to 1_000_000_000L)
    private val ORDINALS = mapOf(
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6, "seventh" to 7, "eighth" to 8, "ninth" to 9,
        "tenth" to 10, "eleventh" to 11, "twelfth" to 12, "thirteenth" to 13, "fourteenth" to 14, "fifteenth" to 15, "sixteenth" to 16,
        "seventeenth" to 17, "eighteenth" to 18, "nineteenth" to 19, "twentieth" to 20, "thirtieth" to 30, "fortieth" to 40, "fiftieth" to 50,
        "sixtieth" to 60, "seventieth" to 70, "eightieth" to 80, "ninetieth" to 90,
    )
    private val DIGIT_WORDS = ONES + mapOf("zero" to 0, "oh" to 0)

    private enum class Last { NONE, ONES, TEENS, TENS, HUNDRED, SCALE }

    /** Reads runs of number words as numbers ("seven forty five" is 7 45; "twenty third" is #23; "one point two" is 1 2, as "1.2" is). */
    private fun numbers(src: List<Atom>): MutableList<Atom> {
        val out = ArrayList<Atom>(src.size)
        var i = 0
        while (i < src.size) {
            val end = readNumber(src, i, out)
            if (end > i) { i = end; continue }
            val a = src[i]
            // "pm" after a number is part of the time: changing it is changing the number.
            out += if ((a.text == "am" || a.text == "pm") && out.lastOrNull()?.number == true) {
                Atom(a.text, true, false, false, a.sentence, a.sentenceStart, a.commaBefore, a.commaAfter)
            } else a
            i++
        }
        return out
    }

    private fun isNumberWord(t: String) = t in ONES || t in TEENS || t in TENS

    private fun readNumber(src: List<Atom>, start: Int, out: MutableList<Atom>): Int {
        var total = 0L
        var cur = 0L
        var last = Last.NONE
        var ordinal = false
        var j = start
        fun next(k: Int) = src.getOrNull(k)?.takeIf { !it.number && !it.link && !src[k - 1].commaAfter }?.text
        while (j < src.size) {
            val a = src[j]
            if (a.number || a.link || (j > start && src[j - 1].commaAfter)) break
            val t = a.text
            val open = last == Last.NONE || last == Last.HUNDRED || last == Last.SCALE
            when {
                t == "a" && j == start && (next(j + 1) == "hundred" || next(j + 1) in SCALES) -> { cur = 1; last = Last.ONES }
                t in ONES -> if (open || last == Last.TENS) { cur += ONES.getValue(t); last = Last.ONES } else break
                t in TEENS -> if (open) { cur += TEENS.getValue(t); last = Last.TEENS } else break
                t in TENS -> if (open) { cur += TENS.getValue(t); last = Last.TENS } else break
                t == "hundred" -> if ((last == Last.ONES || last == Last.TEENS) && cur < 100) { cur *= 100; last = Last.HUNDRED } else break
                t in SCALES -> if (last != Last.NONE && last != Last.SCALE) { total += cur * SCALES.getValue(t); cur = 0; last = Last.SCALE } else break
                t == "and" -> if ((last == Last.HUNDRED || last == Last.SCALE) && next(j + 1)?.let { isNumberWord(it) } == true) Unit else break
                t == "zero" && last == Last.NONE -> { j++; break }
                t in ORDINALS -> {
                    val v = ORDINALS.getValue(t)
                    if (open || (last == Last.TENS && v < 10)) { cur += v; ordinal = true; j++ }
                    break
                }
                else -> break
            }
            j++
        }
        if (j == start) return start
        val value = (total + cur).toString()
        val first = src[start]
        val texts = arrayListOf((if (ordinal) "#" else "") + value)
        // "one point two five" is 1 25, as "1.25" is.
        if (!ordinal && next(j) == "point" && next(j + 1) in DIGIT_WORDS) {
            val decimals = StringBuilder()
            j++
            while (next(j) in DIGIT_WORDS) { decimals.append(DIGIT_WORDS.getValue(src[j].text)); j++ }
            texts += decimals.toString()
        }
        texts.forEachIndexed { k, t ->
            out += Atom(t, true, false, false, first.sentence, first.sentenceStart && k == 0, first.commaBefore && k == 0,
                k == texts.lastIndex && src[j - 1].commaAfter)
        }
        return j
    }

    /** Joins runs of two or three atoms that the other side writes as one ("every day", "e mail", "p m", "20 26"). */
    private fun join(list: MutableList<Atom>, other: Set<String>, own: Set<String>) {
        var i = 0
        while (i < list.size) {
            for (len in 3 downTo 2) {
                if (i + len > list.size) continue
                val run = list.subList(i, i + len)
                if (run.any { it.sentence != run[0].sentence || it.link } || run.dropLast(1).any { it.commaAfter }) continue
                val numbers = run.all { it.number }
                val joinable = if (numbers) len == 2 && run.all { it.text.length == 2 && it.text[0] != '#' } else run.none { it.number }
                if (!joinable) continue
                val s = run.joinToString("") { it.text }
                if (s in other && s !in own) {
                    val f = run[0]
                    val merged = Atom(s, numbers, false, run.any { it.name }, f.sentence, f.sentenceStart, f.commaBefore, run.last().commaAfter)
                    run.clear()
                    list.add(i, merged)
                    break
                }
            }
            i++
        }
    }

    // ---- Fillers and corrections, on the raw side.

    private val FILLERS = setOf("um", "umm", "uh", "uhh", "uhm", "er", "erm", "ah", "ahh", "eh", "hmm", "hm", "mm", "mmm", "mhm", "oh", "basically", "literally")
    private val OPENERS = setOf("so", "well", "okay", "anyway", "right", "now")
    private val LIKE_KEEP = setOf(
        "i", "you", "we", "they", "he", "she", "would", "do", "does", "did", "not", "to", "really", "also", "just", "feel", "feels", "felt", "look",
        "looks", "looked", "sound", "sounds", "seem", "seems", "it", "that", "this", "what", "more", "much", "something", "anything", "nothing",
    )
    private val KIND_KEEP = setOf(
        "what", "this", "that", "a", "the", "some", "any", "which", "every", "one", "no", "same", "different", "my", "your", "his", "her",
        "our", "their", "its", "all", "these", "those", "each", "another", "other",
    )
    private val YOU_KNOW_KEEP = setOf("do", "did", "does", "would", "will", "if", "not", "you", "don't")

    /** Which raw atoms are fillers, judged in context: "like" after "I" is a verb, "kind of" after "what" is not a hedge. */
    private fun fillers(a: List<Atom>): BooleanArray {
        val f = BooleanArray(a.size)
        fun prev(i: Int) = if (i > 0 && a[i - 1].sentence == a[i].sentence) a[i - 1].text else null
        fun paused(i: Int, j: Int) = a[i].commaBefore || a[i].sentenceStart || a[j].commaAfter
        for (i in a.indices) {
            val t = a[i].text
            val n = a.getOrNull(i + 1)?.takeIf { it.sentence == a[i].sentence }?.text
            when {
                t in FILLERS -> f[i] = true
                t in OPENERS -> f[i] = a[i].sentenceStart || (a[i].commaBefore && a[i].commaAfter) ||
                    (a[i].commaBefore && i > 0 && f[i - 1] && a[i - 1].sentence == a[i].sentence)
                t == "like" -> f[i] = a[i].commaBefore || a[i].commaAfter || a[i].sentenceStart || prev(i) !in LIKE_KEEP
                (t == "sort" || t == "kind") && n == "of" && !a[i].commaAfter && prev(i) !in KIND_KEEP -> { f[i] = true; f[i + 1] = true }
                t == "you" && n == "know" && !a[i].commaAfter && paused(i, i + 1) && prev(i) !in YOU_KNOW_KEEP -> { f[i] = true; f[i + 1] = true }
                ((t == "i" && n == "guess") || (t == "you" && n == "see")) && !a[i].commaAfter && paused(i, i + 1) -> { f[i] = true; f[i + 1] = true }
            }
        }
        return f
    }

    private class Cue(val start: Int, val end: Int, val windowStart: Int, val kinds: Set<Kind>)

    private val STRONG = listOf(
        "no wait", "wait no", "scratch that", "make that", "make it", "or rather", "i mean", "i meant", "correction", "never mind",
        "delete that", "let me rephrase", "let me start over", "start over", "oops",
    ).map { it.split(' ') }
    private val WIDE = setOf("scratch that", "never mind", "delete that", "let me start over", "start over")
    private val CROSS = WIDE + setOf("no wait", "wait no")
    private val NEED_PAUSE = setOf("make that", "make it", "i mean", "i meant", "correction")
    private val WEAK = setOf("no", "sorry", "actually", "rather", "wait")

    /**
     * The correction cues in the raw text, each with the start of the words it may retract and the kinds of key token its replacement has.
     * Weak cues ("sorry", "no", "actually") count only after a pause mid-sentence and with something after them.
     */
    private fun cues(a: List<Atom>, filler: BooleanArray): List<Cue> {
        val out = ArrayList<Cue>()
        val sentenceStart = HashMap<Int, Int>()
        a.forEachIndexed { i, x -> sentenceStart.putIfAbsent(x.sentence, i) }
        var i = 0
        while (i < a.size) {
            val words = STRONG.firstOrNull { w -> w.indices.all { k -> a.getOrNull(i + k)?.let { it.text == w[k] && it.sentence == a[i].sentence } == true } }
            val phrase = words?.joinToString(" ")
            val len = words?.size ?: 1
            val leading = (sentenceStart.getValue(a[i].sentence) until i).all { filler[it] }
            val isCue = when {
                phrase != null -> phrase !in NEED_PAUSE || a[i].commaBefore || leading || (i > 0 && filler[i - 1])
                a[i].text in WEAK -> !leading && a[i].commaBefore
                else -> false
            }
            if (!isCue) { i++; continue }
            val end = i + len
            // The replacement: what follows in the same sentence, fillers and further cue words aside.
            val after = (end until a.size).takeWhile { a[it].sentence == a[i].sentence }
                .filter { !filler[it] && a[it].text !in WEAK && STRONG.none { w -> a[it].text == w[0] } }
            val wide = phrase in WIDE
            if (after.isEmpty() && !wide) { i = end; continue }
            val reach = if (wide) 15 else minOf(6, minOf(after.size, 8) + 2)
            // Only "scratch that", "never mind" and "no wait" at the start of a sentence reach back into the one before; a leading "I mean"
            // ("The meeting is at noon. I mean, it could run long.") excuses only itself.
            val floor = if (leading && phrase in CROSS && a[i].sentence > 0) sentenceStart[a[i].sentence - 1] ?: 0
            else sentenceStart.getValue(a[i].sentence)
            val kinds = after.take(8).mapNotNullTo(HashSet()) { a[it].key() }
            out += Cue(i, end, maxOf(floor, i - reach), kinds)
            i = end
        }
        return out
    }

    // ---- Alignment.

    /** A longest common subsequence of the atoms that, where a word repeats, takes the later raw copy. */
    private fun align(a: List<Atom>, b: List<Atom>): Pair<BooleanArray, BooleanArray> {
        val n = a.size
        val m = b.size
        val w = m + 1
        val dp = ShortArray((n + 1) * w)
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            dp[i * w + j] = if (a[i].text == b[j].text) (dp[(i + 1) * w + j + 1] + 1).toShort()
            else maxOf(dp[(i + 1) * w + j], dp[i * w + j + 1])
        }
        val ha = BooleanArray(n)
        val hb = BooleanArray(m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                dp[(i + 1) * w + j] == dp[i * w + j] -> i++
                a[i].text == b[j].text -> { ha[i] = true; hb[j] = true; i++; j++ }
                else -> j++
            }
        }
        return ha to hb
    }

    private fun twin(a: List<Atom>, hit: BooleanArray, i: Int): Boolean =
        (maxOf(0, i - TWIN_DISTANCE)..minOf(a.lastIndex, i + TWIN_DISTANCE)).any { it != i && hit[it] && a[it].text == a[i].text }

    // ---- Word lists.

    private val NEGATIONS = setOf("not", "no", "never", "nothing", "none", "nobody", "nowhere", "neither", "nor", "without")

    /** Grammar words the tidy text may add (a few): none of them changes who, what, when or whether. */
    val ADDABLE = setOf("a", "an", "the", "and", "to", "of", "in", "on", "at", "for", "is", "are", "was", "were", "be", "am", "that", "this", "so", "oclock")

    /** Grammar words the tidy text may drop (a few), as in a false start ("We should, let's just meet"). */
    val FUNCTION = ADDABLE + setOf(
        "or", "but", "with", "from", "by", "as", "been", "being", "it", "its", "these", "those", "there", "here", "i", "me", "my", "you", "your",
        "we", "us", "our", "they", "them", "their", "he", "him", "his", "she", "her", "do", "does", "did", "have", "has", "had", "will", "would",
        "can", "could", "should", "shall", "may", "might", "must", "just", "really", "very", "let", "going", "then", "also", "well", "yeah",
    )
}
