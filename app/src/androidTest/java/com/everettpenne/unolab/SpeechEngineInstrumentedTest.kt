package com.everettpenne.unolab

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.everettpenne.unolab.voice.Pcm
import com.everettpenne.unolab.voice.SpeechEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The speech engine with the model this build bundles, on clips made with macOS `say` (in androidTest/assets/dictation) and the clip that
 * comes with the Moonshine archive. It is tested directly, not through DictationService: the service serves Uno alone, and this test runs as
 * Uno Lab. Timings and word error rates are logged under UnoDictateTest:
 *   adb logcat -s UnoDictateTest
 */
@RunWith(AndroidJUnit4::class)
class SpeechEngineInstrumentedTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val testAssets get() = InstrumentationRegistry.getInstrumentation().context.assets

    private val clips = linkedMapOf(
        "short" to "Remind me to call the dentist tomorrow morning, and pick up some fresh bread on the way home.",
        "accent" to "The library closes early on Sundays, so return the books on Friday afternoon.",
        "medium" to "I think we should meet at the coffee shop on the corner. It opens early, the chairs are comfortable, and nobody will mind if we " +
            "stay for an hour or two.",
        "long" to "Thanks for sending the photos from the weekend. The lake looked beautiful in the evening light. Next time we should bring the " +
            "bigger tent, because the small one leaked when it rained on Saturday night. Let me know when you are free to plan the next trip.",
    )

    @Before fun setUp() {
        SpeechEngine.init(target)
        assumeTrue("this build has the speech model", SpeechEngine.modelPresent(target))
    }

    /** A WAV's 16-bit mono samples and rate. */
    private fun wav(name: String): Pair<ShortArray, Int> {
        val b = ByteBuffer.wrap(testAssets.open(name).use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)
        b.position(12)
        var rate = 0
        while (b.remaining() >= 8) {
            val id = ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII); val len = b.int
            when (id) {
                "fmt " -> { val start = b.position(); b.short; check(b.short.toInt() == 1) { "mono" }; rate = b.int; b.position(start + len) }
                "data" -> {
                    val bytes = ByteArray(minOf(len, b.remaining())).also { b.get(it) }
                    return Pcm.read(ByteArrayInputStream(bytes)) to rate
                }
                else -> b.position(b.position() + len + (len and 1))
            }
        }
        error("no data in $name")
    }

    /** Linear resampling to 16 kHz: enough for a speech test clip. */
    private fun to16k(x: ShortArray, rate: Int): ShortArray {
        if (rate == Pcm.RATE) return x
        val n = (x.size.toLong() * Pcm.RATE / rate).toInt()
        return ShortArray(n) { i ->
            val p = i.toDouble() * rate / Pcm.RATE; val k = p.toInt(); val f = p - k
            val a = x[k.coerceAtMost(x.size - 1)]; val c = x[(k + 1).coerceAtMost(x.size - 1)]
            (a + (c - a) * f).toInt().toShort()
        }
    }

    private fun words(s: String) = s.lowercase().replace(Regex("[^a-z0-9' ]"), " ").split(' ').filter { it.isNotBlank() }

    /** Word error rate: word-level edit distance over the reference's length, case and punctuation ignored. */
    private fun wer(ref: String, hyp: String): Double {
        val r = words(ref); val h = words(hyp)
        var prev = IntArray(h.size + 1) { it }
        for (i in 1..r.size) {
            val cur = IntArray(h.size + 1); cur[0] = i
            for (j in 1..h.size) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (r[i - 1] == h[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[h.size].toDouble() / r.size
    }

    private fun timed(samples: ShortArray): Pair<String, Long> {
        val t0 = System.nanoTime()
        val text = SpeechEngine.transcribe(samples)
        return text to (System.nanoTime() - t0) / 1_000_000
    }

    private fun report(name: String, samples: ShortArray, ref: String?, text: String, ms: Long) {
        val w = ref?.let { "%.3f".format(wer(it, text)) } ?: "-"
        Log.i(TAG, "%s: %.1f s audio, %d ms, WER %s | %s".format(name, samples.size / Pcm.RATE.toFloat(), ms, w, text))
    }

    @Test fun silenceIsNothing() {
        assertEquals("", SpeechEngine.transcribe(ShortArray(3 * Pcm.RATE)))
        assertEquals("", SpeechEngine.transcribe(ShortArray(0)))
    }

    @Test fun clipsComeBackAsWhatWasSaid() {
        SpeechEngine.unloadNow()
        val (_, firstMs) = timed(ShortArray(Pcm.RATE / 2))
        Log.i(TAG, "load ${SpeechEngine.loadMs} ms (first call ${firstMs} ms)")
        var errors = 0.0; var refWords = 0
        for ((name, ref) in clips) {
            val (samples, rate) = wav("dictation/$name.wav")
            assertEquals(Pcm.RATE, rate)
            val (text, ms) = timed(samples)
            report(name, samples, ref, text, ms)
            val e = wer(ref, text)
            errors += e * words(ref).size; refWords += words(ref).size
            assertTrue("$name: WER $e: $text", e <= .35)
        }
        Log.i(TAG, "clips WER %.3f over %d words".format(errors / refWords, refWords))
    }

    /** About a minute of the clips one after another with a second's pause between: cut at the pauses, under 25 s a piece. */
    @Test fun aMinuteIsCutAtPausesAndJoined() {
        val order = listOf("short", "medium", "long", "accent", "long", "medium")
        val gap = ShortArray(Pcm.RATE)
        val audio = order.flatMap { listOf(wav("dictation/$it.wav").first, gap) }.reduce { a, b -> a + b }
        val ref = order.joinToString(" ") { clips.getValue(it) }
        val (text, ms) = timed(audio)
        report("minute", audio, ref, text, ms)
        assertTrue("WER ${wer(ref, text)}: $text", wer(ref, text) <= .35)
    }

    /** The clip in the Moonshine archive (24 kHz, resampled here). No transcript comes with it; it is a line of Kennedy's inaugural address. */
    @Test fun theArchiveClip() {
        val (raw, rate) = wav("0.wav")
        val samples = to16k(raw, rate)
        val (text, ms) = timed(samples)
        val ref = "Ask not what your country can do for you. Ask what you can do for your country."
        report("archive-0", samples, ref, text, ms)
        assertTrue("WER ${wer(ref, text)}: $text", wer(ref, text) <= .35)
    }

    private companion object { const val TAG = "UnoDictateTest" }
}
