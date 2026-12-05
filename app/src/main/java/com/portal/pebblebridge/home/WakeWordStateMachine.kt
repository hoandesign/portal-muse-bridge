package com.portal.pebblebridge.home

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * Sensitivity presets matching Meta's `hey_muse.json` cutoffs (`ww_detector.c`).
 */
enum class WakeWordSensitivity(val nativeValue: Int, val label: String) {
  LOW(0, "Low"),
  DEFAULT(1, "Default"),
  HIGH(2, "High");

  companion object {
    fun fromInt(value: Int): WakeWordSensitivity =
      entries.firstOrNull { it.nativeValue == value } ?: DEFAULT
  }
}

enum class WakeWordPhase {
  IDLE,
  ARMED,
  CAPTURING,
}

enum class WakeWordAction {
  NONE,
  ARMED,
  CAPTURE_STARTED,
  CANCELLED,
  SUBMITTED,
}

/**
 * Fixed-capacity circular buffer holding recent 16 kHz mono PCM16 frames for pre-roll so the
 * opening syllable spoken right after "Hey Muse" is never clipped.
 */
class PcmRingBuffer(val capacityFrames: Int) {
  init {
    require(capacityFrames > 0) { "capacityFrames must be positive" }
  }

  private val storage = ShortArray(capacityFrames)
  private var head = 0
  private var fill = 0

  fun clear() {
    head = 0
    fill = 0
  }

  fun push(pcm: ShortArray, count: Int) {
    val n = count.coerceIn(0, pcm.size)
    for (i in 0 until n) {
      val writeIdx = (head + fill) % capacityFrames
      storage[writeIdx] = pcm[i]
      if (fill < capacityFrames) {
        fill++
      } else {
        head = (head + 1) % capacityFrames
      }
    }
  }

  fun snapshot(): ShortArray {
    val out = ShortArray(fill)
    for (i in 0 until fill) {
      out[i] = storage[(head + i) % capacityFrames]
    }
    return out
  }

  fun size(): Int = fill
}

/**
 * Pure-Kotlin wake-word session state machine mirroring Meta's `muse_wakeword.h`:
 *
 * - `IDLE`: buffers a 500 ms pre-roll; transitions to `ARMED` on an unsuppressed wake event.
 * - `ARMED`: blanks the first [armBlankChunks] (default 300 ms) so the Portal's ack chime cannot
 *   self-trigger energy VAD, then waits up to [startTimeoutChunks] (2.5 s) for voiced speech.
 *   If silence persists or [suppressed] becomes true, cancels cleanly back to `IDLE` with 0 bytes uploaded.
 * - `CAPTURING`: prepends the pre-roll and captures speech until [endSilenceChunks] (900 ms) of
 *   trailing silence or [maxCaptureChunks] (15 s), then emits [WakeWordAction.SUBMITTED].
 *   If [suppressed] becomes true during capture (e.g. TTS starts or Muse goes offline), cancels cleanly.
 */
