package com.portal.pebblebridge.call.rtc

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SrtpException(message: String) : Exception(message)

/**
 * SRTP/SRTCP with AES_CM_128_HMAC_SHA1_80 (RFC 3711), keyed directly from the 30-byte master
 * key+salt carried in the call JOIN (matching upstream rtc/srtp.py).
 */
class SrtpSession(keySalt: ByteArray) {
  companion object {
    const val TAG_LEN = 10
    const val MASTER_KEY_LEN = 16
    const val MASTER_SALT_LEN = 14
    private const val MAX_STREAMS = 16

    fun rtpHeaderLen(packet: ByteArray): Int {
      if (packet.size < 12) throw SrtpException("short RTP packet")
      val b0 = packet[0].toInt() and 0xFF
      var length = 12 + 4 * (b0 and 0x0F)
      if ((b0 and 0x10) != 0) {
        if (packet.size < length + 4) throw SrtpException("short RTP extension")
        val extWords = ((packet[length + 2].toInt() and 0xFF) shl 8) or (packet[length + 3].toInt() and 0xFF)
        length += 4 + 4 * extWords
      }
      if (packet.size < length) throw SrtpException("short RTP header")
      return length
    }

    private fun toUnsignedBigInt(bytes: ByteArray): BigInteger = BigInteger(1, bytes)

    private fun bigIntTo16Bytes(value: BigInteger): ByteArray {
      val mask = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
      val raw = value.and(mask).toByteArray()
      val out = ByteArray(16)
      if (raw.size >= 16) {
        System.arraycopy(raw, raw.size - 16, out, 0, 16)
      } else {
        System.arraycopy(raw, 0, out, 16 - raw.size, raw.size)
      }
      return out
    }

    private fun aesCtrKeystream(key: ByteArray, iv: BigInteger, length: Int): ByteArray {
      if (length == 0) return ByteArray(0)
      val cipher = Cipher.getInstance("AES/CTR/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(bigIntTo16Bytes(iv)))
      return cipher.doFinal(ByteArray(length))
    }

    private fun xorBytes(data: ByteArray, stream: ByteArray): ByteArray {
      val out = ByteArray(data.size)
      for (i in data.indices) {
        out[i] = (data[i].toInt() xor stream[i].toInt()).toByte()
      }
      return out
    }

    private fun derive(masterKey: ByteArray, masterSalt: ByteArray, label: Int, length: Int): ByteArray {
      val x = toUnsignedBigInt(masterSalt).xor(BigInteger.valueOf(label.toLong()).shiftLeft(48))
      return aesCtrKeystream(masterKey, x.shiftLeft(16), length)
    }

    private fun u32(data: ByteArray, offset: Int): Long =
      ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL

    private fun u16(data: ByteArray, offset: Int): Int =
      ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun packU32(value: Long): ByteArray =
      ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()
  }

  private class Keys(masterKey: ByteArray, masterSalt: ByteArray, baseLabel: Int) {
    val enc: ByteArray = derive(masterKey, masterSalt, baseLabel, 16)
    val auth: ByteArray = derive(masterKey, masterSalt, baseLabel + 1, 20)
    val salt: BigInteger = toUnsignedBigInt(derive(masterKey, masterSalt, baseLabel + 2, 14))

    fun iv(ssrc: Long, index: Long): BigInteger =
      salt.shiftLeft(16)
        .xor(BigInteger.valueOf(ssrc and 0xFFFFFFFFL).shiftLeft(64))
        .xor(BigInteger.valueOf(index).shiftLeft(16))

    fun tag(data: ByteArray): ByteArray {
      val mac = Mac.getInstance("HmacSHA1")
      mac.init(SecretKeySpec(auth, "HmacSHA1"))
      return mac.doFinal(data).copyOfRange(0, TAG_LEN)
    }
  }

  private class ReplayWindow {
    private var top: Long? = null
    private var seen: Long = 0L

    fun check(index: Long) {
      val currentTop = top
      if (currentTop == null) {
        top = index
        seen = 1L
      } else if (index > currentTop) {
        val shift = index - currentTop
        seen = if (shift < 64L) (seen shl shift.toInt()) or 1L else 1L
        top = index
      } else {
        val behind = currentTop - index
        if (behind >= 64L || ((seen ushr behind.toInt()) and 1L) != 0L) {
          throw SrtpException("replayed or stale SRTP packet")
        }
        seen = seen or (1L shl behind.toInt())
      }
    }
  }

  private val rtpKeys: Keys
  private val rtcpKeys: Keys
  private val txRoc = HashMap<Long, Pair<Long, Int>>()
  private val rxRoc = HashMap<Long, Pair<Long, Int>>()
  private val txRtcpIndex = HashMap<Long, Long>()
  private val rxRtpWindows = HashMap<Long, ReplayWindow>()
  private val rxRtcpWindows = HashMap<Long, ReplayWindow>()
  private val lock = Any()

  init {
    if (keySalt.size != MASTER_KEY_LEN + MASTER_SALT_LEN) {
      throw SrtpException("SRTP master key+salt must be 30 bytes")
    }
    val key = keySalt.copyOfRange(0, MASTER_KEY_LEN)
    val salt = keySalt.copyOfRange(MASTER_KEY_LEN, MASTER_KEY_LEN + MASTER_SALT_LEN)
    rtpKeys = Keys(key, salt, 0)
    rtcpKeys = Keys(key, salt, 3)
  }

  private fun window(map: HashMap<Long, ReplayWindow>, ssrc: Long): ReplayWindow {
    return map[ssrc] ?: run {
      if (map.size >= MAX_STREAMS) throw SrtpException("too many SRTP streams")
      ReplayWindow().also { map[ssrc] = it }
    }
  }

  fun protectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
    val headerLen = rtpHeaderLen(packet)
    val ssrc = u32(packet, 8)
    val seq = u16(packet, 2)
    val (prevRoc, last) = txRoc[ssrc] ?: (0L to seq)
    var roc = prevRoc
    if (seq < last && last - seq > 0x8000) {
      roc = (roc + 1L) and 0xFFFFFFFFL
    }
    txRoc[ssrc] = roc to seq
    val index = (roc shl 16) or seq.toLong()
    val payload = packet.copyOfRange(headerLen, packet.size)
    val encryptedPayload = xorBytes(payload, aesCtrKeystream(rtpKeys.enc, rtpKeys.iv(ssrc, index), payload.size))
    val body = packet.copyOfRange(0, headerLen) + encryptedPayload
    body + rtpKeys.tag(body + packU32(roc))
  }

