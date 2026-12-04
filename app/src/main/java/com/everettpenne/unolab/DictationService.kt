package com.everettpenne.unolab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.everettpenne.unolab.voice.Dictation
import com.everettpenne.unolab.voice.Pcm
import com.everettpenne.unolab.voice.SpeechEngine

/**
 * Dictation for Uno Keyboard (see IDictation.aidl). The keyboard binds with BIND_INCLUDE_CAPABILITIES, which lends Uno Lab its right to the
 * microphone while it is on screen, so nothing of Lab's needs to be shown and no foreground service is needed: tested on the emulator, the
 * recording was not silenced.
 *
 * start() records on a thread of its own, sending the loudness about twenty times a second; stop() ends the recording, writes down what was
 * said with [SpeechEngine] and sends the text. The recording is kept in memory only, for as long as that takes, and is never written to disk
 * or logged; neither is the text. Only Uno is served (the same [CallerPolicy] check as the assistant), and one dictation runs at a time: a
 * second start() replaces the first, which is thrown away.
 *
 * A failed start ends with onError alone; every other dictation ends with onState(0).
 */
class DictationService : Service() {
    /** The dictation running, if any. Replaced, stopped and cancelled under the service's lock. */
    private var current: Session? = null

    override fun onCreate() { super.onCreate(); SpeechEngine.init(this) }

    override fun onBind(intent: Intent?): IBinder {
        if (SpeechEngine.modelPresent(this)) SpeechEngine.acquire()
        return binder
    }

    /** The keyboard going away throws away whatever was being dictated. */
    override fun onUnbind(intent: Intent?): Boolean {
        cancelCurrent()
        if (SpeechEngine.modelPresent(this)) SpeechEngine.release()
        return false
    }

    private val binder = object : IDictation.Stub() {
        override fun version() = 1
        override fun availability(): Int { check(); return availabilityNow() }
        override fun start(before: String?, flags: Int, sink: IDictationSink?) { check(); if (sink != null) begin(before.orEmpty(), flags, sink) }
        override fun stop() { check(); synchronized(this@DictationService) { current?.stop() } }
        override fun cancel() { check(); cancelCurrent() }

        /** Synchronous on the caller's binder thread (for tests): reads the PCM to its end, then writes it down. */
        override fun transcribe(pcm: ParcelFileDescriptor?): String {
            check()
            if (pcm == null || !SpeechEngine.modelPresent(this@DictationService)) return ""
            val samples = ParcelFileDescriptor.AutoCloseInputStream(pcm).use { Pcm.read(it) }
            return SpeechEngine.transcribe(samples)
        }
    }

    private fun availabilityNow() = Dictation.availability(
        micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        modelPresent = SpeechEngine.modelPresent(this))

    private fun begin(before: String, flags: Int, sink: IDictationSink) {
        val ready = availabilityNow()
        if (ready != Dictation.READY) { runCatching { sink.onError(Dictation.errorFor(ready)) }; return }
        // The one running is cancelled outside the lock: cancel() waits a moment for its thread, which takes the lock as it ends.
        val next = Session(before, flags, sink)
        val old = synchronized(this) { current.also { current = next } }
        old?.cancel()
        next.start()
    }

    private fun cancelCurrent() { synchronized(this) { current.also { current = null } }?.cancel() }

    /** Forgets [s] if it is still the current dictation (it finished on its own). */
    private fun finished(s: Session) = synchronized(this) { if (current === s) current = null }

    /**
     * One dictation. [before] and [flags] are kept for the tidy stage (see the hook in [finish]); nothing reads them yet. The recording thread
     * owns the microphone and the samples; once [cancelled] nothing more is sent to [sink], whatever is still running.
     */
    private inner class Session(private val before: String, private val flags: Int, private val sink: IDictationSink) {
        @Volatile private var stopped = false
        @Volatile private var cancelled = false
        private val thread = Thread(::record, "dictation")

        fun start() = thread.start()
        fun stop() { stopped = true }

        /** Held while sending, so nothing reaches the keyboard after a cancel's onState(0). */
        private val lock = Any()

        /** Throws the dictation away: the recording ends within one read, and the keyboard hears onState(0) now. */
        fun cancel() {
            synchronized(lock) {
                if (cancelled) return
                cancelled = true
                runCatching { sink.onState(Dictation.STATE_IDLE) }
            }
            // The next dictation may want the microphone at once: give this one a moment to let go of it.
            if (Thread.currentThread() !== thread) runCatching { thread.join(500) }
        }

        @SuppressLint("MissingPermission")   // checked in begin()
        private fun record() {
            try {
                val size = maxOf(AudioRecord.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), Dictation.CHUNK * 4)
                val rec = runCatching {
                    AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Pcm.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2)
                }.getOrNull()
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { rec?.release(); fail(Dictation.ERROR_NO_AUDIO); return }
                val audio = Pcm.Buffer()
                try {
                    runCatching { rec.startRecording() }
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { fail(Dictation.ERROR_NO_AUDIO); return }
                    val buf = ShortArray(Dictation.CHUNK)
                    val t0 = SystemClock.elapsedRealtime()
                    var first = true
                    while (!stopped && !cancelled && SystemClock.elapsedRealtime() - t0 < Dictation.MAX_MS) {
                        val got = rec.read(buf, 0, buf.size)
                        if (got <= 0) { if (first) { fail(Dictation.ERROR_NO_AUDIO); return }; break }
                        if (first) {
                            // Silenced (no capability lent, or another app holds the microphone): Android hands us zeros, so say so now.
                            if (rec.activeRecordingConfiguration?.isClientSilenced == true) { fail(Dictation.ERROR_NO_AUDIO); return }
                            first = false
                            send { sink.onState(Dictation.STATE_LISTENING) }
                        }
                        audio.append(buf, got)
                        send { sink.onLevel(Pcm.level(buf, got)) }
                    }
                } finally { runCatching { rec.stop() }; rec.release() }
                if (!cancelled) finish(audio.toArray())
            } catch (t: Throwable) {
                Log.w(TAG, "dictation failed: ${t.javaClass.simpleName}")
                fail(Dictation.ERROR_FAILED)
            } finally { finished(this) }
        }

        /** Stopped (or at the time limit): writes down what was heard and sends it. */
        private fun finish(samples: ShortArray) {
            send { sink.onState(Dictation.STATE_WRITING) }
            val text = SpeechEngine.transcribe(samples)
            send { sink.onText(text) }
            // TIDY HOOK: the tidy stage runs here, after the raw text has gone, when flags has FLAG_TIDY and text is not empty: onState(3), then
            // onTidy(text, tidied) only if the tidied text passes its checks, using [before] (the text before the cursor) as context.
            send { sink.onState(Dictation.STATE_IDLE) }
        }

        private fun fail(code: Int) { send { sink.onError(code) } }

        /** Sends to the keyboard unless this dictation was cancelled; a keyboard that has gone away cancels it. */
        private inline fun send(call: () -> Unit) = synchronized(lock) {
            if (cancelled) return
            try { call() } catch (_: android.os.RemoteException) { cancelled = true; stopped = true }
        }
    }

    private fun check() {
        val uid = Binder.getCallingUid()
        if (!CallerPolicy.allowed(packageManager.getPackagesForUid(uid)?.toList().orEmpty()) { pkg, cert ->
                runCatching { packageManager.hasSigningCertificate(pkg, cert, PackageManager.CERT_INPUT_SHA256) }.getOrDefault(false) })
            throw SecurityException("Uno Lab's dictation only serves Uno Keyboard")
    }

    private companion object { const val TAG = "UnoDictate" }
}
