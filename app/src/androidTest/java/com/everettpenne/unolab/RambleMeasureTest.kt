package com.everettpenne.unolab

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.everettpenne.unolab.voice.Pcm
import com.everettpenne.unolab.voice.SpeechEngine
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A measurement, not a check: transcribes every 16 kHz mono WAV in the directory named by the instrumentation argument `rambleDir` with the
 * model this build bundles, and writes `id<TAB>ms<TAB>audio s<TAB>text` per clip to `ramble-results/<rambleTag>.tsv` in the app's external
 * files dir (the clips are synthetic, made with macOS voices). Without `rambleDir` it is skipped, so ordinary test runs are unaffected.
 *   adb push build/ramble-audio/. /sdcard/Android/data/com.everettpenne.unolab/files/ramble/
 *   adb shell am instrument -w -e class com.everettpenne.unolab.RambleMeasureTest \
 *     -e rambleDir /sdcard/Android/data/com.everettpenne.unolab/files/ramble -e rambleTag base1 com.everettpenne.unolab.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class RambleMeasureTest {
    @Test fun transcribeRambleClips() {
        val args = InstrumentationRegistry.getArguments()
        val dirArg = args.getString("rambleDir")
        assumeTrue("no rambleDir argument", !dirArg.isNullOrBlank())
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        SpeechEngine.init(target)
        assumeTrue("this build has the speech model", SpeechEngine.modelPresent(target))
        val clips = File(dirArg!!).listFiles { f -> f.isFile && f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        check(clips.isNotEmpty()) { "no WAVs in $dirArg" }
        val tag = args.getString("rambleTag")?.takeIf { it.isNotBlank() } ?: "run"
        val out = File(requireNotNull(target.getExternalFilesDir("ramble-results")), "$tag.tsv")

        SpeechEngine.transcribe(ShortArray(Pcm.RATE / 2)) // load the models before timing anything
        val lines = StringBuilder()
        for (f in clips) {
            val samples = wav16k(f)
            val t0 = System.nanoTime()
            val text = SpeechEngine.transcribe(samples)
            val ms = (System.nanoTime() - t0) / 1_000_000
            lines.append(f.name.removeSuffix(".wav")).append('\t').append(ms).append('\t')
                .append("%.3f".format(java.util.Locale.ROOT, samples.size / Pcm.RATE.toDouble())).append('\t')
                .append(text.replace('\t', ' ').replace('\n', ' ')).append('\n')
        }
        out.writeText(lines.toString())
        Log.i(TAG, "${clips.size} clips, load ${SpeechEngine.loadMs} ms, written to $out")
    }

    /** A 16 kHz mono 16-bit WAV's samples. */
    private fun wav16k(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        b.position(12)
        while (b.remaining() >= 8) {
            val id = ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII); val len = b.int
            when (id) {
                "fmt " -> {
                    val start = b.position(); b.short
                    check(b.short.toInt() == 1) { "${f.name}: not mono" }; check(b.int == Pcm.RATE) { "${f.name}: not 16 kHz" }
                    b.position(start + len)
                }
                "data" -> return Pcm.read(ByteArrayInputStream(ByteArray(minOf(len, b.remaining())).also { b.get(it) }))
                else -> b.position(b.position() + len + (len and 1))
            }
        }
        error("no data in ${f.name}")
    }

    private companion object { const val TAG = "UnoRambleMeasure" }
}
