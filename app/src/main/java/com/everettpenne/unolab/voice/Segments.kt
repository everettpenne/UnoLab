package com.everettpenne.unolab.voice

/**
 * How a long recording is cut for Moonshine, which was trained on short clips and drifts (or stops early) on long ones. The voice-activity
 * model finds the stretches of speech; neighbouring stretches are put back together into pieces of up to [MAX_SAMPLES] (25 s), cut only in
 * the silence between them, each with a little of the audio around it so no word loses its first or last sound. Each piece is written down
 * on its own and the texts are joined with spaces. Pure, so it is unit-tested.
 */
object Segments {
    const val MAX_SAMPLES = 25 * Pcm.RATE
    /** Audio kept either side of the speech found (0.3 s): the voice-activity model starts a little late and stops a little early. */
    const val PAD = Pcm.RATE * 3 / 10

    /**
     * Groups [speech] (sample ranges, end exclusive, in order) in audio of [total] samples into pieces to transcribe. A piece is padded by
     * [PAD] each side, but never past the middle of the silence before the next stretch, nor outside the audio. A single stretch longer
     * than [max] (the voice-activity model caps them below it, so this is a guard) is cut into equal parts.
     */
    fun pieces(speech: List<IntRange>, total: Int, max: Int = MAX_SAMPLES, pad: Int = PAD): List<IntRange> {
        val spans = speech.map { it.first.coerceIn(0, total) until it.last.plus(1).coerceIn(0, total) }.filter { !it.isEmpty() }
            .flatMap { split(it, max - 2 * pad) }
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < spans.size) {
            var j = i
            while (j + 1 < spans.size && spans[j + 1].last + 1 - spans[i].first + 2 * pad <= max) j++
            val before = if (i == 0) 0 else (spans[i - 1].last + 1 + spans[i].first) / 2
            val after = if (j + 1 == spans.size) total else (spans[j].last + 1 + spans[j + 1].first) / 2
            out += maxOf(before, spans[i].first - pad) until minOf(after, spans[j].last + 1 + pad)
            i = j + 1
        }
        return out
    }

    private fun split(r: IntRange, max: Int): List<IntRange> {
        val len = r.last + 1 - r.first
        if (len <= max || max <= 0) return listOf(r)
        val parts = (len + max - 1) / max
        return (0 until parts).map { k -> r.first + len * k / parts until r.first + len * (k + 1) / parts }
    }

    /** The pieces' texts as one: each trimmed, empty ones dropped, runs of whitespace made one space. */
    fun join(texts: List<String>): String = texts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").replace(Regex("\\s+"), " ")
}
