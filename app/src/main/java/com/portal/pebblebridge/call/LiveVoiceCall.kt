package com.portal.pebblebridge.call

import android.util.Log
import com.portal.pebblebridge.muse.LineBuffer
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.NoiseHeader
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
 * Real-time 2-way MCU Voice Call over Noise (`/voice/realtime` NDJSON + `/voice/end-call`),
 * matching upstream `linux/src/musegadget/voice_call.py`.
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
) {
  companion object {
    private const val TAG = "LiveVoiceCall"
    const val SAMPLE_RATE = 24_000
    const val FRAME_SAMPLES = 960 // 40 ms
    const val FRAME_BYTES = FRAME_SAMPLES * 2
    const val MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4
    const val SETTLE_MS = 200L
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

    /** Builds the voice call start record without a wearable device class (upstream #580, #587). */
    internal fun buildCallStartMessage(callId: String, deviceId: String, threadId: String?): JSONObject =
      JSONObject().apply {
        put("type", "hatch.voice.call.start")
        put("call_id", callId)
        put("device_id", deviceId)
        put("call_media_type", "audio")
        put("proactive_greeting_enabled", false)
        threadId?.takeIf { it.isNotBlank() }?.let { put("thread_id", it) }
      }

    /** Extracts validated PCM16LE 24 kHz mono bytes from a `/voice/realtime` NDJSON event. */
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

  val callId: String = UUID.randomUUID().toString()
  private val startedAtMs = System.currentTimeMillis()
  private val ready = CompletableDeferred<Unit>()
  private val stopped = AtomicBoolean(false)
  private val cleanedUp = AtomicBoolean(false)
  private val lineBuffer = LineBuffer()
  private val playbackQueue = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  @Volatile var muted: Boolean = false
  @Volatile private var heldByServer: Boolean = false
  @Volatile private var playbackEndMs: Long = 0L
  @Volatile private var lastActivityMs: Long = System.currentTimeMillis()
  @Volatile private var activeResponseId: String? = null
  @Volatile private var fencedResponseId: String? = null
  @Volatile private var admissionSent: Boolean = false
  @Volatile private var activeThreadId: String? = threadId?.takeIf { it.isNotBlank() }

  private var callScope: CoroutineScope? = null
  private var stream: MuseLinkClient.NoiseStreamHandle? = null
  private var audioIo: LiveAudioIo? = null
  private var micJob: Job? = null
  private val jobs = java.util.Collections.synchronizedList(mutableListOf<Job>())

  suspend fun start(scope: CoroutineScope): Result<Unit> {
    callScope = scope
    return try {
      onStateChanged("Connecting to Muse voice…")
      val encodedCallId = URLEncoder.encode(callId, "UTF-8")
      val refusedStatus = java.util.concurrent.atomic.AtomicInteger(0)
      val refusedBody = StringBuilder()
      val handle = linkClient.openBidirectionalStream(
        verb = "POST",
        path = "/voice/realtime?call_id=$encodedCallId",
        extraHeaders = listOf(NoiseHeader("Content-Type", "application/x-ndjson; charset=utf-8")),
        onResponseStatus = { status ->
          if (status !in 200..299 && refusedStatus.compareAndSet(0, status)) {
            scope.launch(Dispatchers.IO) {
              delay(400L)
              if (!ready.isCompleted) {
                val detail = synchronized(refusedBody) { refusedBody.toString().trim() }
                val msg = "/voice/realtime refused: HTTP $status" + if (detail.isNotEmpty()) ": $detail" else ""
                Log.w(TAG, msg)
                ready.completeExceptionally(IOException(msg))
              }
            }
          }
        },
        onData = { chunk ->
          val errStatus = refusedStatus.get()
          if (errStatus != 0) {
            synchronized(refusedBody) {
              if (refusedBody.length < 240) {
                refusedBody.append(String(chunk, Charsets.UTF_8).take(240 - refusedBody.length))
              }
            }
          } else {
            handleIncomingBytes(chunk)
          }
        },
        onClosed = { reason ->
          val errStatus = refusedStatus.get()
          if (!ready.isCompleted) {
            val detail = synchronized(refusedBody) { refusedBody.toString().trim() }
            val msg = if (errStatus != 0) {
              "/voice/realtime refused: HTTP $errStatus" + if (detail.isNotEmpty()) ": $detail" else ""
            } else {
              reason ?: "Voice stream closed before readiness"
            }
            Log.w(TAG, msg)
            ready.completeExceptionally(IOException(msg))
          }
          if (stopped.compareAndSet(false, true)) {
            scope.launch(Dispatchers.IO) { cleanup(reason ?: "remote_end") }
          }
        },
      ).getOrThrow()
      stream = handle
      if (stopped.get()) throw CancellationException("Call cancelled before start")

      val startMsg = buildCallStartMessage(callId, deviceId, activeThreadId)
      admissionSent = true
      if (!sendEvent(startMsg)) {
        throw IOException("Failed to send hatch.voice.call.start")
      }
      sendEvent(JSONObject().put("type", "hatch.voice.capability.offer").put("end_call_stop", 1))

      val readyOk = withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await(); true }
      if (readyOk != true) {
        throw IOException("Voice call readiness timed out")
      }
      if (stopped.get()) throw CancellationException("Call cancelled before audio init")

      val io = LiveAudioIo(SAMPLE_RATE)
      io.start()
      audioIo = io

      onStateChanged("Connected")
      lastActivityMs = System.currentTimeMillis()

      val mJob = scope.launch(Dispatchers.IO) { micLoop(io) }
      micJob = mJob
      jobs.add(mJob)
      jobs.add(scope.launch(Dispatchers.IO) { playbackLoop(io) })
      jobs.add(scope.launch(Dispatchers.IO) { watchdogLoop() })
      Result.success(Unit)
    } catch (e: CancellationException) {
      cleanup("user_hangup")
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "LiveVoiceCall start failed", e)
      cleanup("start_failed: ${e.message}")
      Result.failure(e)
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

  private fun handleIncomingBytes(chunk: ByteArray) {
    if (stopped.get()) return
    val lines = try {
      lineBuffer.feed(chunk)
    } catch (e: Exception) {
      Log.w(TAG, "Bad voice NDJSON stream", e)
      return
    }
    for (line in lines) {
      val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
      val kind = event.optString("type", "")
      when (kind) {
        "hatch.voice.session" -> {
          val sid = event.optString("session_id", "")
          if (event.optString("call_id") == callId && sid.isNotBlank()) {
            val tid = event.optString("thread_id", "")
            if (tid.isNotBlank()) activeThreadId = tid
            lastActivityMs = System.currentTimeMillis()
            ready.complete(Unit)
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
          val newId = resp?.optString("id")?.takeIf { it.isNotBlank() }
          if (newId != null) {
            activeResponseId = newId
            if (fencedResponseId != newId) fencedResponseId = null
          }
        }
        "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
          val delta = if (event.isNull("delta")) "" else event.optString("delta", "")
          val rid = event.optString("response_id").takeIf { it.isNotBlank() } ?: activeResponseId ?: "muse"
          if (delta.isNotEmpty() && (fencedResponseId == null || fencedResponseId != rid)) {
            onSubtitleDelta(rid, delta)
          }
        }
        "response.output_audio_transcript.done", "response.audio_transcript.done" -> {
          val transcript = if (event.isNull("transcript")) "" else event.optString("transcript", "")
          val rid = event.optString("response_id").takeIf { it.isNotBlank() } ?: activeResponseId ?: "muse"
          if (transcript.isNotEmpty() && (fencedResponseId == null || fencedResponseId != rid)) {
            onSubtitleDone(rid, transcript)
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
        "hatch.voice.turn_started" -> {
          val userText = listOf("transcript", "user_text", "text")
            .firstOrNull { !event.isNull(it) && event.optString(it).isNotBlank() }
            ?.let { event.optString(it).trim() }
          if (!userText.isNullOrEmpty()) {
            val tid = event.optString("turn_id").ifBlank { event.optString("item_id").ifBlank { "user-${System.currentTimeMillis()}" } }
            onUserTranscriptDone(tid, userText)
          }
        }
        "error" -> {
          val err = event.optJSONObject("error")
          if (err?.optString("code") == "session_dead" || !ready.isCompleted) {
            ready.completeExceptionally(IOException("Voice session failed"))
          }
        }
        else -> {
          if (kind.isNotBlank() && kind != "continuous_audio_video.delta" &&
            kind != "response.output_audio.delta" && kind != "response.audio.delta" &&
            kind != "response.done" && kind != "response.completed"
          ) {
            Log.d(TAG, "Voice event: $kind")
          }
        }
      }

      val pcm = runCatching { audioFromEvent(event) }.getOrNull()
      if (pcm != null && pcm.isNotEmpty() && !stopped.get()) {
        if (fencedResponseId != null && fencedResponseId == activeResponseId) continue
        val durationMs = (pcm.size.toLong() * 1000L) / (SAMPLE_RATE * 2L)
        if (LiveAudioIo.pcmRms(pcm) > 50.0) {
          playbackEndMs = advancePlaybackEndMs(playbackEndMs, System.currentTimeMillis(), durationMs)
          lastActivityMs = System.currentTimeMillis()
        }
        playbackQueue.trySend(pcm)
      }
    }
  }

  private suspend fun playbackLoop(io: LiveAudioIo) {
    for (pcm in playbackQueue) {
      if (stopped.get()) break
      io.writePcm(pcm)
    }
  }

  private fun micLoop(io: LiveAudioIo) {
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
    fencedResponseId = activeResponseId
    playbackEndMs = 0L
    while (playbackQueue.tryReceive().isSuccess) { /* drain queued audio */ }
    audioIo?.flushPlayback()
    val rid = activeResponseId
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

    playbackQueue.close()
    audioIo?.stopRecording()
    synchronized(jobs) {
      jobs.forEach { it.cancel() }
      jobs.clear()
    }
    // Wait briefly for micLoop to exit AudioRecord.read() before releasing native resources (API 28).
    withTimeoutOrNull(500L) { micJob?.join() }
    micJob = null
    audioIo?.close()
    audioIo = null

    if (admissionSent) {
      val endedMs = maxOf(System.currentTimeMillis(), startedAtMs + 1L)
      val body = JSONObject().apply {
        put("call_id", callId)
        put("call_started_at", isoUtc(startedAtMs))
        put("call_ended_at", isoUtc(endedMs))
        activeThreadId?.let { put("thread_id", it) }
      }
      runCatching {
        linkClient.requestJson(
          verb = "POST",
          path = "/voice/end-call",
          body = body.toString().toByteArray(Charsets.UTF_8),
          timeoutMs = 8_000L,
        )
      }
    }

    stream?.let { handle ->
      runCatching { handle.sendBody(ByteArray(0), endBody = true) }
      runCatching { handle.reset(reason) }
    }
    stream = null
    onEnded(reason)
  }
}
