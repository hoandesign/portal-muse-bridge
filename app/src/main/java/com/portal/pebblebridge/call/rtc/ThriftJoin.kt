package com.portal.pebblebridge.call.rtc

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class JoinOffer(
  val payload: ByteArray,
  val clientUfrag: String,
  val serverUfrag: String,
  val clientPwd: String,
  val serverPwd: String,
  val srtpKey: ByteArray,
  val clientSessionId: String,
  val transactionId: Int,
)

data class JoinAnswer(
  val serverUfrag: String,
  val status: Int?,
  val ipv4: String,
  val ipv6: String,
)

/**
 * Thrift Compact encoder/decoder for the media-only call JOIN offer and response
 * (matching upstream `linux/src/musegadget/rtc/join.py`).
 */
object ThriftJoin {
  const val AUDIO_TRACK_ASSISTANT = 1
  const val VIDEO_TRACK_ASSISTANT = 2
  const val VIDEO_TRACK_NONE = 8
  const val DTLS_ACTIVE = 1
  const val MAX_RESPONSE_BYTES = 16 * 1024
  private const val MAX_DEPTH = 8

  val ENDPOINT_TYPES: Map<String, Int> = mapOf("META_AI" to 2, "HATCH" to 8)

  private const val ICE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+/"
  private val random = SecureRandom()

  internal class CompactWriter {
    val out = ByteArrayOutputStream()
    private val lastStack = ArrayDeque<Int>().apply { addLast(0) }

    private fun varint(value: Long) {
      var n = value
      while (true) {
        val b = (n and 0x7FL).toInt()
        n = n ushr 7
        if (n != 0L) {
          out.write(b or 0x80)
        } else {
          out.write(b)
          return
        }
      }
    }

    private fun field(fid: Int, kind: Int) {
      val last = lastStack.last()
      val delta = fid - last
      if (delta in 1..15) {
        out.write((delta shl 4) or kind)
      } else {
        out.write(kind)
        val zigzag = ((fid.toLong() shl 1) xor (fid.toLong() shr 63)) and 0xFFFFL
        varint(zigzag)
      }
      lastStack[lastStack.lastIndex] = fid
    }

