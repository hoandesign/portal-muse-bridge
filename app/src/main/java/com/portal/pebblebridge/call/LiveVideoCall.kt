package com.portal.pebblebridge.call

import android.util.Log
import android.view.Surface
import com.portal.pebblebridge.call.rtc.H264SurfaceDecoder
import com.portal.pebblebridge.call.rtc.RtcMediaSession
import com.portal.pebblebridge.call.rtc.ThriftJoin
import com.portal.pebblebridge.muse.MuseLinkClient
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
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
 * Real-time Live Video Call: signaling over Noise (`/voice/calls/media-endpoint`,
 * `/voice/calls/join`, `/voice/end-call`), media over ICE-lite + SRTP + Opus 48 kHz + H.264
 * rendered onto an Android [Surface] (matching upstream `linux/src/musegadget/video_call.py`).
 */
class LiveVideoCall(
  private val linkClient: MuseLinkClient,
  private val deviceId: String,
  private val threadId: String? = null,
  private val halfDuplex: Boolean = true,
  private val onStateChanged: (String) -> Unit = {},
  private val onVideoDimensions: (Int, Int) -> Unit = { _, _ -> },
  private val onEnded: (String) -> Unit = {},
) {
  companion object {
    private const val TAG = "LiveVideoCall"
    const val ECHO_TAIL_MS = 300L
    private const val REPLY_ACTIVITY_RMS = 300.0
    private const val MEDIA_STALL_TIMEOUT_MS = 30_000L
    private const val IDLE_TIMEOUT_MS = 30 * 60_000L
    private const val OVERALL_TIMEOUT_MS = 60 * 60_000L

    /** Builds the video call JOIN payload without a wearable device class (upstream #587). */
    internal fun buildJoinBody(
      payloadB64: String,
      callId: String,
      deviceId: String,
      enableMediaToCosmos: Boolean,
      threadId: String?,
    ): JSONObject = JSONObject().apply {
      put("payload_b64", payloadB64)
      put("call_id", callId)
      put("call_media_type", "video")
      put("device_id", deviceId)
      put("proactive_greeting_enabled", false)
      put("enable_media_to_cosmos", enableMediaToCosmos)
      threadId?.takeIf { it.isNotBlank() }?.let { put("thread_id", it) }
    }
  }

  val callId: String = UUID.randomUUID().toString()
  private val startedAtMs = System.currentTimeMillis()
  private val stopped = AtomicBoolean(false)
  private val cleanedUp = AtomicBoolean(false)
  private val playbackQueue = Channel<ByteArray>(capacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  @Volatile var muted: Boolean = false
  @Volatile private var playbackEndMs = 0L
  @Volatile private var lastActivityMs = System.currentTimeMillis()
  @Volatile private var admissionSent = false

  private var mediaSession: RtcMediaSession? = null
  @Volatile private var audioIo: LiveAudioIo? = null
  private var attachedSurface: Surface? = null
  private var videoDecoder: H264SurfaceDecoder? = null
  private val decoderLock = Any()
  private var micJob: Job? = null
  private val jobs = java.util.Collections.synchronizedList(mutableListOf<Job>())

  fun attachSurface(surface: Surface) {
    synchronized(decoderLock) {
      if (attachedSurface === surface && videoDecoder != null) return
      videoDecoder?.close()
      attachedSurface = surface
      videoDecoder = H264SurfaceDecoder(surface)
    }
    mediaSession?.requestKeyframe()
  }

  fun detachSurface() {
    synchronized(decoderLock) {
      attachedSurface = null
      videoDecoder?.close()
      videoDecoder = null
    }
  }

  suspend fun start(scope: CoroutineScope, initialSurface: Surface? = null): Result<Unit> {
    if (initialSurface != null) attachSurface(initialSurface)
    return try {
      onStateChanged("Fetching media endpoint…")
      val epRes = linkClient.requestJson("GET", "/voice/calls/media-endpoint").getOrThrow()
      if (stopped.get()) throw CancellationException("Call cancelled")
      val endpoint = extractResult(epRes, "media endpoint")
      val host = endpoint.optString("host", "")
      val port = endpoint.optInt("port", -1)
      val vipStr = endpoint.optString("vip_type", "")
      val vipCode = ThriftJoin.ENDPOINT_TYPES[vipStr]
      if (host.isBlank() || port !in 1..65535 || vipCode == null) {
        throw IOException("VM returned invalid media endpoint ($host:$port $vipStr)")
      }

      onStateChanged("Joining video call…")
      val offer = ThriftJoin.buildJoin(
        threadId = threadId?.takeIf { it.isNotBlank() },
        edgeHost = host,
        edgePort = port,
        vipType = vipCode,
        video = true,
      )
      val joinBody = buildJoinBody(
        payloadB64 = Base64.getEncoder().encodeToString(offer.payload),
        callId = callId,
        deviceId = deviceId,
        enableMediaToCosmos = endpoint.optBoolean("enable_media_to_cosmos", false),
        threadId = threadId,
      )
      admissionSent = true
      val joinRes = linkClient.requestJson(
        verb = "POST",
        path = "/voice/calls/join",
        body = joinBody.toString().toByteArray(Charsets.UTF_8),
      ).getOrThrow()
      if (stopped.get()) throw CancellationException("Call cancelled")
      val joined = extractResult(joinRes, "call join")
      val answerB64 = joined.optString("payload_b64", "")
      if (answerB64.isBlank()) throw IOException("VM admitted no media payload for video call")
      val answer = ThriftJoin.parseJoinResponse(Base64.getDecoder().decode(answerB64))

      onStateChanged("Connecting ICE/SRTP…")
      val io = LiveAudioIo(RtcMediaSession.OPUS_SAMPLE_RATE)
      io.start()
      if (stopped.get()) {
        runCatching { io.close() }
        throw CancellationException("Call cancelled during audio init")
      }
      audioIo = io

      val session = RtcMediaSession(
        scope = scope,
        offer = offer,
        answer = answer,
        host = host,
        port = port,
        onAudioPcm48 = { pcm48 ->
          if (!stopped.get()) {
            if (LiveAudioIo.pcmRms(pcm48) > REPLY_ACTIVITY_RMS) {
              val durMs = (pcm48.size.toLong() * 1000L) / (RtcMediaSession.OPUS_SAMPLE_RATE * 2L)
              playbackEndMs = LiveVoiceCall.advancePlaybackEndMs(playbackEndMs, System.currentTimeMillis(), durMs)
              lastActivityMs = System.currentTimeMillis()
            }
            playbackQueue.trySend(pcm48)
          }
        },
        onVideoUnit = { unit, dims ->
          if (!stopped.get()) {
            if (dims != null) onVideoDimensions(dims.first, dims.second)
            synchronized(decoderLock) {
              val dec = videoDecoder
              if (dec != null) {
                dec.writeUnit(unit, dims)
                if (dec.needsKeyframe) mediaSession?.requestKeyframe()
              }
            }
          }
        },
        onLost = {
          if (stopped.compareAndSet(false, true)) {
            scope.launch(Dispatchers.IO) { cleanup("media_lost") }
          }
        },
      )
      mediaSession = session
      val transport = session.connect(timeoutMs = 15_000L)
      if (stopped.get()) throw CancellationException("Call cancelled")
      onStateChanged("Connected ($transport)")
      lastActivityMs = System.currentTimeMillis()

      // Request a second keyframe after 1s so surface gets an immediate picture.
      jobs.add(scope.launch(Dispatchers.IO) {
        delay(1_000L)
        session.requestKeyframe()
      })
      val mJob = scope.launch(Dispatchers.IO) { micLoop(io, session) }
      micJob = mJob
      jobs.add(mJob)
      jobs.add(scope.launch(Dispatchers.IO) { playbackLoop(io) })
      jobs.add(scope.launch(Dispatchers.IO) { watchdogLoop(session) })
      Result.success(Unit)
    } catch (e: CancellationException) {
      cleanup("user_hangup")
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "LiveVideoCall start failed: ${e.javaClass.simpleName}")
      cleanup("start_failed: ${e.message}")
      Result.failure(e)
    }
  }

  private fun extractResult(response: Pair<Int, String>, what: String): JSONObject {
    val (status, body) = response
    if (status !in 200..299) {
      val parsed = CallErrorFormatter.parseError(body)
      val msg = CallErrorFormatter.formatHttpError(what, status, body)
      Log.w(TAG, "$what refused: HTTP $status (reason=${parsed?.reason.orEmpty()}, code=${parsed?.code.orEmpty()})")
      throw IOException(msg)
    }
    val root = runCatching { JSONObject(body) }.getOrNull()
      ?: throw IOException("$what returned invalid JSON")
    if (!root.optBoolean("ok", false)) {
      val parsed = CallErrorFormatter.parseError(body)
      val msg = CallErrorFormatter.formatHttpError(what, status, body)
      Log.w(TAG, "$what rejected (ok=false, reason=${parsed?.reason.orEmpty()}, code=${parsed?.code.orEmpty()})")
      throw IOException(msg)
    }
    return root.optJSONObject("result") ?: throw IOException("$what missing result")
  }

  private fun isMicGated(): Boolean =
    stopped.get() || muted || (halfDuplex && System.currentTimeMillis() < playbackEndMs + ECHO_TAIL_MS)

  private suspend fun playbackLoop(io: LiveAudioIo) {
    for (pcm48 in playbackQueue) {
      if (stopped.get()) break
      io.writePcm(pcm48)
    }
  }

  private fun micLoop(io: LiveAudioIo, session: RtcMediaSession) {
    val frame = ByteArray(RtcMediaSession.OPUS_FRAME_BYTES)
    val silence = ByteArray(RtcMediaSession.OPUS_FRAME_BYTES)
    while (!stopped.get()) {
      val n = io.readFrame(frame)
      if (n <= 0) break
      if (n != frame.size) continue
      if (isMicGated()) {
        session.sendAudioPcm48(silence)
      } else {
        if (LiveAudioIo.pcmRms(frame) >= REPLY_ACTIVITY_RMS) {
          lastActivityMs = System.currentTimeMillis()
        }
        session.sendAudioPcm48(frame)
      }
    }
  }

  private suspend fun watchdogLoop(session: RtcMediaSession) {
    while (!stopped.get()) {
      delay(1_000L)
      val now = System.currentTimeMillis()
      if (now - startedAtMs >= OVERALL_TIMEOUT_MS) {
        end("overall_timeout")
        return
      }
      if (now - session.lastMediaAtMs >= MEDIA_STALL_TIMEOUT_MS) {
        end("media_timeout")
        return
      }
      if (now - lastActivityMs >= IDLE_TIMEOUT_MS) {
        end("idle_timeout")
        return
      }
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
    withTimeoutOrNull(500L) { micJob?.join() }
    micJob = null
    mediaSession?.close()
    mediaSession = null
    detachSurface()
    audioIo?.close()
    audioIo = null

    if (admissionSent) {
      val endedMs = maxOf(System.currentTimeMillis(), startedAtMs + 1L)
      val body = JSONObject().apply {
        put("call_id", callId)
        put("call_started_at", LiveVoiceCall.isoUtc(startedAtMs))
        put("call_ended_at", isoUtc(endedMs))
        threadId?.takeIf { it.isNotBlank() }?.let { put("thread_id", it) }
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
    onEnded(reason)
  }

  private fun isoUtc(epochMs: Long): String = LiveVoiceCall.isoUtc(epochMs)
}
