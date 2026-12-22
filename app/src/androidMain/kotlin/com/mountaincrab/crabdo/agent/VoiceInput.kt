package com.mountaincrab.crabdo.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    var sendAt by mutableStateOf<Long?>(null)
        private set
    var error by mutableStateOf("")
    private var engine: SpeechRecognizer? = null
    private val main = Handler(Looper.getMainLooper())
    private var audio: java.io.Closeable? = null

    private fun releaseRecognizer() {
        val old = engine
        engine = null
        audio?.close()
        audio = null
        old?.cancel()
        old?.destroy()
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        listening = false
        ready = false
        speechStarted = false
        partial = ""
        sendAt = null
        releaseRecognizer()
    }

    fun start(
        followUp: Boolean,
        duringPlayback: () -> Boolean,
        isEcho: (String) -> Boolean,
        pauseMillis: Long,
        confirmation: Boolean,
        onFailure: () -> Unit,
        onFinal: (String) -> Unit
    ) {
        stop()
        error = ""
        listening = true
        Utterance(followUp, duringPlayback, isEcho, pauseMillis, confirmation, onFailure, onFinal).listen()
    }

    // Android can end a recognition session in the middle of one spoken prompt.
    // Keep completed phrases and the send deadline across recognizer restarts.
    private inner class Utterance(
        val followUp: Boolean,
        val duringPlayback: () -> Boolean,
        val isEcho: (String) -> Boolean,
        val pauseMillis: Long,
        val confirmation: Boolean,
        val onFailure: () -> Unit,
        val onFinal: (String) -> Unit
    ) {
        private var prefix = ""
        private var segmentStarted = false
        private var finishing = false
        private val noWords = Runnable { fail("I didn’t catch that. Try again or type.") }
        private val finish = Runnable {
            if (!segmentStarted) {
                complete(prefix)
            } else {
                // Some services wait for EOF on injected audio. Give them a bounded
                // opportunity to correct the partial transcript before using it.
                finishing = true
                main.postDelayed({ finishWithPartial() }, 1_000L)
                audio?.close()
                audio = null
                runCatching { engine?.stopListening() }
            }
        }

        private fun complete(text: String) {
            stop()
            onFinal(text)
        }

        private fun fail(message: String) {
            stop()
            error = message
            onFailure()
        }

        private fun finishWithPartial() {
            when {
                confirmation || partial.isBlank() || partial == prefix -> fail("I didn’t catch that. Try again or type.")
                isEcho(partial) -> fail("")
                else -> complete(partial)
            }
        }

        private fun update(words: String) {
            main.removeCallbacks(noWords)
            val text = if (prefix.isEmpty()) words else "$prefix $words"
            speechStarted = true
            segmentStarted = true
            if (partial == text) return
            partial = text
            if (finishing) return
            main.removeCallbacks(finish)
            val deadline = SystemClock.uptimeMillis() + pauseMillis
            if (!confirmation) sendAt = deadline
            main.postAtTime(finish, deadline)
        }

        private fun result(words: String) {
            if (words.isBlank()) {
                noResult(SpeechRecognizer.ERROR_NO_MATCH)
                return
            }
            if (prefix.isEmpty() && isEcho(words)) return fail("")
            update(words)
            if (finishing || confirmation) {
                complete(partial)
                return
            }
            prefix = partial
            segmentStarted = false
            releaseRecognizer()
            // Keep the original deadline if the final text matches the last partial.
            // A new phrase can cancel it as soon as speech starts.
            if ((sendAt ?: 0L) > SystemClock.uptimeMillis() + 250L) listen()
        }

        private fun noResult(code: Int) {
            if (finishing) return finishWithPartial()
            val silence = code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || code == SpeechRecognizer.ERROR_NO_MATCH
            if (prefix.isNotEmpty() && !segmentStarted) {
                releaseRecognizer()
                // Silent retries must never extend the user's pause setting.
                if (silence && (sendAt ?: 0L) > SystemClock.uptimeMillis() + 500L) {
                    main.postDelayed({ listen() }, 250L)
                }
                return
            }
            fail(if (followUp && silence && !speechStarted) "" else "Couldn’t hear a message. Try again or type.")
        }

        fun listen() {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    fail("Speech recognition unavailable. Type your message below.")
                    return
                }
                val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                engine = recognizer
                recognizer.setRecognitionListener(listener(recognizer))
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMillis)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMillis)
                }
                if (duringPlayback()) {
                    check(android.os.Build.VERSION.SDK_INT >= 33)
                    val source = EchoInput()
                    audio = source
                    source.start(intent) {
                        main.post {
                            if (engine === recognizer && !finishing) noResult(SpeechRecognizer.ERROR_AUDIO)
                        }
                    }
                }
                recognizer.startListening(intent)
            } catch (_: Exception) {
                if (prefix.isNotEmpty()) releaseRecognizer()
                else fail("Couldn’t start the microphone. You can still type.")
            }
        }

        private fun listener(recognizer: SpeechRecognizer) = object : RecognitionListener {
            private fun words(data: Bundle?) =
                data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()

            override fun onPartialResults(data: Bundle?) {
                if (engine !== recognizer) return
                val next = words(data)
                if (next.isNotBlank()) update(next)
            }
            override fun onResults(data: Bundle?) {
                if (engine === recognizer) result(words(data))
            }
            override fun onError(code: Int) {
                if (engine === recognizer) noResult(code)
            }
            override fun onReadyForSpeech(params: Bundle?) {
                if (engine === recognizer) ready = true
            }
            override fun onBeginningOfSpeech() {
                if (engine !== recognizer || finishing || segmentStarted) return
                speechStarted = true
                segmentStarted = true
                sendAt = null
                main.removeCallbacks(finish)
                main.postDelayed(noWords, 30_000L)
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }
}
