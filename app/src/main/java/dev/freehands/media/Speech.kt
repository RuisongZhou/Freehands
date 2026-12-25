package dev.freehands.media

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reads text aloud with the phone's own voice. Nothing leaves the phone through us. */
object Speech {
    private var engine: TextToSpeech? = null

    /** Null when the phone has no working voice. */
    @Synchronized
    private fun engine(context: Context): TextToSpeech? {
        engine?.let { return it }
        val ready = CountDownLatch(1)
        var ok = false
        val made = TextToSpeech(context.applicationContext) { ok = it == TextToSpeech.SUCCESS; ready.countDown() }
        ready.await(5, TimeUnit.SECONDS)
        if (ok) engine = made else made.shutdown()
        return engine
    }

    fun say(context: Context, text: String): Boolean =
        engine(context)?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "say") == TextToSpeech.SUCCESS

    fun stop() {
        engine?.stop()
    }

    /** The same voice into a file, for a check that makes no noise. */
    fun toFile(context: Context, text: String, file: File): Boolean? {
        val engine = engine(context) ?: return null
        val done = CountDownLatch(1)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) = done.countDown()
            @Deprecated("the platform still calls it") override fun onError(id: String?) = done.countDown()
        })
        engine.synthesizeToFile(text, null, file, "file")
        return done.await(10, TimeUnit.SECONDS) && file.length() > 1000
    }
}
