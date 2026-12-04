package com.everettpenne.unolab.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class PcmTest {
    @Test fun readsLittleEndianSixteenBitToTheEnd() {
        val bytes = byteArrayOf(0x01, 0x00, 0xff.toByte(), 0x7f, 0x00, 0x80.toByte(), 0xff.toByte(), 0xff.toByte(), 0x42)
        assertArrayEquals(shortArrayOf(1, Short.MAX_VALUE, Short.MIN_VALUE, -1), Pcm.read(ByteArrayInputStream(bytes)))
        assertEquals(0, Pcm.read(ByteArrayInputStream(ByteArray(0))).size)
    }

    @Test fun floatsAreScaledToPlusMinusOne() {
        val f = Pcm.floats(shortArrayOf(0, Short.MIN_VALUE, 16384, 7), 0, 3)
        assertEquals(3, f.size)
        assertEquals(-1f, f[1], 0f); assertEquals(.5f, f[2], 0f)
        assertEquals(.5f, Pcm.floats(shortArrayOf(0, 16384), 1)[0], 0f)
    }

    private fun tone(dbfs: Double, n: Int = 800): ShortArray {
        val amp = 10.0.pow(dbfs / 20) * 32768 * Math.sqrt(2.0)   // a sine's RMS is its amplitude over root 2
        return ShortArray(n) { i -> (amp * sin(2 * PI * 440 * i / Pcm.RATE)).toInt().coerceIn(-32768, 32767).toShort() }
    }

    @Test fun levelPutsSpeechBetweenAThirdAndFourFifths() {
        assertEquals(0f, Pcm.level(ShortArray(800)), 0f)
        assertEquals(0f, Pcm.level(tone(-60.0)), 0f)
        assertEquals(.3f, Pcm.level(tone(-38.0)), .02f)
        assertEquals(.8f, Pcm.level(tone(-18.0)), .02f)
        assertEquals(1f, Pcm.level(tone(-3.0)), 0f)
        assertEquals(0f, Pcm.level(ShortArray(4), 0), 0f)
        // Only the first n samples count.
        assertEquals(0f, Pcm.level(tone(-18.0).also { it.fill(0, 0, 400) }, 400), 0f)
    }

    @Test fun levelRisesWithLoudness() {
        var last = -1f
        for (db in -60..0 step 5) { val l = Pcm.level(tone(db.toDouble())); assertTrue("$db dB", l >= last); last = l }
    }

    @Test fun bufferGrowsAndKeepsOrder() {
        val b = Pcm.Buffer(initial = 3)
        b.append(shortArrayOf(1, 2, 3, 9), 2); b.append(shortArrayOf(3, 4, 5), 3); b.append(ShortArray(10) { 6 }, 10)
        assertEquals(15, b.size)
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5) + ShortArray(10) { 6 }, b.toArray())
    }
}

class SegmentsTest {
    private val s = Pcm.RATE

    @Test fun nothingHeardIsNothingToTranscribe() {
        assertEquals(emptyList<IntRange>(), Segments.pieces(emptyList(), 10 * s))
        assertEquals("", Segments.join(emptyList()))
    }

    @Test fun oneStretchIsPaddedWithinTheAudio() {
        assertEquals(listOf(0 until 3 * s), Segments.pieces(listOf(100 until 2 * s), 3 * s, pad = s))
        assertEquals(listOf(s - Segments.PAD until 2 * s + Segments.PAD), Segments.pieces(listOf(s until 2 * s), 10 * s))
    }

    @Test fun neighboursAreJoinedUpToTheCapAndCutInTheMiddleOfTheSilence() {
        val speech = listOf(0 until 10 * s, 11 * s until 20 * s, 22 * s until 30 * s)
        val p = Segments.pieces(speech, 31 * s, max = 25 * s, pad = s / 2)
        assertEquals(2, p.size)
        assertEquals(0 until 20 * s + s / 2, p[0])
        assertEquals(22 * s - s / 2 until 30 * s + s / 2, p[1])
        p.forEach { assertTrue(it.toString(), it.last + 1 - it.first <= 25 * s) }
        // Padding never crosses the middle of a short pause.
        val close = Segments.pieces(listOf(0 until 20 * s, 20 * s + 1000 until 40 * s), 40 * s, max = 25 * s, pad = s)
        assertEquals(20 * s + 500, close[0].last + 1)
        assertEquals(20 * s + 500, close[1].first)
    }

    @Test fun shortPausesInALongDictationAllFitUnderTheCap() {
        // Five minutes of two-second sentences with half-second pauses.
        val speech = (0 until 120).map { k -> k * 5 * s / 2 until k * 5 * s / 2 + 2 * s }
        val p = Segments.pieces(speech, 300 * s)
        p.forEach { assertTrue(it.toString(), it.last + 1 - it.first <= Segments.MAX_SAMPLES) }
        p.zipWithNext().forEach { (a, b) -> assertTrue("no overlap", a.last < b.first) }
        speech.forEach { r -> assertTrue("every stretch is inside one piece", p.any { it.first <= r.first && it.last >= r.last }) }
        assertTrue(p.size in 12..14)
    }

    @Test fun aStretchLongerThanTheCapIsCut() {
        val p = Segments.pieces(listOf(0 until 60 * s), 60 * s)
        assertTrue(p.size >= 3)
        p.forEach { assertTrue(it.toString(), it.last + 1 - it.first <= Segments.MAX_SAMPLES) }
        assertEquals(0, p.first().first); assertEquals(60 * s - 1, p.last().last)
    }

    @Test fun rangesOutsideTheAudioAreClamped() {
        assertEquals(listOf(0 until 100), Segments.pieces(listOf(-50 until 200), 100, pad = 10))
        assertEquals(emptyList<IntRange>(), Segments.pieces(listOf(200 until 300), 100))
    }

    @Test fun textsAreJoinedWithSingleSpaces() {
        assertEquals("Hello there. How are you?", Segments.join(listOf(" Hello there. ", "", "  ", "How  are\nyou?")))
    }
}

class DictationRulesTest {
    @Test fun availability() {
        assertEquals(Dictation.READY, Dictation.availability(micGranted = true, modelPresent = true))
        assertEquals(Dictation.NO_PERMISSION, Dictation.availability(micGranted = false, modelPresent = true))
        assertEquals(Dictation.NO_MODEL, Dictation.availability(micGranted = true, modelPresent = false))
        assertEquals(Dictation.NO_MODEL, Dictation.availability(micGranted = false, modelPresent = false))
    }

    @Test fun startErrorsMatchTheSinkContract() {
        assertEquals(1, Dictation.errorFor(Dictation.NO_PERMISSION))
        assertEquals(2, Dictation.errorFor(Dictation.NO_MODEL))
    }

    @Test fun theMeterMovesTwentyTimesASecond() { assertEquals(20, Pcm.RATE / Dictation.CHUNK) }
}
