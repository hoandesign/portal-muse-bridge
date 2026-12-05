package com.portal.pebblebridge.home

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.util.Log
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.Speaker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Abstraction over the native Hey Muse detector for clean unit testing. */
interface HeyMuseDetector {
  fun isOk(): Boolean
  fun setSuppressed(suppressed: Boolean)
  fun reset()
  /** Returns true when "Hey Muse" wake event fires on this 16 kHz mono PCM16 chunk. */
  fun feed(pcm: ShortArray, count: Int): Boolean
  fun destroy()
}

/**
 * JNI wrapper around Meta's official `hey_muse.pte` streaming MixedNet runner
 * (`libmuse_wakeword_jni.so`, built by `scripts/build-wakeword-android.sh`).
 */
internal class NativeHeyMuseDetector private constructor(private var handle: Long) : HeyMuseDetector {
  companion object {
    private const val TAG = "NativeHeyMuseDetector"

    @Volatile private var loadAttempted = false
    @Volatile private var libraryLoaded = false

    fun isLibraryAvailable(): Boolean {
      if (!loadAttempted) {
        synchronized(this) {
          if (!loadAttempted) {
            loadAttempted = true
            libraryLoaded = try {
              System.loadLibrary("muse_wakeword_jni")
              true
            } catch (e: UnsatisfiedLinkError) {
              Log.w(TAG, "libmuse_wakeword_jni.so not available on this device/ABI: ${e.message}")
              false
            }
          }
        }
      }
      return libraryLoaded
    }

    fun create(sensitivity: WakeWordSensitivity): NativeHeyMuseDetector? {
      if (!isLibraryAvailable()) return null
      val h = try {
        nativeCreate(sensitivity.nativeValue)
      } catch (e: Throwable) {
        Log.e(TAG, "nativeCreate failed", e)
        0L
      }
      return if (h != 0L) NativeHeyMuseDetector(h) else null
    }

    @JvmStatic private external fun nativeCreate(sensitivity: Int): Long
    @JvmStatic private external fun nativeDestroy(handle: Long)
    @JvmStatic private external fun nativeReset(handle: Long)
    @JvmStatic private external fun nativeSetSuppressed(handle: Long, suppressed: Boolean)
    @JvmStatic private external fun nativeOk(handle: Long): Boolean
    @JvmStatic private external fun nativeFeed(handle: Long, pcm: ShortArray, count: Int): Int
  }

  override fun isOk(): Boolean = handle != 0L && nativeOk(handle)
  override fun setSuppressed(suppressed: Boolean) { if (handle != 0L) nativeSetSuppressed(handle, suppressed) }
  override fun reset() { if (handle != 0L) nativeReset(handle) }
  override fun feed(pcm: ShortArray, count: Int): Boolean =
    handle != 0L && nativeFeed(handle, pcm, count) == 1
  override fun destroy() {
    val h = handle
    handle = 0L
    if (h != 0L) nativeDestroy(h)
  }
}

/**
 * Always-on local "Hey Muse" wake-word listener running on a dedicated background thread inside
 * `BridgeService`. Zero audio leaves the Portal until "Hey Muse" is detected AND speech follows
 * within 2.5 s; the captured speech is then sent as a 16 kHz WAV voice note to Muse's configured
 * side chat (`BridgeRepository.config.value.museSessionId`).
 *
 * Mic arbitration (Android 9 / API 28):
 * - External mic owners (`"ptt"` for hold-to-talk, `"live_call:<id>"` for Live Voice/Video Call)
 *   call [acquireExternalMic] before opening their own `AudioRecord`, which synchronously stops and
 *   releases the wake-word `AudioRecord`, then call [releaseExternalMic] when finished.
 */
object WakeWordEngine {
  private const val TAG = "WakeWordEngine"
  /** Hold suppression for 400 ms after TTS stops to let room echo & audio buffers drain. */
  private const val POST_TTS_TAIL_CHUNKS = 20

  enum class Status(val label: String) {
    OFF("Off"),
    STARTING("Starting..."),
    LISTENING("Listening for \"Hey Muse\""),
    ARMED("Heard \"Hey Muse\" — speak now"),
    CAPTURING("Capturing voice note..."),
    PAUSED_MIC("Paused (mic in use)"),
    PAUSED_SPEAKING("Paused (Portal speaking)"),
    PAUSED_OFFLINE("Paused (Muse offline)"),
    NO_PERMISSION("Microphone permission needed"),
    UNAVAILABLE("Wake-word library unavailable"),
    ERROR("Microphone unavailable"),
  }

  private class WorkerHandle(
    val stopFlag: AtomicBoolean = AtomicBoolean(false),
    val doneLatch: CountDownLatch = CountDownLatch(1),
    @Volatile var recorder: AudioRecord? = null,
    @Volatile var thread: Thread? = null,
  )

  private val _status = MutableStateFlow(Status.OFF)
  val status: StateFlow<Status> = _status.asStateFlow()

  private val lock = Any()
  private var appContext: Context? = null
  private val externalMicHolders = LinkedHashSet<String>()
  private var enabled = false
  private var sensitivity = WakeWordSensitivity.DEFAULT
  private var currentWorker: WorkerHandle? = null

