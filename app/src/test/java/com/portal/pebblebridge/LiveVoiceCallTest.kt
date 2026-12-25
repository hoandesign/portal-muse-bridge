package com.portal.pebblebridge

import com.portal.pebblebridge.call.LiveVoiceCall
import com.portal.pebblebridge.call.VoiceAudioPort
import com.portal.pebblebridge.muse.ApplicationRequest
import com.portal.pebblebridge.muse.ApplicationResponse
import com.portal.pebblebridge.muse.BodyChunk
import com.portal.pebblebridge.muse.CipherState
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.NoiseServiceType
import com.portal.pebblebridge.muse.NoiseTransport
import com.portal.pebblebridge.muse.NoiseTransportFrame
import com.portal.pebblebridge.muse.ProtoWire
import com.portal.pebblebridge.muse.ServiceFrame
import com.portal.pebblebridge.muse.ServiceFramePayload
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveVoiceCallTest {

  private class FakeAudioPort : VoiceAudioPort {
    private val stopped = AtomicBoolean(false)
    val playedChunks = CopyOnWriteArrayList<ByteArray>()
    @Volatile var started = false
    @Volatile var closed = false
    @Volatile var flushed = false

    override fun start() { started = true }
    override fun stopRecording() { stopped.set(true) }
    override fun readFrame(buffer: ByteArray): Int {
      while (!stopped.get()) {
        Thread.sleep(10)
      }
      return -1
    }
    override fun writePcm(pcm: ByteArray) { playedChunks.add(pcm) }
    override fun flushPlayback() { flushed = true }
    override fun close() {
      stopped.set(true)
      closed = true
    }
  }

  private sealed class OutboundFrame {
    data class Req(val service: Int, val streamId: Long, val request: ApplicationRequest) : OutboundFrame()
    data class Chunk(val service: Int, val streamId: Long, val chunk: BodyChunk) : OutboundFrame()
    data class Reset(val service: Int, val streamId: Long, val reason: String) : OutboundFrame()
  }

  private class FakeMuseVoiceServer(
    private val onOutbound: (OutboundFrame) -> Unit,
  ) {
    private val kClientToServer = ByteArray(32) { (it + 1).toByte() }
    private val kServerToClient = ByteArray(32) { (it + 33).toByte() }
    private val serverRecvCipher = CipherState().apply { initializeKey(kClientToServer) }
    private val executor = Executors.newSingleThreadExecutor()
    val frames = CopyOnWriteArrayList<OutboundFrame>()

    val client = MuseLinkClient()
    val ws = object : WebSocket {
      override fun request(): Request = Request.Builder().url("https://hatch.metaaivm.com/v1/noise?app_id=hatch-web").build()
      override fun queueSize(): Long = 0L
      override fun send(text: String): Boolean = true
      override fun send(bytes: ByteString): Boolean {
        val decoded = decodeFrame(bytes.toByteArray())
        frames.add(decoded)
        executor.execute { onOutbound(decoded) }
        return true
      }
      override fun close(code: Int, reason: String?): Boolean = true
      override fun cancel() {}
    }

    init {
      val transport = NoiseTransport(
        CipherState().apply { initializeKey(kClientToServer) },
        CipherState().apply { initializeKey(kServerToClient) },
      )
      client.attachSessionForTesting(ws, transport, controlStreamId = 1L, subscribeStreamId = 2L)
    }

    fun sendResponse(streamId: Long, status: Int, body: String, endBody: Boolean = false) {
      client.handleInboundFrame(
        ServiceFrame(
          streamId,
          ServiceFramePayload.Resp(ApplicationResponse(status = status, body = body.toByteArray(Charsets.UTF_8), endBody = endBody)),
        )
      )
    }

    fun sendChunk(streamId: Long, body: String, endBody: Boolean = false) {
      client.handleInboundFrame(
        ServiceFrame(
          streamId,
          ServiceFramePayload.Chunk(BodyChunk(body.toByteArray(Charsets.UTF_8), endBody = endBody)),
        )
      )
    }

    fun close() {
      executor.shutdownNow()
    }

    private fun decodeFrame(rawFrame: ByteArray): OutboundFrame {
      val plainNoise = serverRecvCipher.decryptWithAd(ByteArray(0), rawFrame)
      val nt = NoiseTransportFrame.decode(plainNoise)
      var service = 0
      var sfBytes = ByteArray(0)
      var off = 0
      while (off < nt.payload.size) {
        val (fNum, wType, nextOff) = ProtoWire.readKey(nt.payload, off)
        when (fNum) {
          1 -> {
            val (v, o) = ProtoWire.readVarint(nt.payload, nextOff)
            service = v.toInt()
            off = o
          }
          2 -> {
            val (b, o) = ProtoWire.readDelimited(nt.payload, nextOff)
            sfBytes = b
            off = o
          }
          else -> off = ProtoWire.skipField(nt.payload, nextOff, wType)
        }
      }
      val sf = ServiceFrame.decode(sfBytes)
      return when (val p = sf.payload) {
        is ServiceFramePayload.Chunk -> OutboundFrame.Chunk(service, sf.streamId, p.chunk)
        is ServiceFramePayload.Reset -> OutboundFrame.Reset(service, sf.streamId, p.reason)
        else -> {
          // ServiceFrame.decode skips Req (field 2), so parse Req explicitly here.
          var streamId = 0L
          var reqBytes = ByteArray(0)
          var sOff = 0
          while (sOff < sfBytes.size) {
            val (fNum, wType, nextOff) = ProtoWire.readKey(sfBytes, sOff)
            when (fNum) {
              1 -> {
                val (v, o) = ProtoWire.readVarint(sfBytes, nextOff)
                streamId = v
                sOff = o
              }
              2 -> {
                val (b, o) = ProtoWire.readDelimited(sfBytes, nextOff)
                reqBytes = b
                sOff = o
              }
              else -> sOff = ProtoWire.skipField(sfBytes, nextOff, wType)
            }
          }
          OutboundFrame.Req(service, streamId, ApplicationRequest.decode(reqBytes))
        }
      }
    }
  }

  @Test
  fun gadgetApiVoiceCallUsesService6StrictAdmissionAndEndsOnGadgetRoute() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val endedLatch = CountDownLatch(1)
    var endedReason = ""
    var callStreamId = -1L
    var callIdFromPath = ""
    val startJson = java.util.concurrent.atomic.AtomicReference<JSONObject?>(null)
    val endReq = java.util.concurrent.atomic.AtomicReference<OutboundFrame.Req?>(null)
    val endBody = java.util.concurrent.atomic.AtomicReference<JSONObject?>(null)

    lateinit var server: FakeMuseVoiceServer
    server = FakeMuseVoiceServer { frame ->
      when (frame) {
        is OutboundFrame.Req -> {
          val route = frame.request.path.substringBefore('?')
          if (route == LiveVoiceCall.GADGET_CALLS_PATH) {
            callStreamId = frame.streamId
            callIdFromPath = frame.request.path.substringAfter("call_id=")
          } else if (route == LiveVoiceCall.GADGET_END_CALL_PATH) {
            endReq.set(frame)
          }
        }
        is OutboundFrame.Chunk -> {
          val text = String(frame.chunk.data, Charsets.UTF_8).trim()
          if (text.isNotEmpty()) {
            val obj = JSONObject(text)
            if (frame.streamId == callStreamId && obj.optString("type") == "hatch.voice.call.start") {
              startJson.set(obj)
              server.sendResponse(
                callStreamId,
                200,
                JSONObject()
                  .put("type", "hatch.voice.session")
                  .put("call_id", obj.getString("call_id"))
                  .put("session_id", "sess-1")
                  .put("thread_id", "main-thread")
                  .toString() + "\n",
              )
            } else if (endReq.get()?.streamId == frame.streamId) {
              endBody.set(obj)
              server.sendResponse(frame.streamId, 200, """{"ok":true,"result":{"ok":true}}""", endBody = true)
            }
          }
        }
        is OutboundFrame.Reset -> Unit
      }
    }

    try {
      val audio = FakeAudioPort()
      val call = LiveVoiceCall(
        linkClient = server.client,
        deviceId = "gadget-123456",
        threadId = "side-thread-should-be-omitted",
        onEnded = { reason ->
          endedReason = reason
          endedLatch.countDown()
        },
        audioPortFactory = { audio },
      )
      val started = call.start(scope)
      assertTrue("Gadget API voice call should succeed: ${started.exceptionOrNull()}", started.isSuccess)
      assertTrue(audio.started)

      val reqFrame = server.frames.filterIsInstance<OutboundFrame.Req>().first()
      assertEquals(NoiseServiceType.GADGET, reqFrame.service)
      assertTrue(reqFrame.request.path.startsWith("${LiveVoiceCall.GADGET_CALLS_PATH}?call_id="))
      assertEquals(call.callId, callIdFromPath)

      val admission = startJson.get()
      assertNotNull(admission)
      assertEquals(
        setOf("type", "call_id", "call_media_type", "proactive_greeting_enabled"),
        admission!!.keys().asSequence().toSet(),
      )

      call.end("user_hangup")
      assertTrue(endedLatch.await(5, TimeUnit.SECONDS))
      assertEquals("user_hangup", endedReason)
      assertTrue(audio.closed)

      val endRequest = endReq.get()
      assertNotNull(endRequest)
      assertEquals(NoiseServiceType.GADGET, endRequest!!.service)
      assertEquals("${LiveVoiceCall.GADGET_END_CALL_PATH}?call_id=${call.callId}", endRequest.request.path)
      val endPayload = endBody.get()
      assertNotNull(endPayload)
      assertFalse("Gadget API end-call must omit thread_id", endPayload!!.has("thread_id"))
    } finally {
      server.close()
      scope.cancel()
    }
  }

  @Test
  fun plain404OnGadgetApiFallsBackOnceToLegacyWithoutGadgetEndCallOrStaleClose() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val endedLatch = CountDownLatch(1)
    var gadgetStreamId = -1L
    var legacyStreamId = -1L
    var endedReason = ""
    val gadgetResetLatch = CountDownLatch(1)
    val legacyEndReq = java.util.concurrent.atomic.AtomicReference<OutboundFrame.Req?>(null)

    lateinit var server: FakeMuseVoiceServer
    server = FakeMuseVoiceServer { frame ->
      when (frame) {
        is OutboundFrame.Req -> {
          when (frame.request.path.substringBefore('?')) {
            LiveVoiceCall.GADGET_CALLS_PATH -> {
              gadgetStreamId = frame.streamId
              server.sendResponse(frame.streamId, 404, """{"ok":false,"error":{"code":"not_found"}}""", endBody = true)
            }
            LiveVoiceCall.LEGACY_REALTIME_PATH -> {
              legacyStreamId = frame.streamId
            }
            LiveVoiceCall.LEGACY_END_CALL_PATH -> {
              legacyEndReq.set(frame)
              server.sendResponse(frame.streamId, 200, """{"ok":true,"result":{"ok":true}}""", endBody = true)
            }
          }
        }
        is OutboundFrame.Chunk -> {
          val text = String(frame.chunk.data, Charsets.UTF_8).trim()
          if (frame.streamId == legacyStreamId && text.isNotEmpty()) {
            val obj = JSONObject(text)
            if (obj.optString("type") == "hatch.voice.call.start") {
              server.sendResponse(
                legacyStreamId,
                200,
                JSONObject()
                  .put("type", "hatch.voice.session")
                  .put("call_id", obj.getString("call_id"))
                  .put("session_id", "legacy-sess")
                  .toString() + "\n",
              )
            }
          }
        }
        is OutboundFrame.Reset -> {
          if (frame.streamId == gadgetStreamId) gadgetResetLatch.countDown()
        }
      }
    }

    try {
      val audio = FakeAudioPort()
      val call = LiveVoiceCall(
        linkClient = server.client,
        deviceId = "gadget-123456",
        onEnded = { reason ->
          endedReason = reason
          endedLatch.countDown()
        },
        audioPortFactory = { audio },
      )
      val res = call.start(scope)
      assertTrue("Legacy fallback should succeed: ${res.exceptionOrNull()}", res.isSuccess)
      assertTrue(gadgetResetLatch.await(3, TimeUnit.SECONDS))

      // Delayed close from discarded Gadget stream must not kill the active legacy call.
      server.sendChunk(gadgetStreamId, "", endBody = true)
      Thread.sleep(100)
      assertEquals("Active call must remain open after stale stream close", 1L, endedLatch.count)

      val reqs = server.frames.filterIsInstance<OutboundFrame.Req>()
      assertFalse(
        "Plain 404 fallback must NOT call /api/gadget/voice/calls/end",
        reqs.any { it.request.path.startsWith(LiveVoiceCall.GADGET_END_CALL_PATH) },
      )
      assertTrue(reqs.any { it.service == NoiseServiceType.DAEMON && it.request.path.startsWith(LiveVoiceCall.LEGACY_REALTIME_PATH) })

      call.end("user_hangup")
      assertTrue(endedLatch.await(5, TimeUnit.SECONDS))
      assertEquals("user_hangup", endedReason)
      val end = legacyEndReq.get()
      assertNotNull(end)
      assertEquals(NoiseServiceType.DAEMON, end!!.service)
      assertEquals(LiveVoiceCall.LEGACY_END_CALL_PATH, end.request.path)
    } finally {
      server.close()
      scope.cancel()
    }
  }

  @Test
  fun voiceGateDeniedFailsFastWithoutLegacyFallback() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var server: FakeMuseVoiceServer
    server = FakeMuseVoiceServer { frame ->
      if (frame is OutboundFrame.Req && frame.request.path.substringBefore('?') == LiveVoiceCall.GADGET_CALLS_PATH) {
        server.sendResponse(
          frame.streamId,
          404,
          """{"ok":false,"error":{"code":"not_found","message":"Not found","reason":"voice_gate_denied"}}""",
          endBody = true,
        )
      } else if (frame is OutboundFrame.Req && frame.request.path.substringBefore('?') == LiveVoiceCall.GADGET_END_CALL_PATH) {
        server.sendResponse(frame.streamId, 200, """{"ok":true,"result":{"ok":true}}""", endBody = true)
      }
    }

    try {
      val call = LiveVoiceCall(
        linkClient = server.client,
        deviceId = "gadget-123456",
        audioPortFactory = { FakeAudioPort() },
      )
      val res = call.start(scope)
      assertTrue(res.isFailure)
      val msg = res.exceptionOrNull()?.message.orEmpty()
      assertTrue("Expected voice_gate_denied explanation, got: $msg", msg.contains("voice_gate_denied"))
      assertFalse(
        "voice_gate_denied must NOT retry legacy /voice/realtime",
        server.frames.filterIsInstance<OutboundFrame.Req>().any {
          it.request.path.startsWith(LiveVoiceCall.LEGACY_REALTIME_PATH)
        },
      )
    } finally {
      server.close()
      scope.cancel()
    }
  }

  @Test
  fun midCallSessionDeadAndInputSuppressedBehaveCleanly() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val endedLatch = CountDownLatch(1)
    val stateHistory = CopyOnWriteArrayList<String>()
    var callStreamId = -1L
    var endedReason = ""

    lateinit var server: FakeMuseVoiceServer
    server = FakeMuseVoiceServer { frame ->
      when (frame) {
        is OutboundFrame.Req -> {
          val route = frame.request.path.substringBefore('?')
          if (route == LiveVoiceCall.GADGET_CALLS_PATH) {
            callStreamId = frame.streamId
          } else if (route == LiveVoiceCall.GADGET_END_CALL_PATH) {
            server.sendResponse(frame.streamId, 200, """{"ok":true,"result":{"ok":true}}""", endBody = true)
          }
        }
        is OutboundFrame.Chunk -> {
          val text = String(frame.chunk.data, Charsets.UTF_8).trim()
          if (frame.streamId == callStreamId && text.isNotEmpty()) {
            val obj = JSONObject(text)
            if (obj.optString("type") == "hatch.voice.call.start") {
              server.sendResponse(
                callStreamId,
                200,
                JSONObject()
                  .put("type", "hatch.voice.session")
                  .put("call_id", obj.getString("call_id"))
                  .put("session_id", "sess-live")
                  .toString() + "\n",
              )
            }
          }
        }
        is OutboundFrame.Reset -> Unit
      }
    }

    try {
      val call = LiveVoiceCall(
        linkClient = server.client,
        deviceId = "gadget-123456",
        onStateChanged = { stateHistory.add(it) },
        onEnded = { reason ->
          endedReason = reason
          endedLatch.countDown()
        },
        audioPortFactory = { FakeAudioPort() },
      )
      val started = call.start(scope)
      assertTrue("Call should become ready: ${started.exceptionOrNull()}", started.isSuccess)

      // Input suppression updates state without killing the call.
      server.sendChunk(callStreamId, """{"type":"hatch.voice.input_suppressed","item_id":"u1"}""" + "\n")
      Thread.sleep(100)
      assertEquals(1L, endedLatch.count)
      assertTrue("Expected suppressed hint in stateHistory: $stateHistory", stateHistory.any { it.contains("Didn't catch that") })

      // Mid-call session_dead terminates call with error prefix (regression test for zombie call bug).
      server.sendChunk(callStreamId, """{"type":"error","error":{"code":"session_dead","message":"sensitive"}}""" + "\n")
      assertTrue("Mid-call session_dead must end the call", endedLatch.await(5, TimeUnit.SECONDS))
      assertTrue("Reason must carry error: prefix, got: $endedReason", endedReason.startsWith("error: "))
      assertTrue(endedReason.contains("session_dead"))
      assertFalse("Raw server message must not leak", endedReason.contains("sensitive"))
    } finally {
      server.close()
      scope.cancel()
    }
  }
}
