package com.portal.pebblebridge

import com.portal.pebblebridge.home.PcmRingBuffer
import com.portal.pebblebridge.home.WakeWordAction
import com.portal.pebblebridge.home.WakeWordPhase
import com.portal.pebblebridge.home.WakeWordSensitivity
import com.portal.pebblebridge.home.WakeWordStateMachine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordStateMachineTest {

  private fun silentChunk(frames: Int = WakeWordStateMachine.CHUNK_FRAMES): ShortArray =
    ShortArray(frames) { 0 }

  private fun voicedChunk(amplitude: Short = 2000, frames: Int = WakeWordStateMachine.CHUNK_FRAMES): ShortArray =
    ShortArray(frames) { amplitude }

  @Test
  fun ringBufferWrapsOldestFramesInOrder() {
    val ring = PcmRingBuffer(4)
    ring.push(shortArrayOf(1, 2, 3), 3)
    assertArrayEquals(shortArrayOf(1, 2, 3), ring.snapshot())
    ring.push(shortArrayOf(4, 5, 6), 3)
    assertArrayEquals(shortArrayOf(3, 4, 5, 6), ring.snapshot())
    ring.clear()
    assertEquals(0, ring.size())
  }

  @Test
  fun integerEnergyVadMatchesThreshold() {
    assertFalse(WakeWordStateMachine.isVoiced(silentChunk(), 320, rmsThreshold = 512))
    assertFalse(WakeWordStateMachine.isVoiced(voicedChunk(511), 320, rmsThreshold = 512))
    assertTrue(WakeWordStateMachine.isVoiced(voicedChunk(512), 320, rmsThreshold = 512))
    assertTrue(WakeWordStateMachine.isVoiced(voicedChunk(-600), 320, rmsThreshold = 512))
    assertFalse(WakeWordStateMachine.isVoiced(voicedChunk(2000), 0, rmsThreshold = 512))
  }

  @Test
  fun ackChimeBlankingIgnoresLoudBeepImmediatelyAfterArming() {
    val sm = WakeWordStateMachine(startTimeoutChunks = 3, armBlankChunks = 5, endSilenceChunks = 3, maxCaptureChunks = 20)
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    // 5 loud chime chunks during blanking must NOT trigger CAPTURING
    repeat(5) {
      assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = voicedChunk(4000), count = 320, suppressed = false))
      assertEquals(WakeWordPhase.ARMED, sm.phase)
    }
    // Subsequent silence times out cleanly without uploading anything
    repeat(2) {
      assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    }
    assertEquals(WakeWordAction.CANCELLED, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordPhase.IDLE, sm.phase)
    assertEquals(0, sm.takeSubmittedPcmBytes().size)
  }

  @Test
  fun wakeThenSilenceTimesOutWithoutUploadingAnything() {
    val sm = WakeWordStateMachine(startTimeoutChunks = 5, armBlankChunks = 0, endSilenceChunks = 3, maxCaptureChunks = 20)
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordPhase.ARMED, sm.phase)

    repeat(4) {
      assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
      assertEquals(WakeWordPhase.ARMED, sm.phase)
    }
    assertEquals(WakeWordAction.CANCELLED, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordPhase.IDLE, sm.phase)
    assertEquals(0, sm.takeSubmittedPcmBytes().size)
  }

  @Test
  fun wakeThenSpeechThenTrailingSilenceSubmitsWithPreRoll() {
    val sm = WakeWordStateMachine(
      startTimeoutChunks = 10,
      armBlankChunks = 0,
      endSilenceChunks = 3,
      maxCaptureChunks = 20,
      preRollFrames = 640, // 2 chunks
    )
    // Seed 1 chunk into pre-roll before wake
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = voicedChunk(100), count = 320, suppressed = false))
    // Wake fires
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    // Speech begins -> CAPTURE_STARTED (captures 640-frame pre-roll)
    assertEquals(WakeWordAction.CAPTURE_STARTED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertEquals(WakeWordPhase.CAPTURING, sm.phase)
    // 1 more voiced chunk
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = voicedChunk(2500), count = 320, suppressed = false))
    // 3 silent chunks -> SUBMITTED
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordAction.SUBMITTED, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordPhase.IDLE, sm.phase)

    val submitted = sm.takeSubmittedPcmBytes()
    // 640 pre-roll + 320 voiced + 3*320 silent = 1920 frames = 3840 bytes
    assertEquals(1920 * 2, submitted.size)
    // Taking clears the buffer
    assertEquals(0, sm.takeSubmittedPcmBytes().size)
  }

  @Test
  fun suppressedIgnoresWakeAndCancelsArmedAndCapturingWithZeroUpload() {
    val sm = WakeWordStateMachine(startTimeoutChunks = 10, armBlankChunks = 0, endSilenceChunks = 3, maxCaptureChunks = 20)
    // Suppressed in IDLE ignores wake
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = true, pcm = voicedChunk(2000), count = 320, suppressed = true))
    assertEquals(WakeWordPhase.IDLE, sm.phase)

    // Suppressed in ARMED cancels with 0 bytes
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordAction.CANCELLED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = true))
    assertEquals(WakeWordPhase.IDLE, sm.phase)
    assertEquals(0, sm.takeSubmittedPcmBytes().size)

    // Suppressed in CAPTURING cancels with 0 bytes
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordAction.CAPTURE_STARTED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertEquals(WakeWordAction.CANCELLED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = true))
    assertEquals(WakeWordPhase.IDLE, sm.phase)
    assertEquals(0, sm.takeSubmittedPcmBytes().size)
  }

  @Test
  fun maxCaptureCapForcesSubmissionOnContinuousSpeech() {
    val sm = WakeWordStateMachine(startTimeoutChunks = 5, armBlankChunks = 0, endSilenceChunks = 10, maxCaptureChunks = 4, preRollFrames = 320)
    assertEquals(WakeWordAction.ARMED, sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false))
    assertEquals(WakeWordAction.CAPTURE_STARTED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertEquals(WakeWordAction.NONE, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertEquals(WakeWordAction.SUBMITTED, sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false))
    assertTrue(sm.takeSubmittedPcmBytes().isNotEmpty())
  }

  @Test
  fun resetClearsPendingSubmittedAudio() {
    val sm = WakeWordStateMachine(startTimeoutChunks = 5, armBlankChunks = 0, endSilenceChunks = 1, maxCaptureChunks = 4, preRollFrames = 320)
    sm.tick(wakeEvent = true, pcm = silentChunk(), count = 320, suppressed = false)
    sm.tick(wakeEvent = false, pcm = voicedChunk(2000), count = 320, suppressed = false)
    assertEquals(WakeWordAction.SUBMITTED, sm.tick(wakeEvent = false, pcm = silentChunk(), count = 320, suppressed = false))
    sm.reset()
    assertEquals(0, sm.takeSubmittedPcmBytes().size)
  }

  @Test
  fun sensitivityFromIntClampsGracefully() {
    assertEquals(WakeWordSensitivity.LOW, WakeWordSensitivity.fromInt(0))
    assertEquals(WakeWordSensitivity.DEFAULT, WakeWordSensitivity.fromInt(1))
    assertEquals(WakeWordSensitivity.HIGH, WakeWordSensitivity.fromInt(2))
    assertEquals(WakeWordSensitivity.DEFAULT, WakeWordSensitivity.fromInt(99))
  }
}