  @Volatile private var cancelCaptureRequested = false

  fun init(context: Context) {
    synchronized(lock) {
      appContext = context.applicationContext
    }
    syncFromSettings()
  }

  fun syncFromSettings() {
    val s = HomePrefs.settings.value
    configure(s.wakeWordEnabled, WakeWordSensitivity.fromInt(s.wakeWordSensitivity))
  }

  fun configure(enable: Boolean, newSensitivity: WakeWordSensitivity) {
    val needRestart: Boolean
    val shouldRun: Boolean
    synchronized(lock) {
      needRestart = currentWorker != null && sensitivity != newSensitivity
      enabled = enable
      sensitivity = newSensitivity
      shouldRun = enabled && externalMicHolders.isEmpty()
    }
    if (!shouldRun || needRestart) {
      stopWorkerBlocking(600L)
    }
    if (shouldRun) {
      startWorkerIfNeeded()
    } else {
      synchronized(lock) {
        _status.value = if (!enabled) Status.OFF else Status.PAUSED_MIC
      }
    }
  }

  /** Cancels an active hands-free wake capture (e.g. user tapped to dismiss the bubble). */
  fun cancelActiveCapture() {
    cancelCaptureRequested = true
  }

  /**
   * Synchronously releases the wake-word `AudioRecord` so [owner] (e.g. `"ptt"` or `"live_call:1"`)
   * gets exclusive microphone access on Android 9 without contention.
   */
  fun acquireExternalMic(owner: String) {
    val hasWorker: Boolean
    synchronized(lock) {
      externalMicHolders.add(owner)
      hasWorker = currentWorker != null
    }
    if (hasWorker) {
      stopWorkerBlocking(600L)
    }
    synchronized(lock) {
      if (enabled && externalMicHolders.isNotEmpty()) {
        _status.value = Status.PAUSED_MIC
      }
    }
  }

  /** Releases [owner]'s mic hold and resumes wake-word listening if enabled and no other holder remains. */
  fun releaseExternalMic(owner: String) {
    val shouldResume: Boolean
    synchronized(lock) {
      externalMicHolders.remove(owner)
      shouldResume = enabled && externalMicHolders.isEmpty()
    }
    if (shouldResume) {
      startWorkerIfNeeded()
    } else {
      synchronized(lock) {
        _status.value = if (!enabled) Status.OFF else Status.PAUSED_MIC
      }
    }
  }

  fun shutdown() {
    synchronized(lock) {
      enabled = false
      externalMicHolders.clear()
    }
    stopWorkerBlocking(600L)
    _status.value = Status.OFF
  }