class WakeWordStateMachine(
  private val startTimeoutChunks: Int = 125,   // 2.5 s at 20 ms/chunk (after chime blanking)
  private val armBlankChunks: Int = 15,        // 300 ms post-arm chime blanking window
  private val endSilenceChunks: Int = 45,      // 900 ms trailing silence
  private val maxCaptureChunks: Int = 750,     // 15 s hard cap
  private val preRollFrames: Int = 8_000,      // 500 ms at 16 kHz
  private val energyRmsThreshold: Int = DEFAULT_ENERGY_RMS_THRESHOLD,
) {
  companion object {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHUNK_FRAMES = 320 // 20 ms at 16 kHz
    /** Matches `MUSE_WAKEWORD_ENERGY_RMS_DEFAULT` (~ -36 dBFS). */
    const val DEFAULT_ENERGY_RMS_THRESHOLD = 512

    /** Integer mean-square energy check matching `muse_wakeword_energy_voiced`. */
    fun isVoiced(pcm: ShortArray, count: Int, rmsThreshold: Int = DEFAULT_ENERGY_RMS_THRESHOLD): Boolean {
      val n = count.coerceIn(0, pcm.size)
      if (n <= 0) return false
      var sumSq = 0L
      for (i in 0 until n) {
        val s = pcm[i].toLong()
        sumSq += s * s
      }
      val thresh = rmsThreshold.toLong()
      return sumSq >= thresh * thresh * n.toLong()
    }

    /** Normalized 0..1 visual mic level for the robot UI. */
    fun rmsLevel(pcm: ShortArray, count: Int): Float {
      val n = count.coerceIn(0, pcm.size)
      if (n <= 0) return 0f
      var sumSq = 0.0
      for (i in 0 until n) {
        val s = pcm[i].toDouble()
        sumSq += s * s
      }
      return (sqrt(sumSq / n) / 6000.0).coerceIn(0.0, 1.0).toFloat()
    }
  }

  var phase: WakeWordPhase = WakeWordPhase.IDLE
    private set

  private val preRoll = PcmRingBuffer(preRollFrames)
  private val capturePcm = ByteArrayOutputStream()
  private var blankChunksRemaining = 0
  private var armedChunks = 0
  private var captureChunks = 0
  private var silenceChunks = 0
  private var lastSubmittedPcm = ByteArray(0)

  fun reset() {
    phase = WakeWordPhase.IDLE
    preRoll.clear()
    capturePcm.reset()
    blankChunksRemaining = 0
    armedChunks = 0
    captureChunks = 0
    silenceChunks = 0
    lastSubmittedPcm = ByteArray(0)
  }

  fun takeSubmittedPcmBytes(): ByteArray {
    val bytes = lastSubmittedPcm
    lastSubmittedPcm = ByteArray(0)
    return bytes
  }

  fun tick(wakeEvent: Boolean, pcm: ShortArray, count: Int, suppressed: Boolean): WakeWordAction {
    val n = count.coerceIn(0, pcm.size)
    val voiced = isVoiced(pcm, n, energyRmsThreshold)

    return when (phase) {
      WakeWordPhase.IDLE -> {
        if (suppressed) {
          preRoll.clear()
          WakeWordAction.NONE
        } else {
          preRoll.push(pcm, n)
          if (wakeEvent) {
            phase = WakeWordPhase.ARMED
            blankChunksRemaining = armBlankChunks.coerceAtLeast(0)
            armedChunks = 0
            capturePcm.reset()
            if (blankChunksRemaining > 0) preRoll.clear()
            WakeWordAction.ARMED
          } else {
            WakeWordAction.NONE
          }
        }
      }

      WakeWordPhase.ARMED -> {
        if (suppressed) {
          reset()
          return WakeWordAction.CANCELLED
        }
        if (blankChunksRemaining > 0) {
          blankChunksRemaining--
          // Discard ack-chime audio so the Portal's own beep cannot trigger VAD or pollute preRoll.
          if (blankChunksRemaining == 0) preRoll.clear()
          return WakeWordAction.NONE
        }
        preRoll.push(pcm, n)
        if (voiced) {
          // Snapshot pre-roll (includes this chunk) so the first syllable is preserved.
          capturePcm.reset()
          writeLittleEndian(capturePcm, preRoll.snapshot())
          preRoll.clear()
          phase = WakeWordPhase.CAPTURING
          captureChunks = 1
          silenceChunks = 0
          WakeWordAction.CAPTURE_STARTED
        } else {
          armedChunks++
          if (armedChunks >= startTimeoutChunks) {
            reset()
            WakeWordAction.CANCELLED
          } else {
            WakeWordAction.NONE
          }
        }
      }

      WakeWordPhase.CAPTURING -> {
        if (suppressed) {
          reset()
          return WakeWordAction.CANCELLED
        }
        writeLittleEndian(capturePcm, pcm, n)
        captureChunks++
        if (voiced) {
          silenceChunks = 0
        } else {
          silenceChunks++
        }
        if (silenceChunks >= endSilenceChunks || captureChunks >= maxCaptureChunks) {
          val submitted = capturePcm.toByteArray()
          reset()
          lastSubmittedPcm = submitted
          WakeWordAction.SUBMITTED
        } else {
          WakeWordAction.NONE
        }
      }
    }
  }

  private fun writeLittleEndian(out: ByteArrayOutputStream, pcm: ShortArray, count: Int = pcm.size) {
    val buf = ByteArray(count * 2)
    for (i in 0 until count) {
      val v = pcm[i].toInt()
      buf[2 * i] = (v and 0xFF).toByte()
      buf[2 * i + 1] = ((v ushr 8) and 0xFF).toByte()
    }
    out.write(buf)
  }
}
