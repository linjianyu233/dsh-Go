package io.github.ccch1mneyyy.dsh_app.wake

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * What a wake feels and sounds like: a short vibration, a beep, then the
 * cached 「我在」. The clip is synthesized once into `files/wake/here.wav`
 * (system TTS, offline), so a wake never calls a speech API.
 */
object WakePrompt {
    private const val TAG = "DshWake"
    private const val TEXT = "我在"
    private const val FILE = "wake/here.wav"

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var generating = false

    fun hasHere(context: Context): Boolean = File(context.filesDir, FILE).exists()

    fun play(context: Context) {
        vibrate(context)
        tone()
        playHere(context)
    }

    /** Synthesize 「我在」 once; failure leaves the beep as the whole prompt. */
    fun ensureHere(context: Context) {
        val file = File(context.filesDir, FILE)
        if (file.exists() || generating) return
        generating = true
        val app = context.applicationContext
        file.parentFile?.mkdirs()
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(app) { status ->
            if (status != TextToSpeech.SUCCESS) {
                generating = false
                runCatching { tts.shutdown() }
                return@TextToSpeech
            }
            runCatching { tts.setLanguage(Locale.CHINA) }
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    generating = false
                    main.post { runCatching { tts.shutdown() } }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    generating = false
                    main.post { runCatching { tts.shutdown() } }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    generating = false
                    main.post { runCatching { tts.shutdown() } }
                }
            })
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            }
            val result = runCatching { tts.synthesizeToFile(TEXT, params, file, "wake-here") }
                .getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                generating = false
                main.post { runCatching { tts.shutdown() } }
            }
        }
    }

    private fun vibrate(context: Context) {
        runCatching {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            vibrator.vibrate(150)
        }
    }

    private fun tone() {
        runCatching {
            val generator = ToneGenerator(AudioManager.STREAM_MUSIC, 85)
            generator.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            main.postDelayed({ runCatching { generator.release() } }, 260)
        }
    }

    private fun playHere(context: Context) {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return
        runCatching {
            player?.release()
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(file.path)
                prepare()
                start()
                setOnCompletionListener { done ->
                    done.release()
                    if (player === done) player = null
                }
            }
        }.onFailure {
            Log.w(TAG, "prompt: $it")
            player?.release()
            player = null
        }
    }
}
