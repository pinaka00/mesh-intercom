package com.mesh.intercom

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class AudioEngine(private val context: Context) {
    private val sampleRate = 16000
    private val channelIn = AudioFormat.CHANNEL_IN_MONO
    private val channelOut = AudioFormat.CHANNEL_OUT_MONO
    private val encoding = AudioFormat.ENCODING_PCM_16BIT

    @Volatile private var isRunning = false
    @Volatile var isMuted = false

    private val speakerTracks = ConcurrentHashMap<String, AudioTrack>()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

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
                    onPcmCaptured(buffer.copyOf(read))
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
            track.write(pcmData, 0, pcmData.size, AudioTrack.WRITE_NON_BLOCKING)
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
