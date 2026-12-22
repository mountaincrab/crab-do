package com.mountaincrab.crabdo.agent

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.Closeable

// Feed the recognizer echo-cancelled PCM. Some providers ignore EXTRA_AUDIO_SOURCE.
// A non-blocking pipe prevents a provider that never reads from trapping the recorder.
@RequiresApi(33)
internal class EchoInput : Closeable {
    private var recorder: AudioRecord? = null
    private var canceller: AcousticEchoCanceler? = null
    private var pipe: Array<ParcelFileDescriptor>? = null
    @Volatile private var closed = false

    @SuppressLint("MissingPermission") // Same RECORD_AUDIO grant as VoiceInput.
    fun start(intent: Intent, onFailure: () -> Unit) {
        check(AcousticEchoCanceler.isAvailable())
        val rate = 16000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val size = AudioRecord.getMinBufferSize(rate, channel, format)
        check(size > 0)
        val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, channel,
            format, maxOf(size * 2, 6400))
        recorder = audio
        check(audio.state == AudioRecord.STATE_INITIALIZED)
        val effect = checkNotNull(AcousticEchoCanceler.create(audio.audioSessionId))
        canceller = effect
        effect.setEnabled(true)
        check(effect.enabled)
        val ends = ParcelFileDescriptor.createPipe()
        pipe = ends
        val output = ends[1].fileDescriptor
        Os.fcntlInt(output, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, ends[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, format)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
        kotlin.concurrent.thread(name = "Crabban echo input") {
            val buffer = ByteArray(640)
            try {
                while (!closed) {
                    val count = audio.read(buffer, 0, buffer.size)
                    if (closed) break
                    check(count > 0 && Os.write(output, buffer, 0, count) == count)
                }
            } catch (_: Exception) {
                if (!closed) onFailure()
            }
        }
    }

    override fun close() {
        closed = true
        recorder?.let { runCatching { it.stop() } }
        canceller?.release()
        recorder?.release()
        pipe?.forEach { runCatching { it.close() } }
    }
}