    fun i32(fid: Int, value: Int) {
      field(fid, 5)
      val zigzag = ((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL
      varint(zigzag)
    }

    fun boolean(fid: Int, value: Boolean) {
      field(fid, if (value) 1 else 2)
    }

    fun binary(fid: Int, value: ByteArray) {
      field(fid, 8)
      varint(value.size.toLong())
      out.write(value)
    }

    fun binary(fid: Int, value: String) = binary(fid, value.toByteArray(Charsets.UTF_8))

    fun beginStruct(fid: Int) {
      field(fid, 12)
      lastStack.addLast(0)
    }

    fun endStruct() {
      out.write(0)
      lastStack.removeLast()
    }

    fun endTopLevelStruct() {
      out.write(0)
      lastStack.clear()
      lastStack.addLast(0)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
  }

  internal class CompactReader(private val data: ByteArray) {
    private var pos = 0
    private var depth = 0

    private fun nextByte(): Int {
      if (pos >= data.size) throw IllegalArgumentException("truncated thrift message")
      return data[pos++].toInt() and 0xFF
    }

    private fun take(length: Int): ByteArray {
      if (length < 0 || pos + length > data.size) throw IllegalArgumentException("truncated thrift message")
      val slice = data.copyOfRange(pos, pos + length)
      pos += length
      return slice
    }

    private fun varint(): Long {
      var shift = 0
      var result = 0L
      while (shift < 64) {
        val b = nextByte()
        result = result or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return result
        shift += 7
      }
      throw IllegalArgumentException("thrift varint too long")
    }

    private fun checkCount(count: Int): Int {
      if (count < 0 || count > data.size - pos) {
        throw IllegalArgumentException("thrift container larger than its message")
      }
      return count
    }

    private fun enter() {
      depth++
      if (depth > MAX_DEPTH) throw IllegalArgumentException("thrift message nested too deeply")
    }

    fun readStruct(): Map<Int, Any?> {
      enter()
      val fields = HashMap<Int, Any?>()
      var last = 0
      while (true) {
        val header = nextByte()
        if (header == 0) {
          depth--
          return fields
        }
        val delta = header ushr 4
        val kind = header and 0x0F
        val fid = if (delta != 0) {
          last + delta
        } else {
          val raw = varint()
          ((raw ushr 1) xor -(raw and 1L)).toInt()
        }
        last = fid
        fields[fid] = readValue(kind, inContainer = false)
      }
    }

    private fun readValue(kind: Int, inContainer: Boolean): Any? = when (kind) {
      1, 2 -> if (inContainer) nextByte() == 1 else kind == 1
      3 -> nextByte()
      4, 5, 6 -> {
        val raw = varint()
        (raw ushr 1) xor -(raw and 1L)
      }
      7 -> {
        take(8)
        null
      }
      8 -> take(varint().toInt())
      9, 10 -> {
        val header = nextByte()
        var count = header ushr 4
        val elem = header and 0x0F
        if (count == 15) count = varint().toInt()
        val n = checkCount(count)
        enter()
        val items = List(n) { readValue(elem, inContainer = true) }
        depth--
        items
      }
      11 -> {
        val n = checkCount(varint().toInt())
        if (n == 0) {
          emptyMap<Any?, Any?>()
        } else {
          val kinds = nextByte()
          enter()
          val map = HashMap<Any?, Any?>(n)
          repeat(n) {
            val k = readValue(kinds ushr 4, inContainer = true)
            val v = readValue(kinds and 0x0F, inContainer = true)
            map[k] = v
          }
          depth--
          map
        }
      }
      12 -> readStruct()
      else -> throw IllegalArgumentException("unsupported thrift compact type $kind")
    }
  }

  private fun iceToken(length: Int): String = buildString(length) {
    repeat(length) { append(ICE_CHARS[random.nextInt(ICE_CHARS.length)]) }
  }

  /** Generates a self-signed P-256 ECDSA X.509 cert + PEMs + `sha-256 AA:BB...` fingerprint. */
  internal fun generateDtlsIdentity(): Triple<String, String, String> {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"), random)
    val kp = kpg.generateKeyPair()

    val serial = BigInteger(63, random).abs().max(BigInteger.ONE)
    val now = System.currentTimeMillis()
    val notBefore = Date(now - 86_400_000L)
    val notAfter = Date(now + 30L * 86_400_000L)

    // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    val sigAlgId = derSeq(derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
    // CN=musegadget (OID 2.5.4.3)
    val cnAttr = derSeq(
      derOid(byteArrayOf(0x55, 0x04, 0x03)),
      derTag(0x0C, "musegadget".toByteArray(Charsets.UTF_8)),
    )
    val name = derSeq(derTag(0x31, cnAttr))
    val validity = derSeq(derUtcTime(notBefore), derUtcTime(notAfter))
    val tbs = derSeq(
      derTag(0xA0, derInt(BigInteger.valueOf(2))), // v3
      derInt(serial),
      sigAlgId,
      name,
      validity,
      name,
      kp.public.encoded, // SubjectPublicKeyInfo already DER-encoded
    )

    val signer = Signature.getInstance("SHA256withECDSA")
    signer.initSign(kp.private, random)
    signer.update(tbs)
    val sigBytes = signer.sign()
    val certDer = derSeq(tbs, sigAlgId, derBitString(sigBytes))

    val keyPem = toPem("PRIVATE KEY", kp.private.encoded)
    val certPem = toPem("CERTIFICATE", certDer)
    val sha256 = MessageDigest.getInstance("SHA-256").digest(certDer)
    val fp = "sha-256 " + sha256.joinToString(":") { "%02X".format(it) }
    return Triple(keyPem, certPem, fp)
  }

  private fun toPem(label: String, der: ByteArray): String {
    val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
    return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
  }

  private fun derTag(tag: Int, content: ByteArray): ByteArray {
    val baos = ByteArrayOutputStream()
    baos.write(tag)
    val len = content.size
    when {
      len < 0x80 -> baos.write(len)
      len <= 0xFF -> {
        baos.write(0x81)
        baos.write(len)
      }
      else -> {
        baos.write(0x82)
        baos.write((len ushr 8) and 0xFF)
        baos.write(len and 0xFF)
      }
    }
    baos.write(content)
    return baos.toByteArray()
  }

  private fun derSeq(vararg parts: ByteArray): ByteArray {
    val baos = ByteArrayOutputStream()
    for (p in parts) baos.write(p)
    return derTag(0x30, baos.toByteArray())
  }

  private fun derOid(encodedOid: ByteArray): ByteArray = derTag(0x06, encodedOid)
  private fun derInt(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())
  private fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0) + bytes)