  private fun startWorkerIfNeeded() {
    val ctx: Context
    val sens: WakeWordSensitivity
    val handle: WorkerHandle
    synchronized(lock) {
      if (currentWorker != null || !enabled || externalMicHolders.isNotEmpty()) return
      ctx = appContext ?: return
      if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
        _status.value = Status.NO_PERMISSION
        return
      }
      if (!NativeHeyMuseDetector.isLibraryAvailable()) {
        _status.value = Status.UNAVAILABLE
        return
      }
      sens = sensitivity
      handle = WorkerHandle()
      currentWorker = handle
      cancelCaptureRequested = false
      _status.value = Status.STARTING
      val t = Thread({ runAudioLoop(sens, handle) }, "HeyMuseWakeWord").apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 1
      }
      handle.thread = t
      t.start()
    }
  }

  private fun stopWorkerBlocking(timeoutMs: Long) {
    val handle: WorkerHandle?
    synchronized(lock) {
      handle = currentWorker
      handle?.stopFlag?.set(true)
    }
    if (handle == null) return
    runCatching { handle.recorder?.stop() }
    val finished = handle.doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    if (!finished) {
      Log.w(TAG, "Wake-word worker did not exit within ${timeoutMs}ms; keeping worker slot locked until exit")
    }
  }

  private fun runAudioLoop(sens: WakeWordSensitivity, handle: WorkerHandle) {
    var detector: HeyMuseDetector? = null
    var recorder: AudioRecord? = null
    val sm = WakeWordStateMachine()
    try {
      detector = NativeHeyMuseDetector.create(sens)
      if (handle.stopFlag.get()) return
      if (detector == null || !detector.isOk()) {
        Log.e(TAG, "Failed to initialize Hey Muse native detector")
        _status.value = Status.UNAVAILABLE
        return
      }

      val minBuf = AudioRecord.getMinBufferSize(
        WakeWordStateMachine.SAMPLE_RATE_HZ,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
      val bufBytes = maxOf(minBuf, WakeWordStateMachine.SAMPLE_RATE_HZ) // >= 0.5 s buffer
      @Suppress("MissingPermission")
      val rec = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        WakeWordStateMachine.SAMPLE_RATE_HZ,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufBytes,
      )
      if (rec.state != AudioRecord.STATE_INITIALIZED) {
        rec.release()
        Log.e(TAG, "AudioRecord failed to initialize for wake word")
        _status.value = Status.ERROR
        return
      }
      recorder = rec
      handle.recorder = rec
      if (handle.stopFlag.get()) return
      rec.startRecording()
      if (handle.stopFlag.get()) return
      _status.value = Status.LISTENING
      Log.i(TAG, "Hey Muse wake-word listener active (sensitivity=${sens.label})")

      val chunk = ShortArray(WakeWordStateMachine.CHUNK_FRAMES)
      var lastSuppressed = false
      var postTtsTailRemaining = 0

      while (!handle.stopFlag.get()) {
        val n = rec.read(chunk, 0, chunk.size)
        if (handle.stopFlag.get()) break
        if (n <= 0) {
          if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
            Log.w(TAG, "AudioRecord read error $n; stopping wake-word loop")
            _status.value = Status.ERROR
            break
          }
          continue
        }

        if (cancelCaptureRequested) {
          cancelCaptureRequested = false
          if (sm.phase != WakeWordPhase.IDLE) {
            sm.reset()
            detector.reset()
            Assistant.onWakeWordCancelled()
          }
        }

        val speakingNow = Speaker.speaking.value
        if (speakingNow) {
          postTtsTailRemaining = POST_TTS_TAIL_CHUNKS
        } else if (postTtsTailRemaining > 0) {
          postTtsTailRemaining--
        }
        val ttsActive = speakingNow || postTtsTailRemaining > 0
        val online = MuseLinkClient.activeInstance?.linkState?.value ==
          com.portal.pebblebridge.model.LinkState.CONNECTED_ONLINE
        val assistantBusy = Assistant.state.value is Assistant.State.Thinking
        val suppressed = ttsActive || !online || (sm.phase == WakeWordPhase.IDLE && assistantBusy)

        if (suppressed != lastSuppressed) {
          detector.setSuppressed(suppressed)
          lastSuppressed = suppressed
        }
        if (sm.phase == WakeWordPhase.IDLE) {
          val desiredStatus = when {
            ttsActive -> Status.PAUSED_SPEAKING
            !online -> Status.PAUSED_OFFLINE
            else -> Status.LISTENING
          }
          if (_status.value != desiredStatus) _status.value = desiredStatus
        }

        val wake = if (sm.phase == WakeWordPhase.IDLE && !suppressed) {
          detector.feed(chunk, n)
        } else {
          false
        }

        val action = sm.tick(wakeEvent = wake, pcm = chunk, count = n, suppressed = suppressed)
        when (action) {
          WakeWordAction.ARMED -> {
            Log.i(TAG, "Wake word 'Hey Muse' detected!")
            ScreenController.wake()
            Speaker.stop()
            playAckChime()
            _status.value = Status.ARMED
            Assistant.onWakeWordListening(WakeWordStateMachine.rmsLevel(chunk, n))
          }
          WakeWordAction.CAPTURE_STARTED -> {
            _status.value = Status.CAPTURING
            Assistant.onWakeWordListening(WakeWordStateMachine.rmsLevel(chunk, n))
          }
          WakeWordAction.CANCELLED -> {
            Log.i(TAG, "Wake word capture cancelled (timeout or suppressed)")
            detector.reset()
            Assistant.onWakeWordCancelled()
            _status.value = when {
              ttsActive -> Status.PAUSED_SPEAKING
              !online -> Status.PAUSED_OFFLINE
              else -> Status.LISTENING
            }
          }
          WakeWordAction.SUBMITTED -> {
            val pcmBytes = sm.takeSubmittedPcmBytes()
            Log.i(TAG, "Wake word capture complete (${pcmBytes.size} PCM bytes) -> sending to Muse side chat")
            detector.reset()
            _status.value = Status.LISTENING
            Assistant.submitVoiceNote(pcmBytes)
          }
          WakeWordAction.NONE -> {
            if (sm.phase == WakeWordPhase.ARMED || sm.phase == WakeWordPhase.CAPTURING) {
              Assistant.onWakeWordListening(WakeWordStateMachine.rmsLevel(chunk, n))
            }
          }
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Wake-word audio loop crashed", e)
      _status.value = Status.ERROR
    } finally {
      if (sm.phase != WakeWordPhase.IDLE) {
        Assistant.onWakeWordCancelled()
      }
      handle.recorder = null
      runCatching { recorder?.stop() }
      runCatching { recorder?.release() }
      runCatching { detector?.destroy() }
      var shouldAutoStartNext = false
      synchronized(lock) {
        if (currentWorker === handle) {
          currentWorker = null
          shouldAutoStartNext = enabled && externalMicHolders.isEmpty() && handle.stopFlag.get()
        }
      }
      handle.doneLatch.countDown()
      if (shouldAutoStartNext) {
        startWorkerIfNeeded()
      }
    }
  }

  private fun playAckChime() {
    runCatching {
      val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
      tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
      Thread {
        try {
          Thread.sleep(220)
        } catch (_: InterruptedException) {
        } finally {
          runCatching { tone.release() }
        }
      }.apply { isDaemon = true }.start()
    }
  }
}
