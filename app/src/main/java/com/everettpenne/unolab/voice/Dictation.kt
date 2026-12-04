package com.everettpenne.unolab.voice

/** The numbers in IDictation.aidl and IDictationSink.aidl, and the rules around them. Pure, so it is unit-tested. */
object Dictation {
    const val READY = 0
    const val NO_PERMISSION = 1
    const val NO_MODEL = 2

    const val STATE_IDLE = 0
    const val STATE_LISTENING = 1
    const val STATE_WRITING = 2
    const val STATE_TIDYING = 3

    const val ERROR_NO_PERMISSION = 1
    const val ERROR_NO_MODEL = 2
    const val ERROR_NO_AUDIO = 3
    const val ERROR_FAILED = 4

    /** start() flags: bit 0, tidy what was said. */
    const val FLAG_TIDY = 1

    /** The longest one dictation records before it is finished as if stop() had been called. */
    const val MAX_MS = 5 * 60_000L
    /** One read of the microphone: 50 ms, so the meter moves about twenty times a second. */
    const val CHUNK = Pcm.RATE / 20

    /**
     * What availability() answers. A missing model comes first: granting the microphone would not help, and the keyboard tells the person to
     * open Uno Lab only for the permission.
     */
    fun availability(micGranted: Boolean, modelPresent: Boolean): Int = when {
        !modelPresent -> NO_MODEL
        !micGranted -> NO_PERMISSION
        else -> READY
    }

    /** The error start() reports for an availability other than [READY]. */
    fun errorFor(availability: Int): Int = if (availability == NO_MODEL) ERROR_NO_MODEL else ERROR_NO_PERMISSION
}
