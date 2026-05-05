package com.onenos.aeris.tts

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.penumbraos.mabl.sdk.ITtsCallback
import com.penumbraos.mabl.sdk.ITtsService
import com.penumbraos.mabl.sdk.MablService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Timer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.timerTask

private const val TAG = "AerisTtsService"
private const val GATEWAY_URL = "https://pin.onenos.ai/api/mabl/v1/audio/speech"
private const val VOICE_CONFIG_URL = "https://pin.onenos.ai/api/operative/voice-config"
private const val PIN_TOKEN = "pin-relay-shared-secret"
private const val SAMPLE_RATE = 24000
private const val FLUSH_DELAY_MS = 450L

class AerisTtsService : MablService("AerisTtsService") {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val executor = Executors.newSingleThreadExecutor()
    private val playbackGeneration = AtomicInteger(0)

    @Volatile
    private var currentCallback: ITtsCallback? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    private var utteranceAccumulator = ""
    private var utteranceTimer: Timer? = null

    private val binder = object : ITtsService.Stub() {
        override fun registerCallback(callback: ITtsCallback) {
            currentCallback = callback
        }

        override fun speakImmediately(text: String) {
            val utterance = text.trim()
            if (utterance.isEmpty()) return
            clearAccumulator()
            enqueuePlayback(utterance)
        }

        override fun speakIncremental(text: String) {
            val chunk = text.trim()
            if (chunk.isEmpty()) return
            utteranceAccumulator = listOf(utteranceAccumulator, chunk)
                .filter { it.isNotBlank() }
                .joinToString(" ")

            if (chunk.contains(Regex("[.,?!:;()]"))) {
                flushAccumulator()
                return
            }

            if (utteranceTimer == null) {
                utteranceTimer = Timer()
                utteranceTimer?.schedule(
                    timerTask { flushAccumulator() },
                    FLUSH_DELAY_MS
                )
            }
        }

        override fun stopSpeaking() {
            stopPlayback()
            clearAccumulator()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        stopPlayback()
        executor.shutdownNow()
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    @Synchronized
    private fun flushAccumulator() {
        val utterance = utteranceAccumulator.trim()
        clearAccumulator()
        if (utterance.isNotEmpty()) {
            enqueuePlayback(utterance)
        }
    }

    @Synchronized
    private fun clearAccumulator() {
        utteranceTimer?.cancel()
        utteranceTimer = null
        utteranceAccumulator = ""
    }

    private fun enqueuePlayback(text: String) {
        val generation = playbackGeneration.incrementAndGet()
        stopTrackOnly()
        executor.execute {
            try {
                val voice = fetchAerisVoice()
                val pcm = fetchAerisAudio(text, voice)
                playPcm(pcm, generation)
            } catch (e: Exception) {
                Log.e(TAG, "Aeris TTS failed silently: ${e.message}", e)
                notifyError(e.message ?: "Aeris TTS failed")
            }
        }
    }

    private fun stopPlayback() {
        playbackGeneration.incrementAndGet()
        stopTrackOnly()
    }

    @Synchronized
    private fun stopTrackOnly() {
        val track = audioTrack ?: return
        try {
            track.pause()
        } catch (_: Exception) {
        }
        try {
            track.flush()
        } catch (_: Exception) {
        }
        try {
            track.stop()
        } catch (_: Exception) {
        }
        track.release()
        audioTrack = null
    }

    private fun fetchAerisVoice(): String {
        val request = Request.Builder()
            .url("$VOICE_CONFIG_URL?operative=aeris")
            .header("Authorization", "Bearer $PIN_TOKEN")
            .header("X-Pin-Token", PIN_TOKEN)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("voice-config HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw IllegalStateException("Empty voice-config body")
            val voice = JSONObject(body).optString("voice", "")
            if (voice.isBlank()) {
                throw IllegalStateException("voice-config returned blank voice")
            }
            return voice
        }
    }

    private fun fetchAerisAudio(text: String, voice: String): ByteArray {
        val body = JSONObject().apply {
            put("model", "aeris-runtime")
            put("voice", voice)
            put("input", text)
            put("response_format", "pcm")
        }.toString().toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url(GATEWAY_URL)
            .post(body)
            .header("Authorization", "Bearer $PIN_TOKEN")
            .header("X-Pin-Token", PIN_TOKEN)
            .header("Content-Type", "application/json")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("audio/speech HTTP ${response.code}")
            }
            return response.body?.bytes() ?: throw IllegalStateException("Empty audio body")
        }
    }

    private fun playPcm(pcm: ByteArray, generation: Int) {
        if (playbackGeneration.get() != generation) return

        val minBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            maxOf(minBufferSize, pcm.size),
            AudioTrack.MODE_STATIC,
            AudioTrack.WRITE_NON_BLOCKING
        )

        synchronized(this) {
            if (playbackGeneration.get() != generation) {
                track.release()
                return
            }
            audioTrack = track
        }

        notifyStarted()
        val bytesWritten = track.write(pcm, 0, pcm.size)
        if (bytesWritten <= 0) {
            synchronized(this) {
                if (audioTrack === track) {
                    audioTrack = null
                }
            }
            track.release()
            throw IllegalStateException("AudioTrack write failed: $bytesWritten")
        }

        track.play()
        val durationMs = (pcm.size / 2L * 1000L) / SAMPLE_RATE
        Thread.sleep(durationMs + 100L)

        synchronized(this) {
            if (audioTrack === track) {
                audioTrack = null
            }
        }
        track.release()

        if (playbackGeneration.get() == generation) {
            notifyFinished()
        }
    }

    private fun notifyStarted() {
        try {
            currentCallback?.onSpeechStarted()
        } catch (e: RemoteException) {
            Log.e(TAG, "Failed to notify TTS start", e)
        }
    }

    private fun notifyFinished() {
        try {
            currentCallback?.onSpeechFinished()
        } catch (e: RemoteException) {
            Log.e(TAG, "Failed to notify TTS finish", e)
        }
    }

    private fun notifyError(message: String) {
        try {
            currentCallback?.onError(message)
        } catch (e: RemoteException) {
            Log.e(TAG, "Failed to notify TTS error", e)
        }
    }
}
