package com.portal.pebblebridge.call.rtc

import android.util.Log
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Call media over ICE-lite: UDP with ICE-TCP (RFC 4571) fallback, SRTP, RTP, Opus 48 kHz mono,
 * and H.264 depacketization (matching upstream `linux/src/musegadget/rtc/media.py`).
 */
class RtcMediaSession(
  private val scope: CoroutineScope,
  private val offer: JoinOffer,
  private val answer: JoinAnswer,
  private val host: String,
  private val port: Int,
  private val onAudioPcm48: ((ByteArray) -> Unit)? = null,
  private val onVideoUnit: ((ByteArray, Pair<Int, Int>?) -> Unit)? = null,
  private val onLost: (() -> Unit)? = null,
) {
  companion object {
    private const val TAG = "RtcMediaSession"
    const val OPUS_PT = 111
    const val H264_PT = 127
    const val CLIENT_AUDIO_SSRC = 100L
    const val CLIENT_VIDEO_SSRC = 101L
    const val SERVER_AUDIO_SSRC = 200L
    const val SERVER_VIDEO_SSRC = 201L
    const val OPUS_SAMPLE_RATE = 48_000
    const val OPUS_FRAME_SAMPLES = 960 // 20 ms at 48 kHz
    const val OPUS_FRAME_BYTES = OPUS_FRAME_SAMPLES * 2
    private const val CHECK_INTERVAL_MS = 200L
    private const val CONSENT_INTERVAL_MS = 4_000L
    private const val CONSENT_TIMEOUT_MS = 30_000L
    private const val CHECK_RESPONSE_WINDOW_MS = 5_000L
    private val RANDOM = SecureRandom()
  }

  private interface MediaPath {
    val kind: String
    fun send(data: ByteArray)
    fun close()
  }

  private val srtp = SrtpSession(offer.srtpKey)
  private val username = "${answer.serverUfrag}:${offer.clientUfrag}"
  private val tieBreaker = RANDOM.nextLong()
  private val paths = java.util.Collections.synchronizedList(mutableListOf<MediaPath>())
  private val pendingChecks = ConcurrentHashMap<String, Pair<MediaPath, Long>>()
  private val selectedPath = AtomicReference<MediaPath?>(null)
  private val connected = CompletableDeferred<MediaPath>()
  private val closed = AtomicBoolean(false)
  private val tasks = java.util.Collections.synchronizedList(mutableListOf<Job>())

  private val h264 = H264Depacketizer()
  private val opusDecoder: OpusDecoder? = if (onAudioPcm48 != null) OpusDecoder(OPUS_SAMPLE_RATE, 1) else null
  private val opusEncoder: OpusEncoder = OpusEncoder(OPUS_SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
    bitrate = 32_000
  }
  private val encodeLock = Any()
  private val rxLock = Any()
  private val decodePcmShort = ShortArray(OPUS_FRAME_SAMPLES * 6) // up to 120 ms Opus frame
  private val encodeOpusBuf = ByteArray(1500)

  private var txSeq = RANDOM.nextInt(0x10000)
  private var txTs = RANDOM.nextInt().toLong() and 0xFFFFFFFFL
  private var lastAudioSeq: Int? = null
  private val lastPliAtMs = java.util.concurrent.atomic.AtomicLong(0L)
  private val stunSentCount = java.util.concurrent.atomic.AtomicInteger(0)
  private val stunRxCount = java.util.concurrent.atomic.AtomicInteger(0)
  @Volatile private var lastSocketError: String = ""
  private var videoDims: Pair<Int, Int>? = null
  @Volatile var lastConsentAtMs = System.currentTimeMillis()
    private set
  @Volatile var lastMediaAtMs = System.currentTimeMillis()
    private set
  @Volatile var transportName: String = ""
    private set

  suspend fun connect(timeoutMs: Long = 10_000L): String {
    val addrs = linkedSetOf<InetAddress>()
    if (answer.ipv4.isNotBlank()) runCatching { addrs.add(InetAddress.getByName(answer.ipv4)) }
    if (answer.ipv6.isNotBlank()) runCatching { addrs.add(InetAddress.getByName(answer.ipv6)) }
    runCatching { InetAddress.getAllByName(host).forEach { addrs.add(it) } }
    if (addrs.isEmpty()) throw IOException("Could not resolve media edge $host")

    for (addr in addrs) {
      tasks.add(scope.launch(Dispatchers.IO) { openUdp(addr) })
      tasks.add(scope.launch(Dispatchers.IO) { openTcp(addr) })
    }

    val checksJob = scope.launch(Dispatchers.IO) {
      while (isActive && !closed.get() && selectedPath.get() == null) {
        val snapshot = synchronized(paths) { paths.toList() }
        for (p in snapshot) {
          sendCheck(p, nominate = false)
        }
        delay(CHECK_INTERVAL_MS)
      }
    }

    val winner = try {
      withTimeoutOrNull(timeoutMs) { connected.await() }
    } finally {
      checksJob.cancel()
    }

    if (winner == null) {
      val pathSummary = synchronized(paths) { paths.joinToString(",") { it.kind }.ifBlank { "none" } }
      val addrSummary = addrs.joinToString(",") { it.hostAddress ?: it.toString() }
      val errPart = if (lastSocketError.isNotBlank()) ", err=$lastSocketError" else ""
      val diag = "addrs=[$addrSummary], paths=$pathSummary, sent=${stunSentCount.get()}, rx=${stunRxCount.get()}$errPart"
      Log.w(TAG, "ICE failed to $host:$port ($diag)")
      close()
      throw IOException("No ICE connectivity to $host:$port ($diag)")
    }

    synchronized(paths) {
      for (p in paths) {
        if (p !== winner) runCatching { p.close() }
      }
      paths.clear()
      paths.add(winner)
    }

    transportName = winner.kind
    val now = System.currentTimeMillis()
    lastConsentAtMs = now
    lastMediaAtMs = now
    sendCheck(winner, nominate = true)
    requestKeyframe()

    tasks.add(scope.launch(Dispatchers.IO) { consentLoop() })
    Log.i(TAG, "ICE media connected via $transportName")
    return transportName
  }

  private fun openUdp(addr: InetAddress) {
    val kind = if (addr is Inet6Address) "udp6" else "udp4"
    val socket = try {
      DatagramSocket()
    } catch (e: Exception) {
      lastSocketError = "$kind bind: ${e.javaClass.simpleName}: ${e.message}"
      Log.w(TAG, "openUdp($kind, $addr) failed: ${e.message}")
      return
    }
    val sendLock = Any()
    val path = object : MediaPath {
      override val kind: String = kind
      override fun send(data: ByteArray) {
        synchronized(sendLock) {
          try {
            socket.send(DatagramPacket(data, data.size, addr, port))
          } catch (e: Exception) {
            lastSocketError = "$kind send: ${e.javaClass.simpleName}: ${e.message}"
            Log.d(TAG, "UDP send($kind) failed: ${e.message}")
          }
        }
      }
      override fun close() {
        runCatching { socket.close() }
      }
    }
    val registered = synchronized(paths) {
      if (selectedPath.get() != null || closed.get()) {
        false
      } else {
        paths.add(path)
        true
      }
    }
    if (!registered) {
      path.close()
      return
    }
    val buf = ByteArray(2048)
    val pkt = DatagramPacket(buf, buf.size)
    try {
      while (!closed.get() && !socket.isClosed) {
        pkt.length = buf.size
        socket.receive(pkt)
        if (pkt.length > 0 && pkt.port == port && pkt.address == addr) {
          onPacket(path, buf.copyOfRange(0, pkt.length))
        }
      }
    } catch (e: Exception) {
      if (!closed.get()) {
        lastSocketError = "$kind rx: ${e.javaClass.simpleName}: ${e.message}"
        Log.d(TAG, "UDP receive($kind) ended: ${e.message}")
      }
    }
  }

  private fun openTcp(addr: InetAddress) {
    val kind = if (addr is Inet4Address) "tcp4" else "tcp6"
    val socket = try {
      Socket().apply {
        tcpNoDelay = true
        connect(InetSocketAddress(addr, port), 5_000)
      }
    } catch (e: Exception) {
      if (lastSocketError.isBlank()) {
        lastSocketError = "$kind connect: ${e.javaClass.simpleName}: ${e.message}"
      }
      Log.d(TAG, "openTcp($kind, $addr) failed: ${e.message}")
      return
    }
    val out = DataOutputStream(socket.getOutputStream())
    val input = DataInputStream(socket.getInputStream())
    val sendLock = Any()
    val path = object : MediaPath {
      override val kind: String = kind
      override fun send(data: ByteArray) {
        synchronized(sendLock) {
          try {
            out.writeShort(data.size)
            out.write(data)
            out.flush()
          } catch (e: Exception) {
            Log.d(TAG, "TCP send($kind) failed: ${e.message}")
          }
        }
      }
      override fun close() {
        runCatching { socket.close() }
      }
    }
    val registered = synchronized(paths) {
      if (selectedPath.get() != null || closed.get()) {
        false
      } else {
        paths.add(path)
        true
      }
    }
    if (!registered) {
      path.close()
      return
    }
    try {
      while (!closed.get() && !socket.isClosed) {
        val len = input.readUnsignedShort()
        val data = ByteArray(len)
        input.readFully(data)
        onPacket(path, data)
      }
    } catch (_: Exception) {
      if (selectedPath.get() === path && !closed.get()) {
        selectedPath.set(null)
        onLost?.invoke()
      }
    }
  }

  private fun sendCheck(path: MediaPath, nominate: Boolean) {
    val typePref = if (path.kind.startsWith("udp")) 110 else 90
    val priority = (typePref shl 24) or (0xFFFF shl 8) or 255
    val (packet, txid) = StunCodec.bindingRequest(username, offer.serverPwd, priority, tieBreaker, nominate)
    val key = txid.joinToString("") { "%02x".format(it) }
    pendingChecks[key] = path to System.currentTimeMillis()
    if (pendingChecks.size > 64) {
      pendingChecks.keys.firstOrNull()?.let { pendingChecks.remove(it) }
    }
    stunSentCount.incrementAndGet()
    path.send(packet)
  }

  private suspend fun consentLoop() {
    while (!closed.get()) {
      delay(CONSENT_INTERVAL_MS)
      val path = selectedPath.get()
      if (path == null || System.currentTimeMillis() - lastConsentAtMs > CONSENT_TIMEOUT_MS) {
        if (!closed.get()) onLost?.invoke()
        return
      }
      sendCheck(path, nominate = true)
    }
  }

  private fun onPacket(path: MediaPath, data: ByteArray) {
    if (StunCodec.isStun(data)) {
      stunRxCount.incrementAndGet()
      if (data.size < 20) return
      val txid = data.copyOfRange(8, 20)
      val key = txid.joinToString("") { "%02x".format(it) }
      val pending = pendingChecks[key] ?: return
      val now = System.currentTimeMillis()
      if (pending.first === path && now - pending.second <= CHECK_RESPONSE_WINDOW_MS &&
        StunCodec.parseResponse(data, txid, offer.serverPwd)
      ) {
        pendingChecks.remove(key)
        if (selectedPath.compareAndSet(null, path)) {
          connected.complete(path)
        }
        if (selectedPath.get() === path) {
          lastConsentAtMs = now
        }
      }
      return
    }
    if (selectedPath.get() !== path || data.size < 12) return
    if (RtpH264.isRtcp(data)) return

    val ssrc = ByteBuffer.wrap(data, 8, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    if (ssrc != SERVER_AUDIO_SSRC && ssrc != SERVER_VIDEO_SSRC) return

    val packet = try {
      RtpH264.parseRtp(srtp.unprotectRtp(data))
    } catch (_: Exception) {
      return
    }
    lastMediaAtMs = System.currentTimeMillis()

    synchronized(rxLock) {
      when (packet.payloadType) {
        OPUS_PT -> {
          val prev = lastAudioSeq
          if (prev != null && ((packet.seq - prev) and 0xFFFF) >= 0x8000) return
          lastAudioSeq = packet.seq
          val dec = opusDecoder ?: return
          val cb = onAudioPcm48 ?: return
          try {
            val samples = dec.decode(packet.payload, 0, packet.payload.size, decodePcmShort, 0, decodePcmShort.size, false)
            if (samples > 0) {
              val pcmBytes = ByteArray(samples * 2)
              ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(decodePcmShort, 0, samples)
              cb(pcmBytes)
            }
          } catch (_: Exception) {
            // Skip corrupted Opus frame
          }
        }
        H264_PT -> {
          val unit = h264.push(packet)
          if (h264.needsKeyframe) requestKeyframe()
          if (unit != null) {
            videoDims = RtpH264.spsDimensions(unit) ?: videoDims
            onVideoUnit?.invoke(unit, videoDims)
          }
        }
      }
    }
  }

  fun requestKeyframe() {
    if (closed.get()) return
    val path = selectedPath.get() ?: return
    val now = System.currentTimeMillis()
    val prev = lastPliAtMs.get()
    if (now - prev < 1_000L || !lastPliAtMs.compareAndSet(prev, now)) return
    scope.launch(Dispatchers.IO) {
      if (closed.get()) return@launch
      runCatching {
        val pli = srtp.protectRtcp(RtpH264.buildPli(CLIENT_VIDEO_SSRC, SERVER_VIDEO_SSRC))
        path.send(pli)
      }
    }
  }

  /** Encodes and sends one 20 ms frame (960 samples = 1920 bytes) of mono 48 kHz PCM16LE. */
  fun sendAudioPcm48(pcm48: ByteArray) {
    if (closed.get() || pcm48.size != OPUS_FRAME_BYTES) return
    val path = selectedPath.get() ?: return
    synchronized(encodeLock) {
      val samples = ShortArray(OPUS_FRAME_SAMPLES)
      ByteBuffer.wrap(pcm48).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
      val encodedLen = try {
        opusEncoder.encode(samples, 0, OPUS_FRAME_SAMPLES, encodeOpusBuf, 0, encodeOpusBuf.size)
      } catch (_: Exception) {
        return
      }
      if (encodedLen <= 0) return
      val rtp = RtpH264.buildRtp(
        payloadType = OPUS_PT,
        seq = txSeq,
        timestamp = txTs,
        ssrc = CLIENT_AUDIO_SSRC,
        payload = encodeOpusBuf.copyOfRange(0, encodedLen),
      )
      txSeq = (txSeq + 1) and 0xFFFF
      txTs = (txTs + OPUS_FRAME_SAMPLES) and 0xFFFFFFFFL
      runCatching { path.send(srtp.protectRtp(rtp)) }
    }
  }

  fun close() {
    if (!closed.compareAndSet(false, true)) return
    connected.cancel()
    synchronized(tasks) {
      tasks.forEach { it.cancel() }
      tasks.clear()
    }
    synchronized(paths) {
      paths.forEach { runCatching { it.close() } }
      paths.clear()
    }
    selectedPath.set(null)
  }
}