  fun unprotectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
    if (packet.size < 12 + TAG_LEN) throw SrtpException("short SRTP packet")
    val body = packet.copyOfRange(0, packet.size - TAG_LEN)
    val tag = packet.copyOfRange(packet.size - TAG_LEN, packet.size)
    val headerLen = rtpHeaderLen(body)
    val ssrc = u32(body, 8)
    val seq = u16(body, 2)
    val (roc, last) = rxRoc[ssrc] ?: (0L to seq)
    var guess = roc
    if (last < 0x8000) {
      if (seq - last > 0x8000) guess = (roc - 1L) and 0xFFFFFFFFL
    } else if (last - 0x8000 > seq) {
      guess = (roc + 1L) and 0xFFFFFFFFL
    }
    val expectedTag = rtpKeys.tag(body + packU32(guess))
    if (!MessageDigest.isEqual(expectedTag, tag)) {
      throw SrtpException("SRTP authentication failed")
    }
    val index = (guess shl 16) or seq.toLong()
    window(rxRtpWindows, ssrc).check(index)
    if ((guess == roc && seq > last) || guess == ((roc + 1L) and 0xFFFFFFFFL) || !rxRoc.containsKey(ssrc)) {
      rxRoc[ssrc] = guess to seq
    }
    val payload = body.copyOfRange(headerLen, body.size)
    val plainPayload = xorBytes(payload, aesCtrKeystream(rtpKeys.enc, rtpKeys.iv(ssrc, index), payload.size))
    body.copyOfRange(0, headerLen) + plainPayload
  }

  fun protectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
    if (packet.size < 8) throw SrtpException("short RTCP packet")
    val ssrc = u32(packet, 4)
    val index = ((txRtcpIndex[ssrc] ?: 0L) + 1L) and 0x7FFFFFFFL
    txRtcpIndex[ssrc] = index
    val payload = packet.copyOfRange(8, packet.size)
    val encryptedPayload = xorBytes(payload, aesCtrKeystream(rtcpKeys.enc, rtcpKeys.iv(ssrc, index), payload.size))
    val body = packet.copyOfRange(0, 8) + encryptedPayload + packU32(0x80000000L or index)
    body + rtcpKeys.tag(body)
  }

  fun unprotectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
    if (packet.size < 8 + 4 + TAG_LEN) throw SrtpException("short SRTCP packet")
    val bodyWithIdx = packet.copyOfRange(0, packet.size - TAG_LEN)
    val tag = packet.copyOfRange(packet.size - TAG_LEN, packet.size)
    if (!MessageDigest.isEqual(rtcpKeys.tag(bodyWithIdx), tag)) {
      throw SrtpException("SRTCP authentication failed")
    }
    val eIndex = u32(bodyWithIdx, bodyWithIdx.size - 4)
    val body = bodyWithIdx.copyOfRange(0, bodyWithIdx.size - 4)
    val index = eIndex and 0x7FFFFFFFL
    val ssrc = u32(body, 4)
    window(rxRtcpWindows, ssrc).check(index)
    if ((eIndex and 0x80000000L) == 0L) return body
    val payload = body.copyOfRange(8, body.size)
    val plainPayload = xorBytes(payload, aesCtrKeystream(rtcpKeys.enc, rtcpKeys.iv(ssrc, index), payload.size))
    body.copyOfRange(0, 8) + plainPayload
  }
}
