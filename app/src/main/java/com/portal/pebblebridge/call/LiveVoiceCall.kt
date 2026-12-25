package com.portal.pebblebridge.call

import android.util.Log
import com.portal.pebblebridge.muse.LineBuffer
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.NoiseHeader
import com.portal.pebblebridge.muse.NoiseServiceType
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Real-time 2-way MCU Voice Call over Noise:
 * - Primary (upstream PRs #879/#882): Muse Gadget API `POST /api/gadget/voice/calls?call_id=...`
 *   and `POST /api/gadget/voice/calls/end?call_id=...` on [NoiseServiceType.GADGET] (6), with the
 *   strict 4-field admission JSON (always joins Main Chat).
 * - Fallback for older VMs that return plain HTTP 404 (not `voice_gate_denied`): retries once on
 *   legacy `POST /voice/realtime?call_id=...` and `POST /voice/end-call` on [NoiseServiceType.DAEMON] (0).
 */
class LiveVoiceCall(
  private val linkClient: MuseLinkClient,
  private val deviceId: String,
  private val threadId: String? = null,
  private val halfDuplex: Boolean = true,
  private val onUserTranscriptDelta: (String, String) -> Unit = { _, _ -> },
  private val onUserTranscriptDone: (String, String) -> Unit = { _, _ -> },
  private val onSubtitleDelta: (String, String) -> Unit = { _, _ -> },
  private val onSubtitleDone: (String, String) -> Unit = { _, _ -> },
  private val onStateChanged: (String) -> Unit = {},
  private val onEnded: (String) -> Unit = {},
  private val audioPortFactory: (Int) -> VoiceAudioPort = { LiveAudioIo(it) },
) {
  companion object {
    private const val TAG = "LiveVoiceCall"
    const val GADGET_CALLS_PATH = "/api/gadget/voice/calls"
    const val GADGET_END_CALL_PATH = "/api/gadget/voice/calls/end"
    const val LEGACY_REALTIME_PATH = "/voice/realtime"
    const val LEGACY_END_CALL_PATH = "/voice/end-call"
    const val SAMPLE_RATE = 24_000
    const val FRAME_SAMPLES = 960 // 40 ms
    const val FRAME_BYTES = FRAME_SAMPLES * 2
    const val MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4
    const val SETTLE_MS = 200L
    private const val MAX_WAITING_AUDIO_BYTES = 256 * 1024
    private const val MAX_WAITING_TRANSCRIPTS = 64
    private const val MAX_REFUSED_BODY_BYTES = 4096
    private const val REFUSAL_BODY_WAIT_MS = 400L
    private const val READY_TIMEOUT_MS = 35_000L
    private const val IDLE_TIMEOUT_MS = 30 * 60_000L
    private const val OVERALL_TIMEOUT_MS = 60 * 60_000L

    internal fun isoUtc(epochMs: Long): String {
      val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
      }
      return fmt.format(Date(epochMs))
    }

    /** Accumulates only [durationMs] on the playback tail (never SETTLE_MS cumulatively). */
    internal fun advancePlaybackEndMs(currentEndMs: Long, nowMs: Long, durationMs: Long): Long =
      maxOf(currentEndMs, nowMs) + durationMs

    /**
     * Strict 4-field Gadget API admission record (upstream PRs #879, #882).
     * Never include `device_id`, `thread_id`, `screen`, or `device` — the route rejects extra keys
     * with HTTP 400 `realtime_admission_required`.
     */
    internal fun buildGadgetCallStartMessage(callId: String): JSONObject =
      JSONObject().apply {
        put("type", "hatch.voice.call.start")
        put("call_id", callId)
        put("call_media_type", "audio")
        put("proactive_greeting_enabled", false)
      }

    /** Legacy daemon admission record without a wearable device class (upstream #580, #587). */
    internal fun buildLegacyCallStartMessage(
      callId: String,
      deviceId: String,
      threadId: String? = null,
    ): JSONObject = JSONObject().apply {
      put("type", "hatch.voice.call.start")
      put("call_id", callId)
      put("device_id", deviceId)
      put("call_media_type", "audio")
      put("proactive_greeting_enabled", false)
      threadId?.takeIf { it.isNotBlank() }?.let { put("thread_id", it) }
    }

    /** Builds a legacy call start record without a wearable device class (upstream #580, #587). */
    internal fun buildCallStartMessage(callId: String, deviceId: String, threadId: String?): JSONObject =
      buildLegacyCallStartMessage(callId = callId, deviceId = deviceId, threadId = threadId)

    /** Extracts validated PCM16LE 24 kHz mono bytes from a `/voice/realtime` or Gadget API NDJSON event. */
    fun audioFromEvent(event: JSONObject): ByteArray? {
      val kind = event.optString("type", "")
      val encoded: String? = when (kind) {
        "continuous_audio_video.delta" -> {
          val audio = event.optJSONObject("audio_delta") ?: return null
          val fmt = audio.optJSONObject("format")
          if (fmt != null) {
            val mime = fmt.optString("type", "")
            val rate = fmt.optInt("rate", -1)
            if ((mime.isNotEmpty() && mime != "audio/pcm") || rate != SAMPLE_RATE) {
              throw IllegalArgumentException("unsupported audio format; expected PCM16LE 24 kHz")
            }
          }
          if (audio.optInt("num_channels", 1) != 1) {
            throw IllegalArgumentException("voice audio must be mono")
          }
          if (audio.isNull("audio_frames")) null else audio.optString("audio_frames", "")
        }
        "response.output_audio.delta", "response.audio.delta" -> {
          if (event.isNull("delta")) null else event.optString("delta", "")
        }
        else -> return null
      }
      if (encoded.isNullOrEmpty()) return null
      if (encoded.length > ((MAX_AUDIO_BYTES + 2) / 3) * 4) {
        throw IllegalArgumentException("oversized audio delta")
      }
      val pcm = Base64.getDecoder().decode(encoded)
      if (pcm.size % 2 != 0 || pcm.size > MAX_AUDIO_BYTES) {
        throw IllegalArgumentException("invalid PCM16 audio length")
      }
      return pcm
    }
  }

  private sealed class AttemptResult {
    object Ready : AttemptResult()
    object FallbackToLegacy : AttemptResult()
    data class Failed(val error: IOException) : AttemptResult()
  }

  private class FallbackToLegacyException : IOException("Fallback to legacy /voice/realtime")

  private data class HeldTranscript(val isDone: Boolean, val id: String, val text: String)

  @Volatile var callId: String = UUID.randomUUID().toString()
    private set
  @Volatile private var usedGadgetVoiceApi: Boolean = true
  private val startedAtMs = System.currentTimeMillis()
  private val stopped = AtomicBoolean(false)
  private val cleanedUp = AtomicBoolean(false)
  private val attemptSeq = AtomicLong(0L)
  private val playbackQueue = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  private val gateLock = Any()
  private val lifecycleLock = Any()
  private val playbackLock = Any()
  private val replyGate = VoiceReplyGate()
  private val waitingAudio = ArrayDeque<ByteArray>()
  private var waitingAudioBytes = 0
  private val waitingTranscripts = ArrayDeque<HeldTranscript>()
  @Volatile private var gateEpoch: Long = 0L

  @Volatile var muted: Boolean = false
  @Volatile private var heldByServer: Boolean = false
  @Volatile private var playbackEndMs: Long = 0L
  @Volatile private var lastActivityMs: Long = System.currentTimeMillis()
  @Volatile private var activeResponseId: String? = null
  @Volatile private var admissionSent: Boolean = false
  @Volatile private var activeThreadId: String? = threadId?.takeIf { it.isNotBlank() }

  private var callScope: CoroutineScope? = null
  @Volatile private var stream: MuseLinkClient.NoiseStreamHandle? = null
  @Volatile private var audioIo: VoiceAudioPort? = null
  private var micJob: Job? = null
  private val jobs = java.util.Collections.synchronizedList(mutableListOf<Job>())

  suspend fun start(scope: CoroutineScope): Result<Unit> {
    callScope = scope
    return try {
      onStateChanged("Connecting to Muse voice…")
      when (val first = openAndAwaitReady(scope, useGadgetApi = true, attemptCallId = callId)) {
        is AttemptResult.Ready -> Unit
        is AttemptResult.Failed -> throw first.error
        is AttemptResult.FallbackToLegacy -> {
          if (stopped.get()) throw CancellationException("Call cancelled before fallback")
          resetGateState()
          val fallbackId = UUID.randomUUID().toString()
          onStateChanged("Connecting (legacy voice route)…")
          when (val second = openAndAwaitReady(scope, useGadgetApi = false, attemptCallId = fallbackId)) {
            is AttemptResult.Ready -> Unit
            is AttemptResult.Failed -> throw second.error
            is AttemptResult.FallbackToLegacy -> throw IOException("Legacy voice route unavailable")
          }
        }
      }

      if (stopped.get()) throw CancellationException("Call cancelled before audio init")

      val io = audioPortFactory(SAMPLE_RATE)
      io.start()
      val installed = synchronized(lifecycleLock) {
        if (stopped.get()) {
          false
        } else {
          audioIo = io
          true
        }
      }
      if (!installed) {
        runCatching { io.close() }
        throw CancellationException("Call cancelled during audio init")
      }

      if (!stopped.get()) {
        onStateChanged("Connected")
      }
      lastActivityMs = System.currentTimeMillis()

      synchronized(lifecycleLock) {
        if (stopped.get()) throw CancellationException("Call cancelled after audio init")
        val mJob = scope.launch(Dispatchers.IO) { micLoop(io) }
        micJob = mJob
        jobs.add(mJob)
        jobs.add(scope.launch(Dispatchers.IO) { playbackLoop(io) })
        jobs.add(scope.launch(Dispatchers.IO) { watchdogLoop() })
      }
      Result.success(Unit)
    } catch (e: CancellationException) {
      cleanup("user_hangup")
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "LiveVoiceCall start failed: ${e.javaClass.simpleName}")
      cleanup("start_failed: ${e.message}")
      Result.failure(e)
    }
  }

  private suspend fun openAndAwaitReady(
    scope: CoroutineScope,
    useGadgetApi: Boolean,
    attemptCallId: String,
  ): AttemptResult {
    val attemptId = attemptSeq.incrementAndGet()
    val routePath = if (useGadgetApi) GADGET_CALLS_PATH else LEGACY_REALTIME_PATH
    val service = if (useGadgetApi) NoiseServiceType.GADGET else NoiseServiceType.DAEMON
    val encodedCallId = URLEncoder.encode(attemptCallId, "UTF-8")
    val readyDeferred = CompletableDeferred<Unit>()
    val attemptReadySucceeded = AtomicBoolean(false)
    val fallbackTriggered = AtomicBoolean(false)
    val refusedStatus = AtomicInteger(0)
    val refusedBody = ByteArrayOutputStream()
    val attemptLineBuffer = LineBuffer()

    fun decodeRefusedBody(): String = synchronized(refusedBody) {
      refusedBody.toString(Charsets.UTF_8.name()).trim()
    }

    val handle = linkClient.openBidirectionalStream(
      verb = "POST",
      path = "$routePath?call_id=$encodedCallId",
      extraHeaders = listOf(NoiseHeader("Content-Type", "application/x-ndjson; charset=utf-8")),
      service = service,
      onResponseStatus = { status ->
        if (attemptSeq.get() != attemptId) return@openBidirectionalStream
        if (status !in 200..299 && refusedStatus.compareAndSet(0, status)) {
          scope.launch(Dispatchers.IO) {
            delay(REFUSAL_BODY_WAIT_MS)
            if (attemptSeq.get() != attemptId || readyDeferred.isCompleted) return@launch
            val detail = decodeRefusedBody()
            if (useGadgetApi && status == 404 && !CallErrorFormatter.isVoiceGateDenied(status, detail)) {
              fallbackTriggered.set(true)
              readyDeferred.completeExceptionally(FallbackToLegacyException())
            } else {
              val msg = CallErrorFormatter.formatHttpError(routePath, status, detail)
              Log.w(TAG, "$routePath refused: HTTP $status (gateDenied=${CallErrorFormatter.isVoiceGateDenied(status, detail)})")
              readyDeferred.completeExceptionally(IOException(msg))
            }
          }
        }
      },
      onData = { chunk ->
        if (attemptSeq.get() != attemptId) return@openBidirectionalStream
        val errStatus = refusedStatus.get()
        if (errStatus != 0) {
          synchronized(refusedBody) {
            val remaining = MAX_REFUSED_BODY_BYTES - refusedBody.size()
            if (remaining > 0) {
              refusedBody.write(chunk, 0, minOf(chunk.size, remaining))
            }
          }
        } else {
          handleIncomingBytes(
            attemptId = attemptId,
            attemptCallId = attemptCallId,
            attemptLineBuffer = attemptLineBuffer,
            readyDeferred = readyDeferred,
            attemptReadySucceeded = attemptReadySucceeded,
            chunk = chunk,
          )
        }
      },
      onClosed = { reason ->
        if (attemptSeq.get() != attemptId) return@openBidirectionalStream
        val errStatus = refusedStatus.get()
        if (!readyDeferred.isCompleted) {
          val detail = decodeRefusedBody()
          if (useGadgetApi && errStatus == 404 && !CallErrorFormatter.isVoiceGateDenied(errStatus, detail)) {
            fallbackTriggered.set(true)
            readyDeferred.completeExceptionally(FallbackToLegacyException())
            return@openBidirectionalStream
          }
          val msg = if (errStatus != 0) {
            CallErrorFormatter.formatHttpError(routePath, errStatus, detail)
          } else {
            reason ?: "Voice stream closed before readiness"
          }
          Log.w(TAG, "$routePath closed before ready (status=$errStatus)")
          readyDeferred.completeExceptionally(IOException(msg))
          return@openBidirectionalStream
        }
        if (attemptReadySucceeded.get() && !fallbackTriggered.get() && stopped.compareAndSet(false, true)) {
          scope.launch(Dispatchers.IO) { cleanup(reason ?: "remote_end") }
        }
      },
    ).getOrElse { exc ->
      return AttemptResult.Failed(if (exc is IOException) exc else IOException(exc.message ?: "Failed to open voice stream", exc))
    }

    stream = handle
    usedGadgetVoiceApi = useGadgetApi
    callId = attemptCallId
    if (stopped.get()) {
      attemptSeq.incrementAndGet()
      runCatching { handle.reset("cancelled") }
      stream = null
      throw CancellationException("Call cancelled before start")
    }

    if (!readyDeferred.isCompleted && refusedStatus.get() == 0) {
      val startMsg = if (useGadgetApi) {
        buildGadgetCallStartMessage(attemptCallId)
      } else {
        buildLegacyCallStartMessage(attemptCallId, deviceId, activeThreadId)
      }
      if (!sendEvent(startMsg)) {
        if (refusedStatus.get() == 0) {
          return AttemptResult.Failed(IOException("Failed to send hatch.voice.call.start"))
        }
      } else {
        admissionSent = true
        sendEvent(JSONObject().put("type", "hatch.voice.capability.offer").put("end_call_stop", 1))
      }
    }

    return try {
      val readyOk = withTimeoutOrNull(READY_TIMEOUT_MS) {
        readyDeferred.await()
        true
      }
      if (readyOk != true) {
        if (refusedStatus.get() != 0) admissionSent = false
        AttemptResult.Failed(IOException("Voice call readiness timed out"))
      } else {
        AttemptResult.Ready
      }
    } catch (e: CancellationException) {
      attemptSeq.incrementAndGet()
      stream = null
      if (refusedStatus.get() != 0) admissionSent = false
      runCatching { handle.reset("cancelled") }
      throw e
    } catch (_: FallbackToLegacyException) {
      // Bump attemptSeq before resetting so any delayed onClosed from this stream is ignored.
      attemptSeq.incrementAndGet()
      stream = null
      admissionSent = false
      runCatching { handle.reset("fallback_legacy") }
      Log.i(TAG, "$GADGET_CALLS_PATH returned plain HTTP 404; falling back to $LEGACY_REALTIME_PATH")
      AttemptResult.FallbackToLegacy
    } catch (e: IOException) {
      if (refusedStatus.get() != 0) admissionSent = false
      AttemptResult.Failed(e)
    } catch (e: Exception) {
      if (refusedStatus.get() != 0) admissionSent = false
      AttemptResult.Failed(IOException(e.message ?: "Voice call failed", e))
    }
  }

  private fun resetGateState() {
    synchronized(gateLock) {
      gateEpoch++
      replyGate.reset()
      waitingAudio.clear()
      waitingAudioBytes = 0
      waitingTranscripts.clear()
      activeResponseId = null
    }
    synchronized(playbackLock) {
      while (playbackQueue.tryReceive().isSuccess) { /* drain stale queued audio */ }
      playbackEndMs = 0L
    }
  }

  private fun sendEvent(event: JSONObject): Boolean {
    val handle = stream ?: return false
    val line = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
    return handle.sendBody(line, endBody = false)
  }

  private fun isMicGated(): Boolean =
    stopped.get() || muted || heldByServer ||
      (halfDuplex && System.currentTimeMillis() < playbackEndMs + SETTLE_MS)

  private fun handleIncomingBytes(
    attemptId: Long,
    attemptCallId: String,
    attemptLineBuffer: LineBuffer,
    readyDeferred: CompletableDeferred<Unit>,
    attemptReadySucceeded: AtomicBoolean,
    chunk: ByteArray,
  ) {
    if (stopped.get() || attemptSeq.get() != attemptId) return
    val lines = try {
      attemptLineBuffer.feed(chunk)
    } catch (e: Exception) {
      Log.w(TAG, "Bad voice NDJSON stream: ${e.javaClass.simpleName}")
      return
    }
    for (line in lines) {
      if (stopped.get() || attemptSeq.get() != attemptId) return
      val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
      val kind = event.optString("type", "")
      var notifyState: String? = null
      var shouldFlushPlaying = false
      val toPlay = ArrayList<ByteArray>()
      val toEmitTranscripts = ArrayList<HeldTranscript>()

      when (kind) {
        "hatch.voice.session" -> {
          val sid = if (event.isNull("session_id")) "" else event.optString("session_id", "")
          if (event.optString("call_id") == attemptCallId && sid.isNotBlank()) {
            val tid = if (event.isNull("thread_id")) "" else event.optString("thread_id", "")
            if (tid.isNotBlank()) activeThreadId = tid
            lastActivityMs = System.currentTimeMillis()
            attemptReadySucceeded.set(true)
            readyDeferred.complete(Unit)
          }
        }
        "hatch.voice.switch_input_hold" -> {
          heldByServer = event.optBoolean("held", false)
        }
        "input_audio_buffer.speech_started" -> {
          lastActivityMs = System.currentTimeMillis()
        }
        "response.created" -> {
          lastActivityMs = System.currentTimeMillis()
          val resp = event.optJSONObject("response")
          val newId = resp?.takeIf { !it.isNull("id") }?.optString("id")?.takeIf { it.isNotBlank() }
          if (newId != null) {
            activeResponseId = newId
          }
        }
        "conversation.item.added", "conversation.item.created", "conversation.item.done" -> {
          val item = event.optJSONObject("item")
          if (item?.optString("type") == "session_control" &&
            item.optString("name", "").trim().equals("stop", ignoreCase = true)
          ) {
            Log.i(TAG, "Muse requested session_control stop; draining goodbye audio")
            if (stopped.compareAndSet(false, true)) {
              callScope?.launch(Dispatchers.IO) {
                val deadline = System.currentTimeMillis() + 4_000L
                while (System.currentTimeMillis() < minOf(playbackEndMs + 300L, deadline)) {
                  delay(100L)
                }
                cleanup("remote_stop")
              }
            }
          } else if (item?.optString("role") == "user") {
            val itemId = item.optString("id").takeIf { it.isNotBlank() } ?: "user-${System.currentTimeMillis()}"
            val content = item.optJSONArray("content")
            if (content != null) {
              val sb = StringBuilder()
              for (i in 0 until content.length()) {
                val part = content.optJSONObject(i) ?: continue
                val text = when {
                  !part.isNull("transcript") -> part.optString("transcript", "")
                  !part.isNull("text") -> part.optString("text", "")
                  else -> ""
                }
                if (text.isNotBlank()) {
                  if (sb.isNotEmpty()) sb.append(' ')
                  sb.append(text.trim())
                }
              }
              if (sb.isNotEmpty()) {
                lastActivityMs = System.currentTimeMillis()
                onUserTranscriptDone(itemId, sb.toString())
              }
            }
          }
        }
        "conversation.item.input_audio_transcription.delta" -> {
          val delta = if (event.isNull("delta")) "" else event.optString("delta", "")
          val itemId = event.optString("item_id").takeIf { it.isNotBlank() } ?: "user-live"
          if (delta.isNotEmpty()) {
            lastActivityMs = System.currentTimeMillis()
            onUserTranscriptDelta(itemId, delta)
          }
        }
        "conversation.item.input_audio_transcription.completed" -> {
          val transcript = if (event.isNull("transcript")) "" else event.optString("transcript", "").trim()
          val itemId = event.optString("item_id").takeIf { it.isNotBlank() } ?: "user-${System.currentTimeMillis()}"
          if (transcript.isNotEmpty()) {
            lastActivityMs = System.currentTimeMillis()
            onUserTranscriptDone(itemId, transcript)
          }
        }
        "hatch.voice.turn_started" -> {
          val userText = listOf("transcript", "user_text", "text")
            .firstOrNull { !event.isNull(it) && event.optString(it).isNotBlank() }
            ?.let { event.optString(it).trim() }
          if (!userText.isNullOrEmpty()) {
            val tid = event.optString("turn_id")
              .ifBlank { event.optString("item_id").ifBlank { "user-${System.currentTimeMillis()}" } }
            onUserTranscriptDone(tid, userText)
          }
        }
        "hatch.voice.input_suppressed" -> {
          if (readyDeferred.isCompleted && !stopped.get()) {
            notifyState = "Didn't catch that — speak again"
          }
        }
        "error" -> {
          val errObj = event.optJSONObject("error")
          val code = CallErrorFormatter.cleanToken(errObj, "code")
          val type = CallErrorFormatter.cleanToken(errObj, "type")
          val reason = CallErrorFormatter.cleanToken(errObj, "reason")
          val isTerminal = !readyDeferred.isCompleted ||
            code == "session_dead" ||
            code == "backend_unavailable" ||
            type == "backend_unavailable" ||
            reason == "voice_gate_denied"
          if (isTerminal) {
            val msg = CallErrorFormatter.formatStreamError(code, type, reason)
            Log.w(TAG, "Terminal voice stream error (code=$code type=$type reason=$reason)")
            if (!readyDeferred.isCompleted) {
              readyDeferred.completeExceptionally(IOException(msg))
            } else if (stopped.compareAndSet(false, true)) {
              callScope?.launch(Dispatchers.IO) { cleanup("error: $msg") }
            }
            return
          } else {
            // Never log raw server error.message (may contain user data or credentials).
            Log.w(TAG, "Voice advisory error (code=$code type=$type); session remains open")
          }
        }
        else -> {
          if (kind.isNotBlank() && kind != "continuous_audio_video.delta" &&
            kind != "response.output_audio.delta" && kind != "response.audio.delta" &&
            kind != "response.done" && kind != "response.completed" &&
            kind != "response.output_audio_transcript.delta" && kind != "response.audio_transcript.delta" &&
            kind != "response.output_audio_transcript.done" && kind != "response.audio_transcript.done"
          ) {
            Log.d(TAG, "Voice event: ${CallErrorFormatter.sanitizeToken(kind)}")
          }
        }
      }

      // Feed VoiceReplyGate and collect flush / unheld actions without holding gateLock across callbacks.
      var epochBefore = 0L
      try {
        synchronized(gateLock) {
          if (stopped.get() || attemptSeq.get() != attemptId) return
          val wasHolding = replyGate.holding
          epochBefore = gateEpoch
          replyGate.event(event)
          val eventFlush = replyGate.takeFlush()
          if (eventFlush.flushPlaying) shouldFlushPlaying = true
          if (eventFlush.flushWaiting) clearWaitingBuffersLocked()

          when (kind) {
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
              val delta = if (event.isNull("delta")) "" else event.optString("delta", "")
              val rid = event.takeIf { !it.isNull("response_id") }?.optString("response_id")?.takeIf { it.isNotBlank() }
                ?: replyGate.openResponse ?: activeResponseId ?: "muse"
              if (delta.isNotEmpty()) {
                when (replyGate.words()) {
                  VoiceReplyGate.Verdict.PLAY -> toEmitTranscripts.add(HeldTranscript(false, rid, delta))
                  VoiceReplyGate.Verdict.HOLD -> enqueueWaitingTranscriptLocked(HeldTranscript(false, rid, delta))
                  VoiceReplyGate.Verdict.DROP -> Unit
                }
              }
            }
            "response.output_audio_transcript.done", "response.audio_transcript.done" -> {
              val transcript = if (event.isNull("transcript")) "" else event.optString("transcript", "")
              val rid = event.takeIf { !it.isNull("response_id") }?.optString("response_id")?.takeIf { it.isNotBlank() }
                ?: replyGate.openResponse ?: activeResponseId ?: "muse"
              if (transcript.isNotEmpty()) {
                when (replyGate.words()) {
                  VoiceReplyGate.Verdict.PLAY -> toEmitTranscripts.add(HeldTranscript(true, rid, transcript))
                  VoiceReplyGate.Verdict.HOLD -> enqueueWaitingTranscriptLocked(HeldTranscript(true, rid, transcript))
                  VoiceReplyGate.Verdict.DROP -> Unit
                }
              }
            }
          }

          if (wasHolding && replyGate.isConfirmed) {
            while (waitingAudio.isNotEmpty()) {
              toPlay.add(waitingAudio.removeFirst())
            }
            waitingAudioBytes = 0
            while (waitingTranscripts.isNotEmpty()) {
              toEmitTranscripts.add(waitingTranscripts.removeFirst())
            }
          }

          val pcm = runCatching { audioFromEvent(event) }.getOrNull()
          if (pcm != null && pcm.isNotEmpty() && !stopped.get()) {
            val verdict = replyGate.audio(event)
            val audioFlush = replyGate.takeFlush()
            if (audioFlush.flushPlaying) shouldFlushPlaying = true
            if (audioFlush.flushWaiting) clearWaitingBuffersLocked()
            when (verdict) {
              VoiceReplyGate.Verdict.PLAY -> toPlay.add(pcm)
              VoiceReplyGate.Verdict.HOLD -> enqueueWaitingAudioLocked(pcm)
              VoiceReplyGate.Verdict.DROP -> Unit
            }
          }
        }
      } catch (e: IllegalStateException) {
        val msg = "Voice session exceeded identity limit"
        Log.w(TAG, "VoiceReplyGate rejected event: ${e.message}")
        if (!readyDeferred.isCompleted) {
          readyDeferred.completeExceptionally(IOException(msg, e))
        } else if (stopped.compareAndSet(false, true)) {
          callScope?.launch(Dispatchers.IO) { cleanup("error: $msg") }
        }
        return
      }

      if (shouldFlushPlaying) {
        flushPlayingAudio()
      }
      if (stopped.get() || attemptSeq.get() != attemptId || gateEpoch != epochBefore) continue
      if (notifyState != null) {
        onStateChanged(notifyState)
      }
      for (t in toEmitTranscripts) {
        if (stopped.get() || attemptSeq.get() != attemptId || gateEpoch != epochBefore) break
        if (t.isDone) onSubtitleDone(t.id, t.text) else onSubtitleDelta(t.id, t.text)
      }
      if (toPlay.isNotEmpty()) {
        synchronized(playbackLock) {
          for (pcm in toPlay) {
            if (stopped.get() || attemptSeq.get() != attemptId || gateEpoch != epochBefore) break
            val durationMs = (pcm.size.toLong() * 1000L) / (SAMPLE_RATE * 2L)
            if (LiveAudioIo.pcmRms(pcm) > 50.0) {
              playbackEndMs = advancePlaybackEndMs(playbackEndMs, System.currentTimeMillis(), durationMs)
              lastActivityMs = System.currentTimeMillis()
            }
            playbackQueue.trySend(pcm)
          }
        }
      }
    }
  }

  private fun clearWaitingBuffersLocked() {
    waitingAudio.clear()
    waitingAudioBytes = 0
    waitingTranscripts.clear()
  }

  private fun enqueueWaitingAudioLocked(pcm: ByteArray) {
    if (pcm.size > MAX_WAITING_AUDIO_BYTES) return
    while (waitingAudio.isNotEmpty() && waitingAudioBytes + pcm.size > MAX_WAITING_AUDIO_BYTES) {
      val dropped = waitingAudio.removeFirst()
      waitingAudioBytes -= dropped.size
    }
    waitingAudio.addLast(pcm)
    waitingAudioBytes += pcm.size
  }

  private fun enqueueWaitingTranscriptLocked(item: HeldTranscript) {
    if (waitingTranscripts.size >= MAX_WAITING_TRANSCRIPTS) {
      waitingTranscripts.removeFirst()
    }
    waitingTranscripts.addLast(item)
  }

  private fun flushPlayingAudio() {
    synchronized(playbackLock) {
      playbackEndMs = 0L
      while (playbackQueue.tryReceive().isSuccess) { /* drain queued audio */ }
      audioIo?.flushPlayback()
    }
  }

  private suspend fun playbackLoop(io: VoiceAudioPort) {
    for (pcm in playbackQueue) {
      if (stopped.get()) break
      io.writePcm(pcm)
    }
  }

  private fun micLoop(io: VoiceAudioPort) {
    val frame = ByteArray(FRAME_BYTES)
    val silence = ByteArray(FRAME_BYTES)
    while (!stopped.get()) {
      val n = io.readFrame(frame)
      if (n <= 0) break
      if (isMicGated()) {
        if (muted && !heldByServer && System.currentTimeMillis() >= playbackEndMs + SETTLE_MS) {
          sendAudioFrame(silence)
        }
        continue
      }
      val slice = if (n == frame.size) frame else frame.copyOfRange(0, n)
      if (LiveAudioIo.pcmRms(slice) >= 300.0) {
        lastActivityMs = System.currentTimeMillis()
      }
      sendAudioFrame(slice)
    }
  }

  private fun sendAudioFrame(pcm: ByteArray) {
    val b64 = Base64.getEncoder().encodeToString(pcm)
    val ev = JSONObject().apply {
      put("type", "input_audio_buffer.append")
      put("audio", b64)
      put("send_timestamp_ms", System.currentTimeMillis())
    }
    sendEvent(ev)
  }

  private suspend fun watchdogLoop() {
    while (!stopped.get()) {
      delay(1_000L)
      val now = System.currentTimeMillis()
      if (now - startedAtMs >= OVERALL_TIMEOUT_MS) {
        end("overall_timeout")
        return
      }
      if (now - lastActivityMs >= IDLE_TIMEOUT_MS) {
        end("idle_timeout")
        return
      }
    }
  }

  /** Interrupts Muse's current spoken reply, fences trailing deltas, and flushes the speaker. */
  fun bargeIn() {
    val rid: String?
    synchronized(gateLock) {
      rid = replyGate.openResponse ?: activeResponseId
      activeResponseId = null
      gateEpoch++
      replyGate.interrupt()
      clearWaitingBuffersLocked()
      replyGate.takeFlush()
    }
    flushPlayingAudio()
    if (!rid.isNullOrBlank() && !stopped.get()) {
      sendEvent(JSONObject().put("type", "response.cancel").put("response_id", rid))
    }
  }

  suspend fun end(reason: String = "user_hangup") {
    stopped.set(true)
    cleanup(reason)
  }

  private suspend fun cleanup(reason: String) = withContext(NonCancellable) {
    stopped.set(true)
    if (!cleanedUp.compareAndSet(false, true)) return@withContext
    attemptSeq.incrementAndGet()

    synchronized(gateLock) {
      gateEpoch++
      clearWaitingBuffersLocked()
    }
    playbackQueue.close()
    val ioToClose: VoiceAudioPort?
    val jobToJoin: Job?
    synchronized(lifecycleLock) {
      ioToClose = audioIo
      audioIo = null
      jobToJoin = micJob
      micJob = null
      synchronized(jobs) {
        jobs.forEach { it.cancel() }
        jobs.clear()
      }
    }
    ioToClose?.stopRecording()
    // Wait briefly for micLoop to exit AudioRecord.read() before releasing native resources (API 28).
    withTimeoutOrNull(500L) { jobToJoin?.join() }
    ioToClose?.close()

    if (admissionSent) {
      val endedMs = maxOf(System.currentTimeMillis(), startedAtMs + 1L)
      val body = JSONObject().apply {
        put("call_id", callId)
        put("call_started_at", isoUtc(startedAtMs))
        put("call_ended_at", isoUtc(endedMs))
        if (!usedGadgetVoiceApi) {
          activeThreadId?.let { put("thread_id", it) }
        }
      }
      val endPath = if (usedGadgetVoiceApi) {
        "$GADGET_END_CALL_PATH?call_id=${URLEncoder.encode(callId, "UTF-8")}"
      } else {
        LEGACY_END_CALL_PATH
      }
      val endService = if (usedGadgetVoiceApi) NoiseServiceType.GADGET else NoiseServiceType.DAEMON
      runCatching {
        linkClient.requestJson(
          verb = "POST",
          path = endPath,
          body = body.toString().toByteArray(Charsets.UTF_8),
          service = endService,
          timeoutMs = 8_000L,
        )
      }
    }

    val wireReason = when {
      reason.startsWith("start_failed:") -> "start_failed"
      reason.startsWith("error:") -> "error"
      else -> CallErrorFormatter.sanitizeToken(reason, 64).ifBlank { "closed" }
    }
    stream?.let { handle ->
      runCatching { handle.sendBody(ByteArray(0), endBody = true) }
      runCatching { handle.reset(wireReason) }
    }
    stream = null
    onEnded(reason)
  }
}
