package com.portal.pebblebridge.call.rtc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Minimal STUN for ICE-lite connectivity checks and consent (RFC 5389/8445), matching upstream rtc/stun.py. */
object StunCodec {
  const val MAGIC = 0x2112A442
  const val BINDING_REQUEST = 0x0001
  const val BINDING_SUCCESS = 0x0101

  private const val USERNAME = 0x0006
  private const val MESSAGE_INTEGRITY = 0x0008
  private const val PRIORITY = 0x0024
  private const val USE_CANDIDATE = 0x0025
  private const val FINGERPRINT = 0x8028
  private const val ICE_CONTROLLING = 0x802A
  private const val FINGERPRINT_XOR = 0x5354554E

  private val random = SecureRandom()

  fun isStun(data: ByteArray): Boolean {
    if (data.size < 20) return false
    val first = data[0].toInt() and 0xFF
    if (first >= 2) return false
    val cookie = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.BIG_ENDIAN).int
    return cookie == MAGIC
  }

  private fun attr(kind: Int, value: ByteArray): ByteArray {
    val pad = (4 - value.size % 4) % 4
    val out = ByteArray(4 + value.size + pad)
    out[0] = ((kind ushr 8) and 0xFF).toByte()
    out[1] = (kind and 0xFF).toByte()
    out[2] = ((value.size ushr 8) and 0xFF).toByte()
    out[3] = (value.size and 0xFF).toByte()
    System.arraycopy(value, 0, out, 4, value.size)
    return out
  }

  private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(key, "HmacSHA1"))
    return mac.doFinal(data)
  }

  private fun stunHeader(kind: Int, length: Int, txid: ByteArray): ByteArray {
    val buf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
    buf.putShort(kind.toShort())
    buf.putShort(length.toShort())
    buf.putInt(MAGIC)
    buf.put(txid, 0, 12)
    return buf.array()
  }

  /** Returns `(packet, txid)` for an ICE controlling Binding Request. */
  fun bindingRequest(
    username: String,
    password: String,
    priority: Int,
    tieBreaker: Long,
    nominate: Boolean = true,
  ): Pair<ByteArray, ByteArray> {
    val txid = ByteArray(12).also { random.nextBytes(it) }
    val prioBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(priority).array()
    val tieBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(tieBreaker).array()

    var attrs = attr(USERNAME, username.toByteArray(Charsets.UTF_8)) +
      attr(PRIORITY, prioBytes) +
      attr(ICE_CONTROLLING, tieBytes) +
      if (nominate) attr(USE_CANDIDATE, ByteArray(0)) else ByteArray(0)

    val preIntegrityHeader = stunHeader(BINDING_REQUEST, attrs.size + 24, txid)
    val integrity = hmacSha1(password.toByteArray(Charsets.UTF_8), preIntegrityHeader + attrs)
    attrs += attr(MESSAGE_INTEGRITY, integrity)

    val finalHeader = stunHeader(BINDING_REQUEST, attrs.size + 8, txid)
    val crc = CRC32().apply {
      update(finalHeader)
      update(attrs)
    }.value.toInt() xor FINGERPRINT_XOR
    val fpBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
    attrs += attr(FINGERPRINT, fpBytes)

    return Pair(finalHeader + attrs, txid)
  }

  /** Returns `true` for an authenticated Binding Success Response matching [txid]. */
  fun parseResponse(data: ByteArray, txid: ByteArray, password: String): Boolean {
    if (!isStun(data) || txid.size != 12) return false
    for (i in 0 until 12) {
      if (data[8 + i] != txid[i]) return false
    }
    val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    val kind = bb.short.toInt() and 0xFFFF
    val length = bb.short.toInt() and 0xFFFF
    if (kind != BINDING_SUCCESS || data.size < 20 + length) return false

    var offset = 20
    val end = 20 + length
    while (offset + 4 <= end) {
      val attrKind = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
      val attrLen = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
      if (attrKind == MESSAGE_INTEGRITY) {
        if (attrLen != 20 || offset + 24 > end) return false
        val prefix = data.copyOfRange(0, offset)
        val adjustedLen = offset - 20 + 24
        prefix[2] = ((adjustedLen ushr 8) and 0xFF).toByte()
        prefix[3] = (adjustedLen and 0xFF).toByte()
        val expected = hmacSha1(password.toByteArray(Charsets.UTF_8), prefix)
        val actual = data.copyOfRange(offset + 4, offset + 24)
        return MessageDigest.isEqual(expected, actual)
      }
      val padded = attrLen + (4 - attrLen % 4) % 4
      offset += 4 + padded
    }
    return false
  }
}
