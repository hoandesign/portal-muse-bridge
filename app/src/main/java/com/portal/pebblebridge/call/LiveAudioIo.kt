package com.portal.pebblebridge.call

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Audio I/O abstraction so [LiveVoiceCall] can be tested on the JVM without Android AudioRecord/AudioTrack. */
interface VoiceAudioPort {
  fun start()
  fun stopRecording()
  fun readFrame(buffer: ByteArray): Int
  fun writePcm(pcm: ByteArray)
  fun flushPlayback()
  fun close()
}

/**
 * Full-duplex Android `AudioRecord` + `AudioTrack` wrapper for Live Voice (24 kHz) and
 * Live Video (48 kHz) calls on Meta Portal, with hardware AEC/NS when available.
 */
class LiveAudioIo(val sampleRate: Int) : VoiceAudioPort {
  companion object {
    private const val TAG = "LiveAudioIo"

    fun pcmRms(pcm16Le: ByteArray): Double {
      if (pcm16Le.size < 2) return 0.0
      val count = pcm16Le.size / 2
      val bb = ByteBuffer.wrap(pcm16Le).order(ByteOrder.LITTLE_ENDIAN)
      var sum = 0.0
      for (i in 0 until count) {
        val s = bb.short.toDouble()
        sum += s * s
      }
      return sqrt(sum / count)
    }
  }

  @Volatile private var audioRecord: AudioRecord? = null
  private var audioTrack: AudioTrack? = null
  private var aec: AcousticEchoCanceler? = null
  private var ns: NoiseSuppressor? = null
  private val playLock = Any()

  @SuppressLint("MissingPermission")
  override fun start() {
    val recMin = AudioRecord.getMinBufferSize(
      sampleRate,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(sampleRate / 10 * 2)

    val record = AudioRecord(
      MediaRecorder.AudioSource.VOICE_COMMUNICATION,
      sampleRate,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
      recMin * 2,
    )
    if (record.state != AudioRecord.STATE_INITIALIZED) {
      record.release()
      throw IllegalStateException("AudioRecord failed to initialize at ${sampleRate}Hz (check RECORD_AUDIO permission)")
    }
    if (AcousticEchoCanceler.isAvailable()) {
      aec = runCatching { AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull()
    }
    if (NoiseSuppressor.isAvailable()) {
      ns = runCatching { NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull()
    }

    val playMin = AudioTrack.getMinBufferSize(
      sampleRate,
      AudioFormat.CHANNEL_OUT_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(sampleRate / 10 * 2)

    val track = AudioTrack.Builder()
      .setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build()
      )
      .setAudioFormat(
        AudioFormat.Builder()
          .setSampleRate(sampleRate)
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
          .build()
      )
      .setBufferSizeInBytes(playMin * 3)
      .setTransferMode(AudioTrack.MODE_STREAM)
      .build()

    if (track.state != AudioTrack.STATE_INITIALIZED) {
      runCatching { aec?.release() }; aec = null
      runCatching { ns?.release() }; ns = null
      record.release()
      track.release()
      throw IllegalStateException("AudioTrack failed to initialize at ${sampleRate}Hz")
    }

    record.startRecording()
    track.play()
    audioRecord = record
    audioTrack = track
    Log.i(TAG, "LiveAudioIo started at ${sampleRate}Hz (AEC=${aec != null}, NS=${ns != null})")
  }

  /** Stops recording without releasing native resources, safely unblocking any active [readFrame]. */
  override fun stopRecording() {
    runCatching { audioRecord?.stop() }
  }

  /** Reads exactly [buffer.size] bytes from the microphone, returning bytes read (or <= 0 on stop). */
  override fun readFrame(buffer: ByteArray): Int {
    val rec = audioRecord ?: return -1
    var offset = 0
    while (offset < buffer.size) {
      val n = rec.read(buffer, offset, buffer.size - offset)
      if (n <= 0) return if (offset > 0) offset else n
      offset += n
    }
    return offset
  }

  override fun writePcm(pcm: ByteArray) {
    synchronized(playLock) {
      val track = audioTrack ?: return
      if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
        runCatching { track.play() }
      }
      runCatching { track.write(pcm, 0, pcm.size) }
    }
  }

  override fun flushPlayback() {
    synchronized(playLock) {
      val track = audioTrack ?: return
      runCatching {
        track.pause()
        track.flush()
        track.play()
      }
    }
  }

  override fun close() {
    runCatching { aec?.release() }
    aec = null
    runCatching { ns?.release() }
    ns = null
    val rec = audioRecord
    audioRecord = null
    if (rec != null) {
      runCatching { rec.stop() }
      runCatching { rec.release() }
    }
    synchronized(playLock) {
      val track = audioTrack
      audioTrack = null
      if (track != null) {
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
      }
    }
  }
}
