package com.mountaincrab.crabdo.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.*

internal class VoiceInput(private val context: Context) {
    var listening by mutableStateOf(false)
        private set
    var partial by mutableStateOf("")
        private set
    var ready by mutableStateOf(false)
        private set
    var speechStarted by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
    private var engine: SpeechRecognizer? = null
    private val main = Handler(Looper.getMainLooper())

    private var audio: java.io.Closeable? = null

    fun stop() {
        val old = engine
        engine = null
        main.removeCallbacksAndMessages(null)
        listening = false
        ready = false
        speechStarted = false
        partial = ""
        audio?.close()
        audio = null
        old?.cancel()
        old?.destroy()
    }

    fun start(
        followUp: Boolean,
        overlap: Boolean,
        pauseMillis: Long,
        confirmation: Boolean,
        onFailure: () -> Unit,
        onFinal: (String) -> Unit
    ) {
        stop()
        error = ""
        try {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                error = "Speech recognition unavailable. Type your message below."
                onFailure()
                return
            }
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            engine = recognizer
            var finishing = false
            fun complete(result: String) {
                if (engine !== recognizer) return
                val transcript = if (finishing && !confirmation) result.ifBlank { partial } else result
                val heardSpeech = speechStarted
                stop()
                if (transcript.isBlank()) {
                    if (!followUp || heardSpeech) error = "I didn’t catch that. Try again or type."
                    onFailure()
                } else onFinal(transcript)
            }

            // Some recognizers keep reading injected audio until the pipe reaches EOF.
            // Allow a final correction, then use the stable transcript exactly once.
            val finish = Runnable {
                if (engine !== recognizer) return@Runnable
                finishing = true
                main.postDelayed({ complete("") }, 1_000L)
                audio?.close()
                audio = null
                runCatching { recognizer.stopListening() }
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                private fun words(data: Bundle?) =
                    data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

                override fun onPartialResults(data: Bundle?) {
                    if (engine !== recognizer) return
                    val next = words(data).trim()
                    if (next.isBlank() || next == partial) return
                    partial = next
                    speechStarted = true
                    if (!finishing) {
                        main.removeCallbacks(finish)
                        main.postDelayed(finish, pauseMillis)
                    }
                }
                override fun onResults(data: Bundle?) {
                    complete(words(data))
                }
                override fun onError(code: Int) {
                    if (engine !== recognizer) return
                    if (finishing) return complete("")
                    stop()
                    if (!followUp || code != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        error = "Couldn’t hear a message. Try again or type."
                    }
                    onFailure()
                }
                override fun onReadyForSpeech(params: Bundle?) {
                    if (engine === recognizer) ready = true
                }
                override fun onBeginningOfSpeech() {
                    if (engine === recognizer) speechStarted = true
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            listening = true
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // Some services ignore this hint, so the stable transcript timer also uses it.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMillis)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMillis)
            }
            if (overlap) {
                check(android.os.Build.VERSION.SDK_INT >= 33)
                val source = EchoInput()
                audio = source
                source.start(intent) {
                    main.post {
                        if (engine === recognizer && !finishing) {
                            stop()
                            onFailure()
                        }
                    }
                }
            }
            recognizer.startListening(intent)
        } catch (_: Exception) {
            stop()
            error = "Couldn’t start the microphone. You can still type."
            onFailure()
        }
    }
}
