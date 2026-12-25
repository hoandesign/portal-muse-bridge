package com.portal.pebblebridge

import android.content.Context
import com.portal.pebblebridge.apps.MiniAppManager
import com.portal.pebblebridge.apps.MiniAppStore
import com.portal.pebblebridge.ble.MuseBleManager
import com.portal.pebblebridge.ble.PairingState
import com.portal.pebblebridge.home.History
import com.portal.pebblebridge.home.HistoryEntry
import com.portal.pebblebridge.home.Playback
import com.portal.pebblebridge.home.Timers
import com.portal.pebblebridge.model.BridgeConfig
import com.portal.pebblebridge.model.NoteStatus
import com.portal.pebblebridge.model.VoiceNote
import com.portal.pebblebridge.muse.ApplicationRequest
import com.portal.pebblebridge.muse.ApplicationResponse
import com.portal.pebblebridge.muse.BodyChunk
import com.portal.pebblebridge.muse.ChatEvent
import com.portal.pebblebridge.muse.CipherState
import com.portal.pebblebridge.muse.ControlDecoder
import com.portal.pebblebridge.muse.LineBuffer
import com.portal.pebblebridge.muse.MuseErrorReporter
import com.portal.pebblebridge.muse.MuseHttp
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.MuseServerHosts
import com.portal.pebblebridge.muse.MuseTurn
import com.portal.pebblebridge.muse.MuseVmSelector
import com.portal.pebblebridge.muse.NoiseServiceType
import com.portal.pebblebridge.muse.NoiseTransport
import com.portal.pebblebridge.muse.NoiseTransportFrame
import com.portal.pebblebridge.muse.ProtoWire
import com.portal.pebblebridge.muse.ServiceFrame
import com.portal.pebblebridge.muse.ServiceFramePayload
import com.portal.pebblebridge.muse.Speaker
import com.portal.pebblebridge.muse.TurnRouter
import com.portal.pebblebridge.muse.VmInfo
import com.portal.pebblebridge.muse.VmWakeLimiter
import com.portal.pebblebridge.muse.WidgetMarkerFilter
import com.portal.pebblebridge.muse.withSameOriginRedirects
import com.portal.pebblebridge.state.BridgeRepository
import com.portal.pebblebridge.state.OwnerDataWiper
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MuseUpstreamSyncTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    MuseServerHosts.allowCustomHostsForTesting = false
    BridgeRepository.resetForTesting()
    BridgeRepository.updateConfig(BridgeConfig())
    MuseErrorReporter.resetForTesting()
  }

  @After
  fun tearDown() {
    MuseServerHosts.allowCustomHostsForTesting = false
    MuseErrorReporter.resetForTesting()
    BridgeRepository.resetForTesting()
  }

  private class LocalFakeWebSocket : WebSocket {
    val sentFrames = CopyOnWriteArrayList<ByteString>()
    @Volatile var closedCode: Int? = null
    @Volatile var closedReason: String? = null
    override fun request(): Request = Request.Builder().url("https://hatch.metaaivm.com/v1/noise").build()
    override fun queueSize(): Long = 0L
    override fun send(text: String): Boolean = true
    override fun send(bytes: ByteString): Boolean {
      sentFrames.add(bytes)
      return true
    }
    override fun close(code: Int, reason: String?): Boolean {
      closedCode = code
      closedReason = reason
      return true
    }
    override fun cancel() { closedCode = -1 }
  }

  private data class DecodedOutboundServiceReq(
    val service: Int,
    val streamId: Long,
    val request: ApplicationRequest,
  )

  private fun decodeOutboundServiceRequest(cipher: CipherState, rawFrame: ByteArray): DecodedOutboundServiceReq {
    val plainNoise = cipher.decryptWithAd(ByteArray(0), rawFrame)
    val nt = NoiseTransportFrame.decode(plainNoise)
    var service = 0
    var serviceFrameBytes = ByteArray(0)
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
          serviceFrameBytes = b
          off = o
        }
        else -> off = ProtoWire.skipField(nt.payload, nextOff, wType)
      }
    }
    var streamId = 0L
    var reqBytes = ByteArray(0)
    var sfOff = 0
    while (sfOff < serviceFrameBytes.size) {
      val (fNum, wType, nextOff) = ProtoWire.readKey(serviceFrameBytes, sfOff)
      when (fNum) {
        1 -> {
          val (v, o) = ProtoWire.readVarint(serviceFrameBytes, nextOff)
          streamId = v
          sfOff = o
        }
        2 -> {
          val (b, o) = ProtoWire.readDelimited(serviceFrameBytes, nextOff)
          reqBytes = b
          sfOff = o
        }
        else -> sfOff = ProtoWire.skipField(serviceFrameBytes, nextOff, wType)
      }
    }
    return DecodedOutboundServiceReq(service, streamId, ApplicationRequest.decode(reqBytes))
  }

  // ---- 1. MuseServerHosts allowlist (upstream #507) ----

  @Test
  fun serverHostsEnforceExactAllowlistAndSafeFallbacks() {
    assertTrue(MuseServerHosts.apiAllowed(null))
    assertTrue(MuseServerHosts.apiAllowed(""))
    assertTrue(MuseServerHosts.apiAllowed("https://api.muse.ai"))
    assertTrue(MuseServerHosts.apiAllowed("https://hatch-api.meta.ai"))

    assertFalse(MuseServerHosts.apiAllowed("http://api.muse.ai"))
    assertFalse(MuseServerHosts.apiAllowed("https://api.muse.ai/"))
    assertFalse(MuseServerHosts.apiAllowed("https://evil.api.muse.ai"))
    assertFalse(MuseServerHosts.apiAllowed("https://api.muse.ai.evil.com"))
    assertFalse(MuseServerHosts.apiAllowed("https://attacker.example"))

    assertTrue(MuseServerHosts.noiseAllowed(null))
    assertTrue(MuseServerHosts.noiseAllowed(""))
    assertTrue(MuseServerHosts.noiseAllowed("hatch.metaaivm.com"))
    assertFalse(MuseServerHosts.noiseAllowed("evil.hatch.metaaivm.com"))
    assertFalse(MuseServerHosts.noiseAllowed("hatch.metaaivm.com:8443"))

    assertEquals("https://api.muse.ai", MuseServerHosts.apiRoot(""))
    assertEquals("https://api.muse.ai", MuseServerHosts.apiRoot("https://hatch-api.meta.ai"))
    assertEquals("https://api.muse.ai", MuseServerHosts.apiRoot("https://evil.example"))
    assertEquals("hatch.metaaivm.com", MuseServerHosts.noiseHost(""))
    assertEquals("hatch.metaaivm.com", MuseServerHosts.noiseHost("evil.example"))
  }

  // ---- 2. BLE provision_v2 host rejection (upstream #507) ----

  @Test
  fun bleProvisionV2RejectsDisallowedHostBeforeMutatingCredentials() = runTest {
    val manager = MuseBleManager(context)
    BridgeRepository.updateConfig(
      BridgeConfig(
        museAccessToken = "existing-access",
        museRefreshToken = "hatch_refresh:existing-r",
        museApiUrl = "https://api.muse.ai",
        museNoiseHost = "hatch.metaaivm.com",
      )
    )
    BridgeRepository.setPaired(false)
    manager.setPairingStateForTesting(PairingState.READY)

    val sentStatuses = mutableListOf<String>()
    val badNoise = JSONObject().apply {
      put("action", "provision_v2")
      put("credentials", JSONObject().apply {
        put("access_token", "new-access")
        put("refresh_token", "hatch_refresh:new-r")
        put("api_url_v2", "https://api.muse.ai")
        put("noise_host", "evil.attacker.example")
      })
    }
    val ok1 = manager.processProvisionV2(badNoise) { sentStatuses += it }
    assertFalse(ok1)
    assertEquals(listOf("error_invalid_host"), sentStatuses)
    assertEquals(PairingState.READY, manager.pairingState)
    assertFalse(BridgeRepository.isPaired())
    assertEquals("existing-access", BridgeRepository.config.value.museAccessToken)
    assertEquals("hatch.metaaivm.com", BridgeRepository.config.value.museNoiseHost)

    sentStatuses.clear()
    val badApi = JSONObject().apply {
      put("action", "provision_v2")
      put("access_token", "new-access")
      put("api_url", "https://evil.api.muse.ai")
    }
    assertFalse(manager.processProvisionV2(badApi) { sentStatuses += it })
    assertEquals(listOf("error_invalid_host"), sentStatuses)
    assertFalse(BridgeRepository.isPaired())

    // Null optional fields + allowed hosts must succeed cleanly (no "null" string trap)
    sentStatuses.clear()
    val validNullFields = JSONObject().apply {
      put("action", "provision_v2")
      put("access_token", "accepted-access")
      put("refresh_token", "hatch_refresh:accepted-r")
      put("api_url", JSONObject.NULL)
      put("api_url_v2", "https://api.muse.ai")
      put("noise_host", JSONObject.NULL)
    }
    assertTrue(manager.processProvisionV2(validNullFields) { sentStatuses += it })
    assertTrue(sentStatuses.isEmpty())
    assertTrue(BridgeRepository.isPaired())
    assertEquals("accepted-access", BridgeRepository.config.value.museAccessToken)
    assertEquals("https://api.muse.ai", BridgeRepository.config.value.museApiUrl)
    assertEquals("", BridgeRepository.config.value.museNoiseHost)
  }

  // ---- 3. MuseHttp.sameOrigin strict checks (upstream #570, #574) ----

  @Test
  fun sameOriginEnforcesStrictSchemeHostPortAndRejectsBracketSpoofing() {
    assertTrue(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://api.muse.ai:443/b"))
    assertTrue(MuseHttp.sameOrigin("https://API.MUSE.AI/a", "https://api.muse.ai/b"))
    assertTrue(MuseHttp.sameOrigin("http://127.0.0.1:8080/a", "http://127.0.0.1:8080/b"))
    assertTrue(MuseHttp.sameOrigin("https://[::1]/a", "https://[0:0:0:0:0:0:0:1]:443/b"))
    assertTrue(MuseHttp.sameOrigin("wss://hatch.metaaivm.com/v1/noise", "wss://hatch.metaaivm.com:443/v2"))

    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "http://api.muse.ai/b"))
    assertFalse(MuseHttp.sameOrigin("wss://hatch.metaaivm.com/a", "ws://hatch.metaaivm.com/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://api.muse.ai:8443/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://other.muse.ai/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://api.muse.ai@evil.example/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://[api.muse.ai].evil.example/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "https://api.muse.ai\\@evil.example/b"))
    assertFalse(MuseHttp.sameOrigin("https://api.muse.ai/a", "file:///etc/passwd"))
  }

  // ---- 4. SameOriginRedirectInterceptor over real local ServerSockets ----

  private class TinyHttpServer(
    private val handler: (method: String, path: String, headers: Map<String, String>, body: String) -> Pair<Int, Map<String, String>>,
  ) : AutoCloseable {
    val socket = ServerSocket(0)
    val port: Int get() = socket.localPort
    val hits = AtomicInteger(0)
    val capturedAuth = CopyOnWriteArrayList<String?>()
    val capturedProxyAuth = CopyOnWriteArrayList<String?>()
    val capturedMethods = CopyOnWriteArrayList<String>()
    val capturedBodies = CopyOnWriteArrayList<String>()
    private val stopped = AtomicBoolean(false)
    private val worker = Thread {
      while (!stopped.get() && !socket.isClosed) {
        val conn: Socket = try {
          socket.accept()
        } catch (_: Exception) {
          break
        }
        hits.incrementAndGet()
        conn.use { s ->
          s.soTimeout = 3000
          val reader = BufferedReader(InputStreamReader(s.getInputStream()))
          val reqLine = reader.readLine() ?: return@use
          val parts = reqLine.split(" ")
          val method = parts.getOrElse(0) { "" }
          val path = parts.getOrElse(1) { "" }
          val headers = mutableMapOf<String, String>()
          while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
              headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
          }
          val len = headers["content-length"]?.toIntOrNull() ?: 0
          val bodyChars = CharArray(len)
          var readTotal = 0
          while (readTotal < len) {
            val n = reader.read(bodyChars, readTotal, len - readTotal)
            if (n <= 0) break
            readTotal += n
          }
          val body = String(bodyChars, 0, readTotal)
          capturedMethods += method
          capturedAuth += headers["authorization"]
          capturedProxyAuth += headers["proxy-authorization"]
          capturedBodies += body

          val (code, respHeaders) = handler(method, path, headers, body)
          val resp = StringBuilder("HTTP/1.1 $code Test\r\nContent-Length: 2\r\nConnection: close\r\n")
          respHeaders.forEach { (k, v) -> resp.append("$k: $v\r\n") }
          resp.append("\r\n{}")
          s.getOutputStream().write(resp.toString().toByteArray(Charsets.UTF_8))
          s.getOutputStream().flush()
        }
      }
    }.apply { isDaemon = true; start() }

    override fun close() {
      stopped.set(true)
      runCatching { socket.close() }
      runCatching { worker.join(500) }
    }
  }

  @Test
  fun redirectInterceptorAllowsBoundedSameOriginAndBlocksCrossOriginAndPostDowngrade() {
    val client = OkHttpClient.Builder().withSameOriginRedirects().build()

    // 4a. Cross-origin GET 302 never touches target server
    TinyHttpServer { _, _, _, _ -> 200 to emptyMap() }.use { targetServer ->
      TinyHttpServer { _, _, _, _ ->
        302 to mapOf("Location" to "http://127.0.0.1:${targetServer.port}/steal")
      }.use { originServer ->
        val req = Request.Builder()
          .url("http://127.0.0.1:${originServer.port}/fetch_vms")
          .header("Authorization", "Bearer secret-access")
          .get()
          .build()
        client.newCall(req).execute().use { resp ->
          assertEquals(302, resp.code)
        }
        assertEquals(0, targetServer.hits.get())
      }
    }

    // 4b. Same-origin GET 302 follows up to 5 hops, preserves Authorization, strips Proxy-Authorization, stops at 6th
    TinyHttpServer { _, path, _, _ ->
      val hop = path.removePrefix("/hop/").toIntOrNull() ?: 0
      if (hop <= 5) 302 to mapOf("Location" to "/hop/${hop + 1}") else 200 to emptyMap()
    }.use { server ->
      val req = Request.Builder()
        .url("http://127.0.0.1:${server.port}/hop/0")
        .header("Authorization", "Bearer token-1")
        .header("Proxy-Authorization", "Basic proxy-secret")
        .get()
        .build()
      client.newCall(req).execute().use { resp ->
        assertEquals(302, resp.code) // 1 initial + 5 redirects = 6 hits total; 6th redirect is refused
      }
      assertEquals(6, server.hits.get())
      assertTrue(server.capturedAuth.all { it == "Bearer token-1" })
      assertEquals("Basic proxy-secret", server.capturedProxyAuth.first())
      assertTrue(server.capturedProxyAuth.drop(1).all { it == null })
    }

    // 4c. Same-origin GET 302 succeeds within 5 hops
    TinyHttpServer { _, path, _, _ ->
      when (path) {
        "/start" -> 302 to mapOf("Location" to "/hop1")
        "/hop1" -> 302 to mapOf("Location" to "/done")
        else -> 200 to emptyMap()
      }
    }.use { server ->
      val req = Request.Builder()
        .url("http://127.0.0.1:${server.port}/start")
        .header("Authorization", "Bearer token-ok")
        .get()
        .build()
      client.newCall(req).execute().use { resp ->
        assertEquals(200, resp.code)
      }
      assertEquals(3, server.hits.get())
    }

    // 4d. POST 302 refuses (never downgrades POST -> GET), POST 307 follows same-origin with body, cross-origin POST 307 blocks
    TinyHttpServer { _, _, _, _ -> 200 to emptyMap() }.use { target ->
      TinyHttpServer { _, path, _, _ ->
        when (path) {
          "/post-302" -> 302 to mapOf("Location" to "/final")
          "/post-307-same" -> 307 to mapOf("Location" to "/final")
          "/post-307-cross" -> 307 to mapOf("Location" to "http://127.0.0.1:${target.port}/final")
          else -> 200 to emptyMap()
        }
      }.use { server ->
        val jsonMedia = "application/json".toMediaType()
        client.newCall(
          Request.Builder().url("http://127.0.0.1:${server.port}/post-302")
            .header("Authorization", "Bearer hatch_refresh:r")
            .post("""{"device_id":"homelink-1"}""".toRequestBody(jsonMedia)).build()
        ).execute().use { assertEquals(302, it.code) }

        client.newCall(
          Request.Builder().url("http://127.0.0.1:${server.port}/post-307-same")
            .header("Authorization", "Bearer hatch_refresh:r")
            .post("""{"device_id":"homelink-1"}""".toRequestBody(jsonMedia)).build()
        ).execute().use { assertEquals(200, it.code) }
        assertEquals("POST", server.capturedMethods.last())
        assertEquals("""{"device_id":"homelink-1"}""", server.capturedBodies.last())

        client.newCall(
          Request.Builder().url("http://127.0.0.1:${server.port}/post-307-cross")
            .header("Authorization", "Bearer hatch_refresh:r")
            .post("""{"device_id":"homelink-1"}""".toRequestBody(jsonMedia)).build()
        ).execute().use { assertEquals(307, it.code) }
        assertEquals(0, target.hits.get())
      }
    }

    // 4e. WebSocket upgrade receiving cross-origin 302 stops without touching target server
    TinyHttpServer { _, _, _, _ -> 200 to emptyMap() }.use { target ->
      TinyHttpServer { _, _, _, _ ->
        302 to mapOf("Location" to "http://127.0.0.1:${target.port}/v1/noise")
      }.use { wsOrigin ->
        val latch = CountDownLatch(1)
        var failedCode: Int? = null
        val ws = client.newWebSocket(
          Request.Builder()
            .url("ws://127.0.0.1:${wsOrigin.port}/v1/noise")
            .header("Authorization", "Bearer vm-bearer")
            .build(),
          object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              failedCode = response?.code
              latch.countDown()
            }
          },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        ws.cancel()
        assertEquals(302, failedCode)
        assertEquals(0, target.hits.get())
      }
    }
  }

  // ---- 5. GET /api/gadget/me Muse name sync (upstream #501) ----

  @Test
  fun registerAckFetchesMuseNameFromGadgetMeWithoutClosingOnError() {
    val k1 = ByteArray(32) { 0x31.toByte() }
    val k2 = ByteArray(32) { 0x32.toByte() }
    val clientTransport = NoiseTransport(
      CipherState().apply { initializeKey(k1) },
      CipherState().apply { initializeKey(k2) },
    )
    val serverSendCipher = CipherState().apply { initializeKey(k2) }
    val serverRecvCipher = CipherState().apply { initializeKey(k1) }

    val ws = LocalFakeWebSocket()
    val client = MuseLinkClient()
    client.attachSessionForTesting(ws, clientTransport, controlStreamId = 1L, registerId = "reg-me-1")

    val ackWire = NoiseTransport.encodeLengthPrefixedMessage("""{"id":"reg-me-1","ok":true}""".toByteArray())
    client.handleInboundFrame(ServiceFrame(1L, ServiceFramePayload.Chunk(BodyChunk(ackWire))))

    val deadline = System.currentTimeMillis() + 3_000L
    while (ws.sentFrames.isEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(20)
    }
    assertTrue("Expected GET /api/gadget/me after register ack", ws.sentFrames.isNotEmpty())
    val decoded = decodeOutboundServiceRequest(serverRecvCipher, ws.sentFrames[0].toByteArray())
    assertTrue("Request streamId must not collide with controlStreamId=1", decoded.streamId > 1L)
    assertEquals(NoiseServiceType.GADGET, decoded.service)
    assertEquals("GET", decoded.request.verb)
    assertEquals("/api/gadget/me", decoded.request.path)

    val respJson = JSONObject()
      .put("ok", true)
      .put("result", JSONObject().put("muse_name", "  Luna\u0007  "))
      .toString()
      .toByteArray(Charsets.UTF_8)
    client.handleInboundFrame(
      ServiceFrame(
        decoded.streamId,
        ServiceFramePayload.Resp(ApplicationResponse(status = 200, body = respJson, endBody = true)),
      )
    )
    val nameDeadline = System.currentTimeMillis() + 3_000L
    while (BridgeRepository.museName.value == null && System.currentTimeMillis() < nameDeadline) {
      Thread.sleep(20)
    }
    assertEquals("Luna", BridgeRepository.museName.value)
    assertEquals("LUNA", BridgeRepository.asciiPixelLabel("Luna"))
    assertEquals("MUSE", BridgeRepository.asciiPixelLabel("Bé Bông"))
    assertNull("Session must stay open", ws.closedCode)

    // Refusal on /api/gadget/me on a fresh session leaves museName unchanged and session open
    BridgeRepository.setMuseName(null)
    val ws2 = LocalFakeWebSocket()
    val client2 = MuseLinkClient()
    val ct2 = NoiseTransport(CipherState().apply { initializeKey(k1) }, CipherState().apply { initializeKey(k2) })
    val sr2 = CipherState().apply { initializeKey(k1) }
    client2.attachSessionForTesting(ws2, ct2, controlStreamId = 1L, registerId = "reg-me-2")
    val ack2 = NoiseTransport.encodeLengthPrefixedMessage("""{"id":"reg-me-2","ok":true}""".toByteArray())
    client2.handleInboundFrame(ServiceFrame(1L, ServiceFramePayload.Chunk(BodyChunk(ack2))))
    val d2 = System.currentTimeMillis() + 3_000L
    while (ws2.sentFrames.isEmpty() && System.currentTimeMillis() < d2) Thread.sleep(20)
    val decoded2 = decodeOutboundServiceRequest(sr2, ws2.sentFrames[0].toByteArray())
    client2.handleInboundFrame(
      ServiceFrame(decoded2.streamId, ServiceFramePayload.Resp(ApplicationResponse(status = 404, body = "{}".toByteArray(), endBody = true)))
    )
    Thread.sleep(100)
    assertNull(BridgeRepository.museName.value)
    assertNull("404 on /api/gadget/me must never end session", ws2.closedCode)
    // Keep serverSendCipher referenced cleanly
    assertNotNull(serverSendCipher)
  }

  // ---- 6. MuseErrorReporter link.error_report (upstream #506, #518) ----

  @Test
  fun errorReporterRecordsSafeCrashSendsOnceAfterRegisterAndResetsOnCleanRun() {
    val file = File(tempFolder.root, "error_report.json")
    var clock = 10_000L
    var enabled = true

    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { enabled })
    clock += 42_000L
    MuseErrorReporter.recordUncaughtException(IllegalStateException("Bearer SECRET_TOKEN /private/user/path"))

    // Restart after crash -> pending report appears with consecutive_count=1 and NO secret message
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { enabled })
    val msg1 = MuseErrorReporter.pendingControlMessage()
    assertNotNull(msg1)
    val wire = msg1!!.toString()
    assertFalse("Crash report must never contain exception message", wire.contains("SECRET_TOKEN"))
    assertFalse("Crash report must never contain file paths", wire.contains("/private/"))
    assertTrue("Whole message must fit 512 bytes", wire.toByteArray(Charsets.UTF_8).size <= 512)
    assertFalse("link.error_report must have no id", msg1.has("id"))
    assertEquals("link.error_report", msg1.getString("method"))
    val rep1 = msg1.getJSONObject("report")
    assertEquals(1, rep1.getInt("schema_version"))
    assertEquals("crash", rep1.getString("kind"))
    assertEquals("unhandled_exception", rep1.getString("reason"))
    assertEquals(1, rep1.getInt("consecutive_count"))
    assertEquals("1.1.0", rep1.getString("version"))
    assertEquals(42L, rep1.getLong("uptime_seconds"))
    val fault1 = rep1.getJSONObject("fault")
    assertEquals("IllegalStateException", fault1.getString("cause"))
    assertTrue(fault1.getString("detail").contains("MuseUpstreamSyncTest.kt:"))

    // Toggle off suppresses emission without deleting until sent/cleared
    enabled = false
    assertNull(MuseErrorReporter.pendingControlMessage())
    enabled = true

    // Deliver over Noise control stream upon link.register ack
    val k1 = ByteArray(32) { 0x41.toByte() }
    val k2 = ByteArray(32) { 0x42.toByte() }
    val clientTransport = NoiseTransport(CipherState().apply { initializeKey(k1) }, CipherState().apply { initializeKey(k2) })
    val serverRecv = CipherState().apply { initializeKey(k1) }
    val ws = LocalFakeWebSocket()
    val client = MuseLinkClient()
    client.attachSessionForTesting(ws, clientTransport, controlStreamId = 1L, registerId = "reg-err-1")
    val ack = NoiseTransport.encodeLengthPrefixedMessage("""{"id":"reg-err-1","ok":true}""".toByteArray())
    client.handleInboundFrame(ServiceFrame(1L, ServiceFramePayload.Chunk(BodyChunk(ack))))

    // First outbound frame on control stream is link.error_report (sent asynchronously in postRegisterJob)
    val errDeadline = System.currentTimeMillis() + 3_000L
    while ((ws.sentFrames.isEmpty() || MuseErrorReporter.pendingControlMessage() != null) &&
      System.currentTimeMillis() < errDeadline) {
      Thread.sleep(20)
    }
    assertTrue(ws.sentFrames.isNotEmpty())
    val plainNoise = serverRecv.decryptWithAd(ByteArray(0), ws.sentFrames[0].toByteArray())
    val nt = NoiseTransportFrame.decode(plainNoise)
    val sf = ServiceFrame.decode(nt.payload.let { payload ->
      var inner = ByteArray(0)
      var o = 0
      while (o < payload.size) {
        val (fn, wt, no) = ProtoWire.readKey(payload, o)
        if (fn == 2) {
          val (b, next) = ProtoWire.readDelimited(payload, no)
          inner = b
          o = next
        } else {
          o = ProtoWire.skipField(payload, no, wt)
        }
      }
      inner
    })
    val chunkBytes = (sf.payload as ServiceFramePayload.Chunk).chunk.data
    val controlJson = JSONObject(String(NoiseTransport.decodeLengthPrefixedMessage(chunkBytes)!!, Charsets.UTF_8))
    assertEquals("link.error_report", controlJson.getString("method"))
    assertNull("Second read after markSent must be null", MuseErrorReporter.pendingControlMessage())

    // Consecutive crash without clean shutdown increments consecutive_count to 2
    clock += 5_000L
    MuseErrorReporter.recordUncaughtException(RuntimeException("boom 2"))
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { true })
    assertEquals(2, MuseErrorReporter.pendingControlMessage()!!.getJSONObject("report").getInt("consecutive_count"))
    MuseErrorReporter.markSent()

    // Clean shutdown resets consecutive_count back to 1 on a later crash
    MuseErrorReporter.markCleanShutdown()
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { true })
    MuseErrorReporter.recordUncaughtException(IllegalArgumentException("boom 3"))
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { true })
    assertEquals(1, MuseErrorReporter.pendingControlMessage()!!.getJSONObject("report").getInt("consecutive_count"))

    // clear() deletes pending report & file (upstream #518)
    MuseErrorReporter.clear()
    assertNull(MuseErrorReporter.pendingControlMessage())
    assertFalse(file.exists())

    // Disabled crash reporting must not record uncaught exceptions on disk
    enabled = false
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { enabled })
    MuseErrorReporter.recordUncaughtException(IllegalStateException("ignored while disabled"))
    enabled = true
    MuseErrorReporter.initForTesting(file, "1.1.0", clockMs = { clock }, enabledProvider = { enabled })
    assertNull(MuseErrorReporter.pendingControlMessage())
    MuseErrorReporter.clear()
  }

  // ---- 7. WidgetMarkerFilter & MuseTurn / Display / Speech (upstream #509) ----

  @Test
  fun widgetMarkerFilterStripsMarkersAcrossChunksAndBoundaries() {
    assertEquals("Pick one:", WidgetMarkerFilter.strip("Pick one: [[hatch_widget:{\"a\":1}]]   \n"))
    assertEquals("A  B", WidgetMarkerFilter.strip("A [[hatch_widget:one]] B [[hatch_widget:two]] "))
    assertEquals("Hello", WidgetMarkerFilter.strip("Hello [[hatch_widget:unclosed"))
    assertEquals("[[[foo", WidgetMarkerFilter.strip("[[[foo"))

    // Streaming 1-character deltas through MuseTurn
    val turn = MuseTurn()
    val payload = "Sure [[hatch_widget:{\"options\":[\"Yes\",\"No\"]}]] here you go.   "
    payload.forEach { ch ->
      turn.reply(
        ChatEvent(JSONObject().put("type", "event").put("event", "delta.text_append")
          .put("payload", JSONObject().put("message_id", "m1").put("text", ch.toString()))),
        1000L,
      )
    }
    turn.reply(
      ChatEvent(JSONObject().put("type", "event").put("event", "delta.message_done")
        .put("payload", JSONObject().put("message_id", "m1"))),
      1001L,
    )
    assertEquals("Sure  here you go.", turn.text())

    // Triple bracket split across chunks: keeps first '[' while suppressing the marker
    val f = WidgetMarkerFilter()
    val streamed = f.feed("Look [[[") + f.feed("hatch_widget:x]] ok") + f.finish()
    assertEquals("Look [ ok", streamed)

    assertEquals("Hello world", Playback.forDisplay("**Hello** world [[hatch_widget:{\"id\":1}]]"))
    assertEquals("Hello world", Speaker.forSpeech("**Hello** world [[hatch_widget:{\"id\":1}]]"))
  }

  // ---- 8. OwnerDataWiper & link.unpaired (upstream #589, #595, #518) ----

  @Test
  fun linkUnpairedWipesCredentialsAndOwnerDataWhilePreservingBuiltinMiniApps() {
    // Prepare isolated files for History, Timers, MiniAppStore, and MuseErrorReporter
    val storeDir = File(tempFolder.root, "mini_apps")
    val store = MiniAppStore(storeDir)
    store.ensureSeeded()
    store.install("custom-weather", "Custom", "<h1>hi</h1>", source = "muse")
    store.saveState("pomodoro", """{"count":5}""")
    store.saveState("custom-weather", """{"city":"Hanoi"}""")

    // Populate MiniAppStore singleton via init on Robolectric context (then clean up its filesDir afterward)
    val appStore = MiniAppStore.init(context)
    appStore.install("muse-owner-app", "Owner App", "<h1>owner</h1>", source = "muse")
    appStore.saveState("pomodoro", """{"owner":true}""")
    appStore.saveState("muse-owner-app", """{"secret":"x"}""")

    val errFile = File(tempFolder.root, "error_report.json")
    MuseErrorReporter.initForTesting(errFile, "1.1.0")
    MuseErrorReporter.recordUncaughtException(IllegalStateException("crash"))
    MuseErrorReporter.initForTesting(errFile, "1.1.0")
    assertNotNull(MuseErrorReporter.pendingControlMessage())

    History.init(context)
    History.add(HistoryEntry("h1", 1000L, HistoryEntry.Kind.RING, question = "owner question", answer = "owner answer"))
    Timers.init(context)
    Timers.startTimer(120, "owner timer", now = 1000L)
    BridgeRepository.addNote(VoiceNote("n1", 1000L, "owner note", status = NoteStatus.DELIVERED))
    BridgeRepository.setPairedNodeId("gadget-a1b2c3")
    BridgeRepository.setPaired(true)
    BridgeRepository.setMuseName("OwnerMuse")
    BridgeRepository.updateConfig(
      BridgeConfig(
        developerSdkToken = "mgst_keepdevtoken0000000000000000000000000000A",
        museAccessToken = "owner-access",
        museRefreshToken = "hatch_refresh:owner-refresh",
        museSessionId = "owner-session",
        museNoiseHost = "hatch.metaaivm.com",
      )
    )
    MiniAppManager.appendLog("INFO", "owner log line")

    // Trigger link.unpaired on MuseLinkClient
    val k1 = ByteArray(32) { 0x51.toByte() }
    val k2 = ByteArray(32) { 0x52.toByte() }
    val ws = LocalFakeWebSocket()
    val client = MuseLinkClient()
    client.attachSessionForTesting(
      ws,
      NoiseTransport(CipherState().apply { initializeKey(k1) }, CipherState().apply { initializeKey(k2) }),
      controlStreamId = 1L,
      registerId = "reg-unpair",
    )
    val wire = NoiseTransport.encodeLengthPrefixedMessage("""{"event":"link.unpaired"}""".toByteArray(Charsets.UTF_8))
    client.handleInboundFrame(ServiceFrame(1L, ServiceFramePayload.Chunk(BodyChunk(wire))))

    assertEquals(1000, ws.closedCode)
    assertEquals("unpaired", ws.closedReason)
    assertFalse(BridgeRepository.isPaired())
    assertEquals("", BridgeRepository.pairedNodeId)
    assertNull(BridgeRepository.museName.value)
    assertEquals("", BridgeRepository.config.value.museAccessToken)
    assertEquals("", BridgeRepository.config.value.museRefreshToken)
    assertEquals("", BridgeRepository.config.value.museSessionId)
    assertEquals("", BridgeRepository.config.value.museNoiseHost)
    assertEquals("mgst_keepdevtoken0000000000000000000000000000A", BridgeRepository.config.value.developerSdkToken)
    assertTrue(BridgeRepository.notes.value.isEmpty())
    assertTrue(History.entries.value.isEmpty())
    assertTrue(Timers.timers.value.isEmpty())
    assertFalse(File(context.filesDir, "history.json").exists())
    assertFalse(File(context.filesDir, "timers.json").exists())
    assertNull(MuseErrorReporter.pendingControlMessage())
    assertFalse(errFile.exists())
    assertTrue(MiniAppManager.getLogs().isEmpty())
    assertNull(appStore.find("muse-owner-app"))
    assertNotNull(appStore.find("pomodoro"))
    assertEquals("", appStore.loadState("pomodoro"))
    assertEquals("", appStore.loadState("muse-owner-app"))

    // Verify standalone store wipeUserApps as well
    store.wipeUserApps()
    assertNull(store.find("custom-weather"))
    assertNotNull(store.find("pomodoro"))
    assertEquals("", store.loadState("pomodoro"))
    assertEquals("", store.loadState("custom-weather"))

    // Test explicit clearDeveloperSdkToken=true wipes developer token too
    OwnerDataWiper.wipeMusePairingAndOwnerData(clearDeveloperSdkToken = true)
    assertEquals("", BridgeRepository.config.value.developerSdkToken)
  }

  // ---- 9. Stage 2 Security & Concurrency Reproducing Tests ----

  @Test
  fun deliverNoteBlocksPairedOAuthTokenOnUnallowlistedCustomEndpoint() = runTest {
    MuseServerHosts.allowCustomHostsForTesting = false
    val hits = AtomicInteger(0)
    ServerSocket(0).use { server ->
      val port = server.localPort
      val serverThread = Thread {
        while (!server.isClosed) {
          try {
            server.accept().use { sock ->
              hits.incrementAndGet()
              sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
            }
          } catch (_: Exception) {
            break
          }
        }
      }.apply { isDaemon = true; start() }

      try {
        val result = com.portal.pebblebridge.muse.MuseDeliveryClient().deliverNote(
          VoiceNote("n-sec", 1000L, "hello"),
          BridgeConfig(
            museAccessToken = "paired-oauth-token",
            developerSdkToken = "mgst_dev00000000000000000000000000000000000",
            museApiUrl = "http://127.0.0.1:$port",
          ),
          deviceId = "",
        )
        assertTrue("Custom unallowlisted endpoint must reject paired OAuth notes", result.isFailure)
        assertEquals(0, hits.get())
      } finally {
        server.close()
        serverThread.join(1_000L)
      }
    }
  }

  @Test
  fun inFlightRefreshDuringUnpairDoesNotResurrectWipedTokens() = runTest {
    MuseServerHosts.allowCustomHostsForTesting = true
    com.portal.pebblebridge.muse.RefreshGate.reset()
    val requestArrived = CountDownLatch(1)
    val releaseResponse = CountDownLatch(1)

    ServerSocket(0).use { server ->
      val port = server.localPort
      val serverThread = Thread {
        try {
          server.accept().use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            while (true) {
              val line = reader.readLine() ?: break
              if (line.isEmpty()) break
            }
            requestArrived.countDown()
            releaseResponse.await(5, TimeUnit.SECONDS)
            val body = """{"payload":{"access_token":"resurrected-access","refresh_token":"hatch_refresh:resurrected-r"}}"""
            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
          }
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }

      try {
        val initialConfig = BridgeConfig(
          museAccessToken = "old-access",
          museRefreshToken = "hatch_refresh:old-refresh",
          museApiUrl = "http://127.0.0.1:$port",
        )
        BridgeRepository.updateConfig(initialConfig)
        BridgeRepository.setPaired(true)

        val refreshFuture = java.util.concurrent.CompletableFuture<Result<String>>()
        val worker = Thread {
          refreshFuture.complete(
            kotlinx.coroutines.runBlocking {
              com.portal.pebblebridge.muse.MuseDeliveryClient().refreshAccessToken(initialConfig, "homelink-test")
            }
          )
        }.apply { isDaemon = true; start() }

        assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
        OwnerDataWiper.wipeMusePairingAndOwnerData(clearDeveloperSdkToken = false)
        releaseResponse.countDown()
        worker.join(5_000L)

        val refreshResult = refreshFuture.get(5, TimeUnit.SECONDS)
        assertTrue("Stale refresh completing after unpair must fail", refreshResult.isFailure)
        assertEquals("", BridgeRepository.config.value.museAccessToken)
        assertEquals("", BridgeRepository.config.value.museRefreshToken)
        assertEquals(0L, com.portal.pebblebridge.muse.RefreshGate.remainingMs())
      } finally {
        releaseResponse.countDown()
        server.close()
        MuseServerHosts.allowCustomHostsForTesting = false
        com.portal.pebblebridge.muse.RefreshGate.reset()
      }
    }
  }

  @Test
  fun unpairClearsPlaybackAndUnreachableAndBlocksStaleMuseNameWrite() {
    History.init(context)
    History.add(HistoryEntry("p-wipe", 1000L, HistoryEntry.Kind.RING, question = "hi", status = HistoryEntry.Status.WAITING))
    BridgeRepository.updateNoteReply("p-wipe", "hello back", done = true)
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    assertNotNull(Playback.now.value)

    BridgeRepository.updateMuseUnreachable(true)
    val recoveredBefore = BridgeRepository.lastMuseRecoveredAtMs.value

    val k1 = ByteArray(32) { 0x61.toByte() }
    val k2 = ByteArray(32) { 0x62.toByte() }
    val clientTransport = NoiseTransport(CipherState().apply { initializeKey(k1) }, CipherState().apply { initializeKey(k2) })
    val serverRecvCipher = CipherState().apply { initializeKey(k1) }
    val ws = LocalFakeWebSocket()
    val client = MuseLinkClient()
    BridgeRepository.setPaired(true)
    BridgeRepository.updateConfig(BridgeConfig(museAccessToken = "token-active", museRefreshToken = "hatch_refresh:r-active"))
    client.attachSessionForTesting(ws, clientTransport, controlStreamId = 1L, registerId = "reg-race")

    val ackWire = NoiseTransport.encodeLengthPrefixedMessage("""{"id":"reg-race","ok":true}""".toByteArray())
    client.handleInboundFrame(ServiceFrame(1L, ServiceFramePayload.Chunk(BodyChunk(ackWire))))
    val d = System.currentTimeMillis() + 3_000L
    while (ws.sentFrames.isEmpty() && System.currentTimeMillis() < d) Thread.sleep(20)
    assertTrue(ws.sentFrames.isNotEmpty())
    val decoded = decodeOutboundServiceRequest(serverRecvCipher, ws.sentFrames[0].toByteArray())

    // Simulate unreachable again right before unpair to test unpair does NOT bump recovery timestamp
    assertTrue("link.register recovery must update lastMuseRecoveredAtMs", BridgeRepository.lastMuseRecoveredAtMs.value > recoveredBefore)
    val recoveredBeforeWipe = BridgeRepository.lastMuseRecoveredAtMs.value
    BridgeRepository.updateMuseUnreachable(true)
    OwnerDataWiper.wipeMusePairingAndOwnerData(clearDeveloperSdkToken = false)
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    // Deliver delayed /api/gadget/me reply after unpair; must be ignored
    val respJson = JSONObject().put("ok", true).put("result", JSONObject().put("muse_name", "ZombieMuse")).toString().toByteArray(Charsets.UTF_8)
    client.handleInboundFrame(
      ServiceFrame(decoded.streamId, ServiceFramePayload.Resp(ApplicationResponse(status = 200, body = respJson, endBody = true)))
    )
    Thread.sleep(100)

    assertNull(Playback.now.value)
    assertEquals(0, Playback.queuedCount())
    assertFalse(BridgeRepository.museUnreachable.value)
    assertEquals("Unpair must not record a cloud recovery timestamp", recoveredBeforeWipe, BridgeRepository.lastMuseRecoveredAtMs.value)
    assertNull(BridgeRepository.museName.value)
  }

  @Test
  fun bleRePairWipesPreviousOwnerDataAndPreservesDeveloperToken() = runTest {
    History.init(context)
    History.add(HistoryEntry("h-old", 1000L, HistoryEntry.Kind.RING, question = "owner A", answer = "ans A"))
    Timers.init(context)
    Timers.startTimer(90, "owner A timer", now = 1000L)
    BridgeRepository.setPaired(true)
    BridgeRepository.setMuseName("OwnerAMuse")
    BridgeRepository.updateConfig(
      BridgeConfig(
        developerSdkToken = "mgst_keepdev000000000000000000000000000000",
        museAccessToken = "owner-a-access",
        museRefreshToken = "hatch_refresh:owner-a-r",
        museSessionId = "owner-a-sidechat",
        museNoiseHost = "hatch.metaaivm.com",
      )
    )
    val epochBefore = BridgeRepository.pairingEpoch

    val manager = MuseBleManager(context)
    manager.setPairingStateForTesting(PairingState.READY)
    val statuses = mutableListOf<String>()
    val ok = manager.processProvisionV2(
      JSONObject().apply {
        put("action", "provision_v2")
        put("credentials", JSONObject().apply {
          put("access_token", "owner-b-access")
          put("refresh_token", "hatch_refresh:owner-b-r")
          put("api_url_v2", "https://api.muse.ai")
          put("noise_host", "hatch.metaaivm.com")
        })
      },
      sendStatus = { statuses += it },
    )

    assertTrue(ok)
    assertTrue(BridgeRepository.pairingEpoch > epochBefore)
    assertEquals("owner-b-access", BridgeRepository.config.value.museAccessToken)
    assertEquals("hatch_refresh:owner-b-r", BridgeRepository.config.value.museRefreshToken)
    assertEquals("", BridgeRepository.config.value.museSessionId)
    assertEquals("mgst_keepdev000000000000000000000000000000", BridgeRepository.config.value.developerSdkToken)
    assertNull(BridgeRepository.museName.value)
    assertTrue(History.entries.value.isEmpty())
    assertTrue(Timers.timers.value.isEmpty())
  }

  // ---- 9. MuseVmSelector (upstream #644, #674, vm-select-v1.json) ----

  @Test
  fun vmSelectorMatchesUpstreamVmSelectVectorsAndIgnoresDisplayNames() {
    assertTrue(MuseVmSelector.isValidPreferredVmId("vm-alpha_123"))
    assertFalse(MuseVmSelector.isValidPreferredVmId(""))
    assertFalse(MuseVmSelector.isValidPreferredVmId("has space"))
    assertFalse(MuseVmSelector.isValidPreferredVmId("a".repeat(65)))

    // Display names are never matched (only vm_id or URL first label).
    val two = listOf(
      VmInfo("default", "wss://default.example/", "tok1", isDefault = true),
      VmInfo("", "wss://vm-two.example/", "tok2", isDefault = false),
    )
    assertEquals("default", MuseVmSelector.selectVm(two, "Kitchen")?.vmId)
    assertEquals("vm-two", MuseVmSelector.selectVm(two, "vm-two")?.vmId)

    // vm_id wins over URL's first label.
    val idWins = listOf(
      VmInfo("a1", "wss://office.example/", "tok1", isDefault = false),
      VmInfo("b2", "wss://a1.example/", "tok2", isDefault = true),
    )
    assertEquals("a1", MuseVmSelector.selectVm(idWins, "a1")?.vmId)

    // Missing preferred falls back to default, then first.
    val fallbackDef = listOf(
      VmInfo("", "wss://one.example/", "tok1", isDefault = false),
      VmInfo("", "wss://two.example/", "tok2", isDefault = true),
    )
    assertEquals("two", MuseVmSelector.selectVm(fallbackDef, "gone")?.vmId)

    val noDefault = listOf(
      VmInfo("", "wss://one.example/", "tok1", isDefault = false),
      VmInfo("", "wss://two.example/", "tok2", isDefault = false),
    )
    assertEquals("one", MuseVmSelector.selectVm(noDefault, "")?.vmId)

    // Bare host (localhost) or invalid hostname label yields null session ID.
    assertNull(MuseVmSelector.vmSessionId("", "wss://localhost/"))
    assertNull(MuseVmSelector.vmSessionId("", "wss://vm_one.example/"))
    val bareChosen = listOf(
      VmInfo("", "wss://localhost/", "tok1", isDefault = true),
      VmInfo("", "wss://other.example/", "tok2", isDefault = false),
    )
    assertNull(MuseVmSelector.selectVm(bareChosen, "localhost"))
    val oddLabel = listOf(
      VmInfo("", "wss://vm_one.example/", "tok1", isDefault = false),
      VmInfo("", "wss://fine.example/", "tok2", isDefault = true),
    )
    assertEquals("fine", MuseVmSelector.selectVm(oddLabel, "vm_one")?.vmId)
  }

  @Test
  fun provisionV2PersistsValidPreferredVmIdIgnoresInvalidAndWipesOnUnpair() = runTest {
    val manager = MuseBleManager(context)
    manager.setPairingStateForTesting(PairingState.READY)
    assertTrue(
      manager.processProvisionV2(
        JSONObject().put("credentials", JSONObject().apply {
          put("access_token", "acc-1")
          put("refresh_token", "hatch_refresh:ref-1")
          put("api_url_v2", "https://api.muse.ai")
          put("noise_host", "hatch.metaaivm.com")
          put("preferred_vm_id", "vm-kitchen-2")
        }),
        sendStatus = {},
      )
    )
    assertEquals("vm-kitchen-2", BridgeRepository.config.value.musePreferredVmId)

    // Invalid preferred_vm_id must be ignored without failing setup.
    manager.setPairingStateForTesting(PairingState.READY)
    assertTrue(
      manager.processProvisionV2(
        JSONObject().put("credentials", JSONObject().apply {
          put("access_token", "acc-2")
          put("refresh_token", "hatch_refresh:ref-2")
          put("api_url_v2", "https://api.muse.ai")
          put("noise_host", "hatch.metaaivm.com")
          put("preferred_vm_id", "bad id with spaces")
        }),
        sendStatus = {},
      )
    )
    assertEquals("", BridgeRepository.config.value.musePreferredVmId)

    // Wipe clears musePreferredVmId too.
    BridgeRepository.updateConfig(BridgeRepository.config.value.copy(musePreferredVmId = "vm-kitchen-2"))
    OwnerDataWiper.wipeMusePairingAndOwnerData(clearDeveloperSdkToken = false)
    assertEquals("", BridgeRepository.config.value.musePreferredVmId)
  }

  // ---- 10. VmWakeLimiter (upstream d2d33aff, 78178573) ----

  @Test
  fun vmWakeLimiterEnforcesStatusFilterFloorHoldsBackoffAndEpochReset() {
    assertTrue(VmWakeLimiter.isVmUnreachableStatus(502))
    assertTrue(VmWakeLimiter.isVmUnreachableStatus(503))
    assertTrue(VmWakeLimiter.isVmUnreachableStatus(504))
    assertFalse(VmWakeLimiter.isVmUnreachableStatus(500))
    assertFalse(VmWakeLimiter.isVmUnreachableStatus(403))

    var now = 1_760_000_000_000L
    val limiter = VmWakeLimiter(clockMs = { now }, jitterFactor = { 0.0 })

    // 30s per-pairing floor applies across VMs.
    assertTrue(limiter.canWake(1L, "vm-a"))
    limiter.markWakeStarted(1L, "vm-a")
    assertFalse(limiter.canWake(1L, "vm-b"))
    now += VmWakeLimiter.FLOOR_MS
    assertTrue(limiter.canWake(1L, "vm-b"))

    // 401/403/404 holds only that VM for 10m.
    limiter.recordResult(1L, "vm-a", 404)
    assertFalse(limiter.canWake(1L, "vm-a"))
    assertTrue(limiter.canWake(1L, "vm-b"))
    now += VmWakeLimiter.REFUSED_HOLD_MS
    assertTrue(limiter.canWake(1L, "vm-a"))

    // 429 exponential backoff without Retry-After (60s -> 120s), then 200 resets.
    limiter.recordResult(1L, "vm-b", 429)
    assertFalse(limiter.canWake(1L, "vm-b"))
    now += 59_000L
    assertFalse(limiter.canWake(1L, "vm-b"))
    now += 1_000L
    assertTrue(limiter.canWake(1L, "vm-b"))

    limiter.recordResult(1L, "vm-b", 429)
    now += 119_000L
    assertFalse(limiter.canWake(1L, "vm-b"))
    now += 1_000L
    assertTrue(limiter.canWake(1L, "vm-b"))

    // 503 with Retry-After delta-seconds.
    limiter.recordResult(1L, "vm-b", 503, retryAfterHeader = "45")
    now += 44_000L
    assertFalse(limiter.canWake(1L, "vm-b"))
    now += 1_000L
    assertTrue(limiter.canWake(1L, "vm-b"))

    // 200 clears streak and hold; pairing epoch change resets everything.
    limiter.recordResult(1L, "vm-b", 200)
    assertTrue(limiter.canWake(1L, "vm-b"))
    limiter.recordResult(1L, "vm-a", 403)
    assertFalse(limiter.canWake(1L, "vm-a"))
    assertTrue("New pairing epoch must reset wake holds", limiter.canWake(2L, "vm-a"))
    // Late result from old epoch must be ignored.
    limiter.recordResult(1L, "vm-a", 403)
    assertTrue(limiter.canWake(2L, "vm-a"))

    // HTTP-date Retry-After parses relative to Date header.
    val parsedDate = VmWakeLimiter.parseRetryAfterMs(
      retryAfter = "Wed, 21 Oct 2026 07:29:00 GMT",
      dateHeader = "Wed, 21 Oct 2026 07:28:00 GMT",
      nowMs = now,
    )
    assertEquals(60_000L, parsedDate)
  }

  // ---- 11. ControlDecoder.check() (8fe328bd) & MuseTurn assistant-msg- dedup (#807) ----

  @Test
  fun controlDecoderDeliversCompleteMessagesBeforeDeferredFramingError() {
    val decoder = ControlDecoder(maxMessage = 64)
    val good = """{"id":"ok-1"}""".toByteArray(Charsets.UTF_8)
    val goodFrame = NoiseTransport.encodeLengthPrefixedMessage(good)
    val oversizedHeader = byteArrayOf(0x00, 0x04, 0x00, 0x00) // 1024 > 64

    val messages = decoder.feed(goodFrame + oversizedHeader)
    assertEquals(1, messages.size)
    assertEquals("ok-1", messages[0].getString("id"))

    var threw = false
    try {
      decoder.check()
    } catch (_: IllegalArgumentException) {
      threw = true
    }
    assertTrue("check() must throw deferred framing error", threw)
    // Subsequent feed after consuming error works cleanly.
    val after = decoder.feed(goodFrame)
    assertEquals(1, after.size)
  }

  @Test
  fun museTurnDeduplicatesCanonicalAssistantMsgPrefixAndIgnoresBarePrefix() {
    assertEquals("r1", MuseTurn.bareMessageId("r1"))
    assertEquals("r1", MuseTurn.bareMessageId("assistant-msg-r1"))
    assertEquals("", MuseTurn.bareMessageId("assistant-msg-"))
    assertEquals("", MuseTurn.bareMessageId(""))

    val router = TurnRouter()
    val turn = MuseTurn()
    router.open(turn)
    router.acknowledged(turn, "note-1")
    router.add(ChatEvent.parse("""{"type":"event","event":"delta.message_start","payload":{"message_id":"r1","reply_to_message_id":"note-1"}}""")!!)
    router.add(ChatEvent.parse("""{"type":"event","event":"delta.text_append","payload":{"message_id":"r1","text":"Draft"}}""")!!)
    router.add(ChatEvent.parse("""{"type":"event","event":"message.assistant","payload":{"message_id":"assistant-msg-r1","reply_to_message_id":"note-1","display_text":"Final"}}""")!!)
    // Bare prefix alone must be ignored.
    router.add(ChatEvent.parse("""{"type":"event","event":"message.assistant","payload":{"message_id":"assistant-msg-","reply_to_message_id":"note-1","display_text":"Ignored"}}""")!!)

    assertEquals("Final", turn.text())
    assertTrue(turn.whole())
  }

  @Test
  fun vmWakeLimiterRejectsStalePairingEpochWithoutWipingHolds() {
    var now = 1_760_000_000_000L
    val limiter = VmWakeLimiter(clockMs = { now }, jitterFactor = { 0.0 })

    assertTrue(limiter.canWake(3L, "vm-b"))
    limiter.markWakeStarted(3L, "vm-b")
    limiter.recordResult(3L, "vm-b", 403)
    assertFalse(limiter.canWake(3L, "vm-b"))

    assertFalse("Stale epoch canWake must return false", limiter.canWake(1L, "vm-a"))
    limiter.markWakeStarted(1L, "vm-a")
    limiter.recordResult(1L, "vm-a", 200)

    assertFalse("Stale epoch must not wipe vm-b 403 hold or floor", limiter.canWake(3L, "vm-b"))
    now += VmWakeLimiter.FLOOR_MS
    assertFalse("vm-b 10m hold must still be active after floor elapses", limiter.canWake(3L, "vm-b"))
    assertTrue("vm-a should be wakeable under epoch 3 once floor elapses", limiter.canWake(3L, "vm-a"))
  }

  @Test
  fun lineBufferClearsBufferAfterOversizedLineError() {
    val buffer = LineBuffer(maxLine = 16)
    assertThrows(IllegalArgumentException::class.java) {
      buffer.feed("a".repeat(20).toByteArray(Charsets.UTF_8))
    }
    val lines = buffer.feed("{\"ok\":true}\n".toByteArray(Charsets.UTF_8))
    assertEquals(listOf("{\"ok\":true}"), lines)
  }
}
