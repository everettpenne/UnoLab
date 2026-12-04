package com.everettpenne.unolab.voice

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Speech to text on the phone, for dictation: Moonshine (English) through sherpa-onnx, on ONNX Runtime, with the Silero voice-activity model
 * to cut long recordings at pauses (see [Segments]). Both models are in the APK's assets (stored uncompressed) and are read from there; the
 * recording is handed over in memory and never written anywhere.
 *
 * Everything here runs on [executor]'s one thread, apart from the Qwen engine's: the two never share a thread or a model. Whoever needs the
 * recogniser holds it ([acquire] / [release]); the first holder starts loading it, so a dictation's stop() does not wait for a load, and with
 * nobody holding it for [IDLE_MS] it is freed (the base model's files alone are 141 MB).
 */
object SpeechEngine {
    private const val TAG = "UnoDictate"
    private const val DIR = "speech"
    private const val MOONSHINE = "$DIR/moonshine"
    private val MOONSHINE_FILES = listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt")
    private const val VAD = "$DIR/silero_vad.onnx"
    /** A few minutes: dictation comes in bursts while a keyboard is up. Base took 2 to 4 s to load again on the emulator (tiny under 1 s). */
    const val IDLE_MS = 3 * 60_000L

    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "speech") }
    private lateinit var assets: AssetManager

    /** Read and written on [executor] only. */
    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    /** How long the last load took, in ms (for the measurements). */
    @Volatile var loadMs = 0L; private set

    private var holders = 0
    private var idle: ScheduledFuture<*>? = null

    fun init(context: Context) { if (!::assets.isInitialized) assets = context.applicationContext.assets }

    /** Whether the speech model and the voice-activity model are in this APK (a build made without running scripts/fetch-speech.sh has none). */
    fun modelPresent(context: Context): Boolean = runCatching {
        val a = context.assets
        a.list(MOONSHINE).orEmpty().toSet().containsAll(MOONSHINE_FILES) && a.list(DIR).orEmpty().contains(VAD.substringAfterLast('/'))
    }.getOrDefault(false)

    @Synchronized fun acquire() {
        holders++; idle?.cancel(false); idle = null
        executor.execute { runCatching { load() }.onFailure { Log.w(TAG, "speech model did not load: $it") } }
    }

    @Synchronized fun release() {
        holders = (holders - 1).coerceAtLeast(0)
        if (holders == 0) { idle?.cancel(false); idle = executor.schedule({ unload() }, IDLE_MS, TimeUnit.MILLISECONDS) }
    }

    /** Loads both models if they are not loaded. On [executor]. */
    private fun load(): OfflineRecognizer {
        recognizer?.let { return it }
        val t0 = System.nanoTime()
        val threads = minOf(4, Runtime.getRuntime().availableProcessors())
        val rec = OfflineRecognizer(assets, OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
            moonshine = OfflineMoonshineModelConfig(encoder = "$MOONSHINE/encoder_model.ort", mergedDecoder = "$MOONSHINE/decoder_model_merged.ort"),
            tokens = "$MOONSHINE/tokens.txt", numThreads = threads)))
        // Pauses of half a second or more end a stretch of speech; one never runs past 20 s, so a piece with its padding stays under 25 s.
        vad = Vad(assets, VadModelConfig(SileroVadModelConfig(model = VAD, threshold = .5f, minSilenceDuration = .5f, minSpeechDuration = .25f,
            windowSize = WINDOW, maxSpeechDuration = 20f), sampleRate = Pcm.RATE, numThreads = 1))
        recognizer = rec
        loadMs = (System.nanoTime() - t0) / 1_000_000
        Log.i(TAG, "speech model loaded in $loadMs ms")
        return rec
    }

    private fun unload() {
        vad?.release(); vad = null
        recognizer?.release(); recognizer = null
    }

    /** Silero's window at 16 kHz. */
    private const val WINDOW = 512

    /** [samples] (16 kHz mono) as text, waiting for it; "" when no speech was found. Loads the models first if they are not loaded. */
    fun transcribe(samples: ShortArray): String = executor.submit<String> { run(samples) }.get()

    /** Frees the models now, waiting for it (for tests that time a cold load). */
    fun unloadNow() { executor.submit { unload() }.get() }

    private fun run(samples: ShortArray): String {
        val t0 = System.nanoTime()
        val rec = load()
        val v = checkNotNull(vad)
        v.reset()
        val speech = ArrayList<IntRange>()
        fun drain() { while (!v.empty()) { val s = v.front(); speech += s.start.toInt() until s.start.toInt() + s.samples.size; v.pop() } }
        var i = 0
        while (i < samples.size) {
            val end = minOf(samples.size, i + WINDOW)
            v.acceptWaveform(Pcm.floats(samples, i, end)); drain()
            i = end
        }
        v.flush(); drain(); v.reset()
        val texts = Segments.pieces(speech, samples.size).map { r ->
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(Pcm.floats(samples, r.first, r.last + 1), Pcm.RATE)
                rec.decode(stream)
                rec.getResult(stream).text
            } finally { stream.release() }
        }
        val text = Segments.join(texts)
        // Timing only: what was said and the audio are never logged.
        Log.i(TAG, "%.1f s audio in %d ms (%d pieces)".format(samples.size / Pcm.RATE.toFloat(), (System.nanoTime() - t0) / 1_000_000, texts.size))
        return text
    }
}
