package com.portal.pebblebridge

import com.portal.pebblebridge.call.CallErrorFormatter
import com.portal.pebblebridge.call.LiveAudioIo
import com.portal.pebblebridge.call.LiveVoiceCall
import com.portal.pebblebridge.call.VoiceReplyGate
import com.portal.pebblebridge.call.rtc.H264Depacketizer
import com.portal.pebblebridge.call.rtc.RtpH264
import com.portal.pebblebridge.call.rtc.SrtpException
import com.portal.pebblebridge.call.rtc.SrtpSession
import com.portal.pebblebridge.call.rtc.StunCodec
import com.portal.pebblebridge.call.rtc.ThriftJoin
import com.portal.pebblebridge.muse.CipherState
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.NoiseServiceType
import com.portal.pebblebridge.muse.NoiseTransport
import com.portal.pebblebridge.muse.NoiseTransportFrame
import com.portal.pebblebridge.muse.ProtoWire
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCallProtocolTest {

  @Test
  fun gadgetApiControlStreamPinsServiceType6AndPathPerUpstream515() {
    assertEquals(6, NoiseServiceType.GADGET)
    assertEquals("/api/gadget/control", MuseLinkClient.CONTROL_PATH)
    assertEquals(6, MuseLinkClient.CONTROL_SERVICE)

    val key = ByteArray(32) { (it + 1).toByte() }
    val enc = NoiseTransport(CipherState().apply { initializeKey(key) }, CipherState().apply { initializeKey(key) })
    val decCipher = CipherState().apply { initializeKey(key) }

    val (sid, reqFrames) = enc.startStreamRequest("POST", MuseLinkClient.CONTROL_PATH, service = NoiseServiceType.GADGET)
    val plainReqFrame = decCipher.decryptWithAd(ByteArray(0), reqFrames.single())
    val noiseFrame = NoiseTransportFrame.decode(plainReqFrame)
    val (fNum, wType, nextOff) = ProtoWire.readKey(noiseFrame.payload, 0)
    assertEquals(1, fNum)
    assertEquals(ProtoWire.WIRE_VARINT, wType)
    val (wireService, _) = ProtoWire.readVarint(noiseFrame.payload, nextOff)
    assertEquals("Control stream request must carry ServiceType 6 on the wire", 6L, wireService)

    val chunkFrames = enc.encryptBodyChunk(sid, "hi".toByteArray(), service = NoiseServiceType.GADGET)
    val plainChunkFrame = decCipher.decryptWithAd(ByteArray(0), chunkFrames.single())
    val chunkNoiseFrame = NoiseTransportFrame.decode(plainChunkFrame)
    val (_, _, chunkOff) = ProtoWire.readKey(chunkNoiseFrame.payload, 0)
    val (chunkWireService, _) = ProtoWire.readVarint(chunkNoiseFrame.payload, chunkOff)
    assertEquals("Control stream body chunk must carry ServiceType 6 on the wire", 6L, chunkWireService)
  }

  @Test
  fun thriftJoinBuildAndParseResponseRoundtrip() {
    val offer = ThriftJoin.buildJoin(
      threadId = "thread-123",
      edgeHost = "edge.example.com",
      edgePort = 3478,
      vipType = ThriftJoin.ENDPOINT_TYPES.getValue("HATCH"),
      video = true,
    )
    assertEquals(4, offer.clientUfrag.length)
    assertEquals(16, offer.serverUfrag.length)
    assertEquals(24, offer.clientPwd.length)
    assertEquals(24, offer.serverPwd.length)
    assertEquals(30, offer.srtpKey.size)
    assertTrue(offer.payload.isNotEmpty())

    // Build a valid Thrift Compact JOIN response (header + body.joinResponse)
    val w = ThriftJoin.CompactWriter()
    w.i32(4, 200) // status = 200
    w.endTopLevelStruct()
    w.beginStruct(2) // body.joinResponse
    w.binary(1, "srv-ufrag-abcdef")
    w.binary(2, "203.0.113.10")
    w.binary(3, "2001:db8::10")
    w.endStruct()
    w.endTopLevelStruct()

    val ans = ThriftJoin.parseJoinResponse(w.toByteArray())
    assertEquals("srv-ufrag-abcdef", ans.serverUfrag)
    assertEquals(200, ans.status)
    assertEquals("203.0.113.10", ans.ipv4)
    assertEquals("2001:db8::10", ans.ipv6)

    // Refused status (403) must throw
    val refused = ThriftJoin.CompactWriter()
    refused.i32(4, 403)
    refused.endTopLevelStruct()
    refused.beginStruct(2)
    refused.binary(1, "ufrag")
    refused.endStruct()
    refused.endTopLevelStruct()
    assertThrows(IllegalArgumentException::class.java) {
      ThriftJoin.parseJoinResponse(refused.toByteArray())
    }
  }

  @Test
  fun stunBindingRequestAndAuthenticatedResponseVerification() {
    val pwd = "test-server-password-24"
    val (req, txid) = StunCodec.bindingRequest("srv:cli", pwd, 0x6EFFFF00, 42L, nominate = true)
    assertTrue(StunCodec.isStun(req))
    assertEquals(12, txid.size)

    // Build a valid Binding Success response signed with HMAC-SHA1
    val header = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
      putShort(StunCodec.BINDING_SUCCESS.toShort())
      putShort(24) // MESSAGE-INTEGRITY attribute length (4 + 20)
      putInt(StunCodec.MAGIC)
      put(txid)
    }.array()
    val mac = Mac.getInstance("HmacSHA1").apply {
      init(SecretKeySpec(pwd.toByteArray(), "HmacSHA1"))
    }.doFinal(header)
    val miAttr = byteArrayOf(0x00, 0x08, 0x00, 0x14) + mac
    val resp = header + miAttr

    assertTrue(StunCodec.parseResponse(resp, txid, pwd))
    assertFalse("Wrong password must fail verification", StunCodec.parseResponse(resp, txid, "wrong-pwd"))
    val tampered = resp.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
    assertFalse("Tampered HMAC must fail verification", StunCodec.parseResponse(tampered, txid, pwd))
  }

  @Test
  fun srtpRtpAndRtcpProtectUnprotectReplayAndRollover() {
    val keySalt = ByteArray(30) { (it * 7 + 3).toByte() }
    val sender = SrtpSession(keySalt)
    val receiver = SrtpSession(keySalt)

    // RTP round-trip across 16-bit sequence rollover (0xFFFE -> 0xFFFF -> 0x0000)
    for (seq in listOf(0xFFFE, 0xFFFF, 0x0000, 0x0001)) {
      val payload = "audio-frame-$seq".toByteArray()
      val rtp = RtpH264.buildRtp(111, seq, seq.toLong() * 960L, 200L, payload)
      val protectedPkt = sender.protectRtp(rtp)
      val plain = receiver.unprotectRtp(protectedPkt)
      assertArrayEquals(rtp, plain)
    }

    // Replay rejection
    val rtpReplay = RtpH264.buildRtp(111, 2, 1920L, 200L, "once".toByteArray())
    val protectedReplay = sender.protectRtp(rtpReplay)
    assertArrayEquals(rtpReplay, receiver.unprotectRtp(protectedReplay))
    assertThrows(SrtpException::class.java) {
      receiver.unprotectRtp(protectedReplay)
    }

    // Tampered tag rejection
    val rtp3 = RtpH264.buildRtp(111, 3, 2880L, 200L, "tamper".toByteArray())
    val badTag = sender.protectRtp(rtp3).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
    assertThrows(SrtpException::class.java) {
      receiver.unprotectRtp(badTag)
    }

    // SRTCP PLI round-trip
    val pli = RtpH264.buildPli(101L, 201L)
    val protectedPli = sender.protectRtcp(pli)
    assertArrayEquals(pli, receiver.unprotectRtcp(protectedPli))
  }

  @Test
  fun h264DepacketizerReassemblesStapAAndFuAAndDropsUntilIdr() {
    val dep = H264Depacketizer()
    assertTrue(dep.needsKeyframe)

    // Non-IDR frame before first keyframe is dropped
    val nonIdr = byteArrayOf(0x41, 0x01, 0x02) // NAL type 1
    assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 1, 9000L, 201L, nonIdr, marker = true))))
    assertTrue(dep.needsKeyframe)

    // STAP-A containing SPS (type 7) + PPS (type 8) + FU-A containing IDR (type 5)
    val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1E)
    val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
    val stapA = byteArrayOf(24) +
      byteArrayOf(0, sps.size.toByte()) + sps +
      byteArrayOf(0, pps.size.toByte()) + pps
    assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 2, 12000L, 201L, stapA, marker = false))))

    // FU-A start + end for IDR NAL (type 5, NRI 3 -> 0x65)
    val fuStart = byteArrayOf((0x60 or 28).toByte(), (0x80 or 5).toByte(), 0x11, 0x22)
    val fuEnd = byteArrayOf((0x60 or 28).toByte(), (0x40 or 5).toByte(), 0x33, 0x44)
    assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 3, 12000L, 201L, fuStart, marker = false))))
    val unit = dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 4, 12000L, 201L, fuEnd, marker = true)))
    assertNotNull(unit)
    assertFalse(dep.needsKeyframe)

    val nals = RtpH264.splitAnnexB(unit!!)
    assertEquals(3, nals.size)
    assertArrayEquals(sps, nals[0])
    assertArrayEquals(pps, nals[1])
    assertArrayEquals(byteArrayOf(0x65, 0x11, 0x22, 0x33, 0x44), nals[2])

    // Sequence gap triggers keyframe requirement
    assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 99, 15000L, 201L, nonIdr, marker = true))))
    assertTrue(dep.needsKeyframe)
  }

  @Test
  fun concentusOpus48kMonoRoundtrip() {
    val encoder = OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_VOIP)
    val decoder = OpusDecoder(48_000, 1)
    val input = ShortArray(960) { i -> (kotlin.math.sin(i * 0.05) * 8000).toInt().toShort() }
    val encoded = ByteArray(1500)
    val encodedLen = encoder.encode(input, 0, 960, encoded, 0, encoded.size)
    assertTrue("Opus must produce non-empty frame", encodedLen > 0)

    val decoded = ShortArray(960)
    val decodedSamples = decoder.decode(encoded, 0, encodedLen, decoded, 0, 960, false)
    assertEquals(960, decodedSamples)
  }

  @Test
  fun liveVoiceCallAudioFromEventValidatesFormatAndExtractsPcm() {
    val samplePcm = ByteArray(1920) { (it and 0x7F).toByte() }
    val b64 = Base64.getEncoder().encodeToString(samplePcm)

    val cav = JSONObject().apply {
      put("type", "continuous_audio_video.delta")
      put("audio_delta", JSONObject().apply {
        put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
        put("num_channels", 1)
        put("audio_frames", b64)
      })
    }
    assertArrayEquals(samplePcm, LiveVoiceCall.audioFromEvent(cav))

    val outDelta = JSONObject().put("type", "response.output_audio.delta").put("delta", b64)
    assertArrayEquals(samplePcm, LiveVoiceCall.audioFromEvent(outDelta))

    val wrongRate = JSONObject().apply {
      put("type", "continuous_audio_video.delta")
      put("audio_delta", JSONObject().apply {
        put("format", JSONObject().put("type", "audio/pcm").put("rate", 16000))
        put("audio_frames", b64)
      })
    }
    assertThrows(IllegalArgumentException::class.java) {
      LiveVoiceCall.audioFromEvent(wrongRate)
    }

    assertNull(LiveVoiceCall.audioFromEvent(JSONObject().put("type", "response.created")))
    assertTrue(LiveAudioIo.pcmRms(samplePcm) > 0.0)
  }

  @Test
  fun dtlsIdentityProducesValidSelfSignedX509Cert() {
    val (keyPem, certPem, fingerprint) = ThriftJoin.generateDtlsIdentity()
    assertTrue(keyPem.startsWith("-----BEGIN PRIVATE KEY-----"))
    assertTrue(certPem.startsWith("-----BEGIN CERTIFICATE-----"))
    assertTrue(fingerprint.startsWith("sha-256 "))

    val cf = java.security.cert.CertificateFactory.getInstance("X.509")
    val cert = cf.generateCertificate(certPem.byteInputStream()) as java.security.cert.X509Certificate
    // Cryptographically verifies our hand-rolled DER X.509 signature!
    cert.verify(cert.publicKey)
    assertEquals("CN=musegadget", cert.subjectX500Principal.name)
  }

  @Test
  fun spsDimensionsParsesRealMuseSpsAndRejectsMalformed() {
    // Real 448x768 Constrained Baseline SPS from a Muse video call (upstream rtc_fake_edge.py)
    val sps448x768 = byteArrayOf(
      0x67, 0x42, 0xC0.toByte(), 0x29, 0x8C.toByte(), 0x64, 0x87.toByte(),
      0x01, 0x84.toByte(), 0x80.toByte(), 0x78, 0x44, 0x23, 0x24,
    )
    val dims = RtpH264.spsDimensions(RtpH264.START_CODE + sps448x768)
    assertEquals(448 to 768, dims)

    // Malformed / truncated SPS with all-zero Exp-Golomb payload must safely return null
    val malformed = byteArrayOf(0x67, 0x42, 0x00, 0x1E, 0x00, 0x00, 0x00, 0x00)
    assertNull(RtpH264.spsDimensions(RtpH264.START_CODE + malformed))
  }

  @Test
  fun halfDuplexPlaybackEndDoesNotAccumulateSettleDrift() {
    val t0 = 10_000L
    var endMs = 0L
    // 50 rapid 20 ms Opus frames (= 1000 ms of speech) arriving at t0
    repeat(50) {
      endMs = LiveVoiceCall.advancePlaybackEndMs(endMs, t0, 20L)
    }
    assertEquals("50 x 20ms frames must advance playback tail by exactly 1000ms (no SETTLE drift)", t0 + 1_000L, endMs)
  }

  @Test
  fun callAdmissionsOmitMcuWearableDeviceClassPerUpstream580And587() {
    val voiceWithThread = LiveVoiceCall.buildCallStartMessage(
      callId = "call-1",
      deviceId = "gadget-e1890c",
      threadId = "thread-42",
    )
    assertFalse("Voice call start must not include device class", voiceWithThread.has("device"))
    assertEquals("hatch.voice.call.start", voiceWithThread.getString("type"))
    assertEquals("call-1", voiceWithThread.getString("call_id"))
    assertEquals("gadget-e1890c", voiceWithThread.getString("device_id"))
    assertEquals("audio", voiceWithThread.getString("call_media_type"))
    assertFalse(voiceWithThread.getBoolean("proactive_greeting_enabled"))
    assertEquals("thread-42", voiceWithThread.getString("thread_id"))

    val voiceMain = LiveVoiceCall.buildCallStartMessage("call-2", "homelink-112233", "   ")
    assertFalse(voiceMain.has("device"))
    assertFalse(voiceMain.has("thread_id"))

    val videoJoin = com.portal.pebblebridge.call.LiveVideoCall.buildJoinBody(
      payloadB64 = "AQID",
      callId = "vcall-1",
      deviceId = "gadget-e1890c",
      enableMediaToCosmos = true,
      threadId = "thread-99",
    )
    assertFalse("Video call join must not include device class", videoJoin.has("device"))
    assertEquals("AQID", videoJoin.getString("payload_b64"))
    assertEquals("vcall-1", videoJoin.getString("call_id"))
    assertEquals("video", videoJoin.getString("call_media_type"))
    assertEquals("gadget-e1890c", videoJoin.getString("device_id"))
    assertFalse(videoJoin.getBoolean("proactive_greeting_enabled"))
    assertTrue(videoJoin.getBoolean("enable_media_to_cosmos"))
    assertEquals("thread-99", videoJoin.getString("thread_id"))
  }

  @Test
  fun gadgetCallStartMessageIsStrictFourFieldObjectPerUpstream879And882() {
    val start = LiveVoiceCall.buildGadgetCallStartMessage("call-abc")
    assertEquals(
      setOf("type", "call_id", "call_media_type", "proactive_greeting_enabled"),
      start.keys().asSequence().toSet(),
    )
    assertEquals("hatch.voice.call.start", start.getString("type"))
    assertEquals("call-abc", start.getString("call_id"))
    assertEquals("audio", start.getString("call_media_type"))
    assertFalse(start.getBoolean("proactive_greeting_enabled"))
    assertFalse(start.has("device_id"))
    assertFalse(start.has("thread_id"))
    assertFalse(start.has("screen"))
    assertFalse(start.has("device"))
  }

  @Test
  fun callErrorFormatterHandlesStructuredAndMalformedPayloads() {
    val gateBody = """{"ok":false,"error":{"code":"not_found","message":"Not found","reason":"voice_gate_denied"}}"""
    assertTrue(CallErrorFormatter.isVoiceGateDenied(404, gateBody))
    assertFalse(CallErrorFormatter.isVoiceGateDenied(404, """{"ok":false,"error":{"code":"not_found"}}"""))
    assertFalse(CallErrorFormatter.isVoiceGateDenied(500, gateBody))
    val gateMsg = CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 404, gateBody)
    assertTrue(gateMsg.contains("voice_gate_denied"))
    assertTrue(gateMsg.contains("official Muse app"))

    val backendBody = """{"ok":false,"error":{"type":"backend_unavailable","message":"secret detail"}}"""
    val backendMsg = CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 503, backendBody)
    assertTrue(backendMsg.contains("backend_unavailable"))
    assertFalse(backendMsg.contains("secret detail"))

    val admBody = """{"ok":false,"error":{"code":"realtime_admission_required"}}"""
    assertTrue(CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 400, admBody).contains("realtime_admission_required"))
    assertTrue(CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 401, "").contains("401"))
    assertTrue(CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 403, "{bad json").contains("403"))
    assertTrue(CallErrorFormatter.formatHttpError("/voice/realtime", 500, "not-json").contains("not-json"))

    assertTrue(CallErrorFormatter.formatStreamError("session_dead", "", "").contains("session_dead"))
    assertTrue(CallErrorFormatter.formatStreamError("", "backend_unavailable", "").contains("backend_unavailable"))
    assertTrue(CallErrorFormatter.formatStreamError("", "", "voice_gate_denied").contains("voice_gate_denied"))
    assertTrue(CallErrorFormatter.formatStreamError("", "", "").contains("unknown"))
  }

  @Test
  fun callErrorFormatterHidesJsonMessageAndSanitizesStructuredFields() {
    val msgOnlyJson = """{"ok":false,"error":{"message":"Bearer super-secret-token"}}"""
    val msgOnlyOut = CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 500, msgOnlyJson)
    assertFalse("Must not echo raw JSON error.message: $msgOnlyOut", msgOnlyOut.contains("super-secret-token"))

    val bareMsgJson = """{"error":{"message":"private-stack-trace"}}"""
    val bareMsgOut = CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 502, bareMsgJson)
    assertFalse("Must not echo bare JSON error.message: $bareMsgOut", bareMsgOut.contains("private-stack-trace"))

    val dirtyHttpJson = JSONObject()
      .put("ok", false)
      .put(
        "error",
        JSONObject()
          .put("reason", "bad_reason\r\nFAKE_REASON")
          .put("code", "bad_code\r\nFAKE_" + "A".repeat(400))
          .put("type", "bad_type\nFAKE_TYPE"),
      )
      .toString()
    val dirtyHttpOut = CallErrorFormatter.formatHttpError("/api/gadget/voice/calls", 500, dirtyHttpJson)
    assertFalse("HTTP error must strip CR/LF: $dirtyHttpOut", dirtyHttpOut.contains('\r') || dirtyHttpOut.contains('\n'))
    assertTrue("HTTP error must bound length (got ${dirtyHttpOut.length})", dirtyHttpOut.length <= 240)

    val dirtyStreamOut = CallErrorFormatter.formatStreamError(
      code = "bad_code\r\nINJECTED_" + "B".repeat(400),
      type = "bad_type\nX",
      reason = "bad_reason\rY",
    )
    assertFalse("Stream error must strip CR/LF: $dirtyStreamOut", dirtyStreamOut.contains('\r') || dirtyStreamOut.contains('\n'))
    assertTrue("Stream error must bound length (got ${dirtyStreamOut.length})", dirtyStreamOut.length <= 240)
  }

  @Test
  fun voiceReplyGateFencesStaleProvidersHoldsPendingTurnsAndTracksWords() {
    val gate = VoiceReplyGate()
    fun cav(id: String) = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", id)

    // Before interruption, audio and words play.
    assertEquals(VoiceReplyGate.Verdict.PLAY, gate.audio(cav("p-old")))
    assertEquals(VoiceReplyGate.Verdict.PLAY, gate.words())

    // speech_started interrupts old provider and holds waiting audio for caller item u1.
    gate.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u1"))
    val flags = gate.takeFlush()
    assertTrue(flags.flushPlaying)
    assertTrue(flags.flushWaiting)
    assertTrue(gate.holding)
    assertEquals(VoiceReplyGate.Verdict.DROP, gate.audio(cav("p-old")))
    assertEquals(VoiceReplyGate.Verdict.HOLD, gate.audio(cav("p-new")))
    assertEquals(VoiceReplyGate.Verdict.DROP, gate.words())

    // response.created lifts word fence and links words to subsequent provider p-new (still WAITING).
    gate.event(JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "r-new")))
    assertEquals("r-new", gate.openResponse)
    assertEquals(VoiceReplyGate.Verdict.HOLD, gate.words())

    // Matching turn_started confirms u1, promoting p-new and its words to PLAY.
    gate.event(
      JSONObject()
        .put("type", "hatch.voice.turn_started")
        .put("item_id", "u1")
        .put("submission_message_id", "sub-1"),
    )
    assertFalse(gate.holding)
    assertEquals(VoiceReplyGate.Verdict.PLAY, gate.audio(cav("p-new")))
    assertEquals(VoiceReplyGate.Verdict.PLAY, gate.words())

    // A foreign turn_started on a new speech item blocks waiting audio.
    gate.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u2"))
    assertEquals(VoiceReplyGate.Verdict.HOLD, gate.audio(cav("p-u2")))
    gate.event(
      JSONObject()
        .put("type", "hatch.voice.turn_started")
        .put("item_id", "foreign")
        .put("submission_message_id", "sub-2"),
    )
    assertEquals(VoiceReplyGate.Verdict.DROP, gate.audio(cav("p-u2")))
    assertTrue(gate.takeFlush().flushWaiting)

    // input_suppressed drops the current caller item.
    gate.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u3"))
    assertTrue(gate.holding)
    gate.event(JSONObject().put("type", "hatch.voice.input_suppressed").put("item_id", "u3"))
    assertNull(gate.item)
    assertEquals(VoiceReplyGate.Verdict.DROP, gate.audio(cav("p-u3")))

    // MAX_IDS cap is enforced.
    val capped = VoiceReplyGate()
    for (i in 0 until VoiceReplyGate.MAX_IDS) {
      assertEquals(VoiceReplyGate.Verdict.PLAY, capped.audio(cav("cap-$i")))
    }
    assertThrows(IllegalStateException::class.java) {
      capped.audio(cav("cap-overflow"))
    }
  }

  @Test
  fun rtpParseValidatesCsrcExtensionAndPaddingPerUpstream927() {
    fun pkt(flags: Int, tail: ByteArray = ByteArray(0)): ByteArray =
      ByteBuffer.allocate(12 + tail.size).order(ByteOrder.BIG_ENDIAN).apply {
        put((0x80 or flags).toByte())
        put(111.toByte())
        putShort(1)
        putInt(2)
        putInt(200)
        put(tail)
      }.array()

    val malformed = listOf(
      pkt(0x01), // missing CSRC
      pkt(0x10), // missing extension header
      pkt(0x10, byteArrayOf(0x12, 0x34, 0x00)), // truncated extension header
      pkt(0x10, byteArrayOf(0x12, 0x34, 0x00, 0x01)), // missing extension data
      pkt(0x20, byteArrayOf('x'.code.toByte(), 0x00)), // zero padding count
      pkt(0x20), // no room for padding count
      pkt(0x20, byteArrayOf('x'.code.toByte(), 0x03)), // padding extends into header
    )
    for (bad in malformed) {
      assertThrows(IllegalArgumentException::class.java) { RtpH264.parseRtp(bad) }
    }

    val csrc = byteArrayOf(0, 0, 0, 42)
    val ext = byteArrayOf(0x12, 0x34, 0x00, 0x01, 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte())
    val valid = RtpH264.parseRtp(pkt(0x31, csrc + ext + "voice".toByteArray() + byteArrayOf(0, 2)))
    assertEquals(111, valid.payloadType)
    assertArrayEquals("voice".toByteArray(), valid.payload)
    assertEquals(0, RtpH264.parseRtp(pkt(0x20, byteArrayOf(1))).payload.size)
    assertArrayEquals("x".toByteArray(), RtpH264.parseRtp(pkt(0x10, byteArrayOf(0x12, 0x34, 0, 0, 'x'.code.toByte()))).payload)
  }

  @Test
  fun malformedStapADiscardsEntireAccessUnitAndResyncsPerUpstream926() {
    val idr = byteArrayOf(0x65, 0x11, 0x22)
    val nonIdr = byteArrayOf(0x41, 0x33)
    val malformedStapA = listOf(
      byteArrayOf(24), // no aggregated NAL
      byteArrayOf(24, 0, 0), // zero-length NAL
      byteArrayOf(24, 0, 4, 'x'.code.toByte()), // truncated NAL
      byteArrayOf(24, 0), // truncated length
      byteArrayOf(24, 0, 2, 0x65, 'x'.code.toByte(), 0, 4, 'y'.code.toByte()), // valid then truncated
    )
    for (bad in malformedStapA) {
      val dep = H264Depacketizer()
      assertArrayEquals(RtpH264.START_CODE + idr, dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 1, 1000L, 201L, idr, marker = true))))
      assertFalse(dep.needsKeyframe)
      assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 2, 2000L, 201L, nonIdr, marker = false))))
      assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 3, 2000L, 201L, bad, marker = true))))
      assertTrue(dep.needsKeyframe)
      assertNull(dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 4, 3000L, 201L, nonIdr, marker = true))))
      assertArrayEquals(RtpH264.START_CODE + idr, dep.push(RtpH264.parseRtp(RtpH264.buildRtp(127, 5, 4000L, 201L, idr, marker = true))))
      assertFalse(dep.needsKeyframe)
    }
  }
}