  private fun derUtcTime(date: Date): ByteArray {
    val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }
    return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
  }

  fun sessionParams(threadId: String?): ByteArray {
    val w = CompactWriter()
    w.i32(1, 0)
    w.binary(2, ByteArray(0))
    w.binary(3, ByteArray(0))
    if (!threadId.isNullOrBlank()) {
      w.binary(4, threadId)
    }
    w.endTopLevelStruct()
    return w.toByteArray()
  }

  fun buildJoin(
    threadId: String?,
    edgeHost: String,
    edgePort: Int,
    vipType: Int,
    video: Boolean,
  ): JoinOffer {
    val clientUfrag = iceToken(4)
    val serverUfrag = iceToken(16)
    val clientPwd = iceToken(24)
    val serverPwd = iceToken(24)
    val srtpKey = ByteArray(30).also { random.nextBytes(it) }
    val (_, _, clientFingerprint) = generateDtlsIdentity()
    val (serverKeyPem, serverCertPem, _) = generateDtlsIdentity()
    val clientSessionId = (1_000_000_000L + (random.nextLong().and(Long.MAX_VALUE) % 9_000_000_000L)).toString()
    val transactionId = 1 + random.nextInt(Int.MAX_VALUE - 1)

    val w = CompactWriter()
    w.binary(1, clientSessionId)
    w.i32(3, transactionId)
    w.endTopLevelStruct()

    w.beginStruct(1) // body.joinRequest
    w.binary(1, clientUfrag)
    w.binary(2, serverUfrag)
    w.beginStruct(3)
    w.binary(1, Base64.getEncoder().encode(srtpKey))
    w.binary(2, clientPwd)
    w.binary(3, serverPwd)
    w.binary(4, serverKeyPem)
    w.endStruct()
    w.binary(4, clientFingerprint)
    w.binary(5, serverCertPem)
    w.binary(6, "$edgeHost:$edgePort")
    val params = sessionParams(threadId)
    w.i32(8, DTLS_ACTIVE)
    w.i32(11, AUDIO_TRACK_ASSISTANT)
    w.i32(12, if (video) VIDEO_TRACK_ASSISTANT else VIDEO_TRACK_NONE)
    w.i32(13, vipType)
    w.boolean(14, false)
    w.binary(16, params)
    w.endStruct()
    w.endTopLevelStruct()

    return JoinOffer(
      payload = w.toByteArray(),
      clientUfrag = clientUfrag,
      serverUfrag = serverUfrag,
      clientPwd = clientPwd,
      serverPwd = serverPwd,
      srtpKey = srtpKey,
      clientSessionId = clientSessionId,
      transactionId = transactionId,
    )
  }

  @Suppress("UNCHECKED_CAST")
  fun parseJoinResponse(payload: ByteArray): JoinAnswer {
    if (payload.size > MAX_RESPONSE_BYTES) {
      throw IllegalArgumentException("JOIN response is too large")
    }
    val reader = CompactReader(payload)
    val header = reader.readStruct()
    val body = reader.readStruct()
    val answer = body[2] as? Map<Int, Any?>
      ?: throw IllegalArgumentException("JOIN response carried no joinResponse")

    fun text(fid: Int): String {
      val v = answer[fid] ?: return ""
      if (v !is ByteArray) throw IllegalArgumentException("malformed joinResponse")
      return String(v, Charsets.UTF_8)
    }

    val serverUfrag = text(1)
    if (serverUfrag.isEmpty()) throw IllegalArgumentException("JOIN response carried no server ufrag")
    val status = (header[4] as? Number)?.toInt()
    if (status != null && status != 200) {
      throw IllegalArgumentException("JOIN refused ($status)")
    }
    return JoinAnswer(
      serverUfrag = serverUfrag,
      status = status,
      ipv4 = text(2),
      ipv6 = text(3),
    )
  }
}
