package com.mesh.intercom

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class AudioEngine(private val context: Context) {
    private val sampleRate = 16000
    private val channelIn = AudioFormat.CHANNEL_IN_MONO
    private val channelOut = AudioFormat.CHANNEL_OUT_MONO
    private val encoding = AudioFormat.ENCODING_PCM_16BIT
    private val prefs = context.getSharedPreferences("mesh_prefs", Context.MODE_PRIVATE)

    @Volatile private var isRunning = false
    @Volatile var isMuted = false
    @Volatile var micGain: Float = prefs.getFloat("mic_gain", 1.0f)
    @Volatile var speakerBoost: Float = prefs.getFloat("speaker_boost", 1.2f)

    private val speakerTracks = ConcurrentHashMap<String, AudioTrack>()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun setGainValues(newMicGain: Float, newSpeakerBoost: Float) {
        micGain = newMicGain.coerceIn(0.5f, 3.0f)
        speakerBoost = newSpeakerBoost.coerceIn(0.5f, 3.0f)
        prefs.edit()
            .putFloat("mic_gain", micGain)
            .putFloat("speaker_boost", speakerBoost)
            .apply()
    }

    private fun applyPcmGain(pcmBytes: ByteArray, gain: Float): ByteArray {
        if (gain in 0.98f..1.02f) return pcmBytes
        val out = ByteArray(pcmBytes.size)
        val inBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val samples = pcmBytes.size / 2
        for (i in 0 until samples) {
            val amplified = (inBuf.short * gain).toInt()
            val clamped = amplified.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            outBuf.putShort(clamped)
        }
        return out
    }

    @SuppressLint("MissingPermission")
    fun startMicCapture(onPcmCaptured: (ByteArray) -> Unit) {
        if (isRunning) return
        isRunning = true
        enableHeadsetRouting()

        thread(name = "MicCaptureThread", isDaemon = true) {
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
            val bufferSize = maxOf(minBuf, 1280)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate, channelIn, encoding, bufferSize
            )

            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(recorder.audioSessionId)?.enabled = true
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(recorder.audioSessionId)?.enabled = true
            }

            val buffer = ByteArray(640)
            recorder.startRecording()

            while (isRunning) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0 && !isMuted) {
                    val boosted = applyPcmGain(buffer.copyOf(read), micGain)
                    onPcmCaptured(boosted)
                }
            }
            runCatching { recorder.stop(); recorder.release() }
        }
    }

    fun playPcmFromSpeaker(originId: String, pcmData: ByteArray) {
        if (!isRunning) return
        val track = speakerTracks.computeIfAbsent(originId) { createSpeakerTrack() }
        try {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            val boosted = applyPcmGain(pcmData, speakerBoost)
            track.write(boosted, 0, boosted.size, AudioTrack.WRITE_NON_BLOCKING)
        } catch (_: Exception) {
            speakerTracks.remove(originId)?.let { runCatching { it.stop(); it.release() } }
        }
    }

    private fun createSpeakerTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 1920))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    }

    private fun enableHeadsetRouting() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btDevice = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            if (btDevice != null) audioManager.setCommunicationDevice(btDevice)
        } else {
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true
        }
    }

    fun stopAll() {
        isRunning = false
        speakerTracks.values.forEach { runCatching { it.stop(); it.release() } }
        speakerTracks.clear()
        audioManager.mode = AudioManager.MODE_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        }
    }
}
