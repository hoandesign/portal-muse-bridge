package com.portal.pebblebridge.call.rtc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class RtpPacket(
  val payloadType: Int,
  val marker: Boolean,
  val seq: Int,
  val timestamp: Long,
  val ssrc: Long,
  val payload: ByteArray,
)

/** RTP parsing/building, RTCP PLI, RFC 6184 H.264 depacketizer, and SPS dimension parser (matching upstream rtc/rtp.py). */
object RtpH264 {
  val START_CODE = byteArrayOf(0, 0, 0, 1)
  const val MAX_UNIT_BYTES = 2 * 1024 * 1024
  const val MAX_UNIT_NALS = 256

  fun isRtcp(data: ByteArray): Boolean {
    if (data.size < 8) return false
    val pt = data[1].toInt() and 0xFF
    return pt in 192..223
  }

  fun parseRtp(data: ByteArray): RtpPacket {
    if (data.size < 12 || ((data[0].toInt() and 0xFF) ushr 6) != 2) {
      throw IllegalArgumentException("not RTP")
    }
    val b0 = data[0].toInt() and 0xFF
    var offset = 12 + 4 * (b0 and 0x0F)
    if (offset > data.size) throw IllegalArgumentException("bad RTP lengths")
    if ((b0 and 0x10) != 0) {
      if (offset + 4 > data.size) throw IllegalArgumentException("bad RTP extension")
      val extWords = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
      offset += 4 + 4 * extWords
      if (offset > data.size) throw IllegalArgumentException("bad RTP extension")
    }
    var end = data.size
    if ((b0 and 0x20) != 0) {
      if (offset >= data.size) throw IllegalArgumentException("missing RTP padding count")
      val pad = data.last().toInt() and 0xFF
      if (pad == 0 || offset > data.size - pad) throw IllegalArgumentException("bad RTP padding")
      end = data.size - pad
    }
    val bb = ByteBuffer.wrap(data, 2, 10).order(ByteOrder.BIG_ENDIAN)
    val seq = bb.short.toInt() and 0xFFFF
    val ts = bb.int.toLong() and 0xFFFFFFFFL
    val ssrc = bb.int.toLong() and 0xFFFFFFFFL
    val b1 = data[1].toInt() and 0xFF
    return RtpPacket(
      payloadType = b1 and 0x7F,
      marker = (b1 and 0x80) != 0,
      seq = seq,
      timestamp = ts,
      ssrc = ssrc,
      payload = data.copyOfRange(offset, end),
    )
  }

  fun buildRtp(
    payloadType: Int,
    seq: Int,
    timestamp: Long,
    ssrc: Long,
    payload: ByteArray,
    marker: Boolean = false,
  ): ByteArray {
    val out = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.BIG_ENDIAN)
    out.put(0x80.toByte())
    out.put(((payloadType and 0x7F) or if (marker) 0x80 else 0).toByte())
    out.putShort((seq and 0xFFFF).toShort())
    out.putInt((timestamp and 0xFFFFFFFFL).toInt())
    out.putInt((ssrc and 0xFFFFFFFFL).toInt())
    out.put(payload)
    return out.array()
  }

  fun buildPli(senderSsrc: Long, mediaSsrc: Long): ByteArray {
    val out = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
    out.put(0x81.toByte())
    out.put(206.toByte())
    out.putShort(2)
    out.putInt((senderSsrc and 0xFFFFFFFFL).toInt())
    out.putInt((mediaSsrc and 0xFFFFFFFFL).toInt())
    return out.array()
  }

  /** Extracts `(width, height)` from the first SPS NAL (type 7) inside an Annex-B access unit. */
  fun spsDimensions(accessUnit: ByteArray): Pair<Int, Int>? {
    val nals = splitAnnexB(accessUnit)
    for (nal in nals) {
      if (nal.isNotEmpty() && (nal[0].toInt() and 0x1F) == 7) {
        return runCatching { parseSps(nal.copyOfRange(1, nal.size)) }.getOrNull()
      }
    }
    return null
  }

  fun splitAnnexB(data: ByteArray): List<ByteArray> {
    val out = mutableListOf<ByteArray>()
    var i = 0
    var start = -1
    while (i <= data.size - 4) {
      if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
        if (start >= 0 && i > start) {
          out.add(data.copyOfRange(start, i))
        }
        i += 4
        start = i
      } else {
        i++
      }
    }
    if (start >= 0 && start < data.size) {
      out.add(data.copyOfRange(start, data.size))
    }
    return out
  }

  private class BitReader(raw: ByteArray) {
    private val data: ByteArray
    private var pos = 0

    init {
      // Remove emulation prevention bytes (0x00 0x00 0x03 -> 0x00 0x00)
      val baos = ByteArrayOutputStream(raw.size)
      var i = 0
      while (i < raw.size) {
        if (i + 2 < raw.size && raw[i] == 0.toByte() && raw[i + 1] == 0.toByte() && raw[i + 2] == 3.toByte()) {
          baos.write(0)
          baos.write(0)
          i += 3
        } else {
          baos.write(raw[i].toInt() and 0xFF)
          i++
        }
      }
      data = baos.toByteArray()
    }

    fun bit(): Int {
      val idx = pos ushr 3
      if (idx >= data.size) throw IndexOutOfBoundsException("SPS truncated")
      val b = data[idx].toInt() and 0xFF
      val v = (b ushr (7 - (pos and 7))) and 1
      pos++
      return v
    }

    fun bits(n: Int): Int {
      var v = 0
      repeat(n) { v = (v shl 1) or bit() }
      return v
    }

    fun ue(): Int {
      var zeros = 0
      while (bit() == 0) {
        zeros++
        if (zeros > 31) throw IllegalArgumentException("malformed Exp-Golomb code")
      }
      return (1 shl zeros) - 1 + bits(zeros)
    }

    fun se(): Int {
      val v = ue()
      return if ((v and 1) != 0) (v + 1) / 2 else -(v / 2)
    }
  }

  private fun parseSps(data: ByteArray): Pair<Int, Int> {
    val b = BitReader(data)
    val profile = b.bits(8)
    b.bits(16)
    b.ue()
    var chroma = 1
    if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
      chroma = b.ue()
      if (chroma == 3) b.bit()
      b.ue()
      b.ue()
      b.bit()
      if (b.bit() != 0) {
        val count = if (chroma != 3) 8 else 12
        for (i in 0 until count) {
          if (b.bit() != 0) {
            var last = 8
            var nxt = 8
            val listLen = if (i < 6) 16 else 64
            repeat(listLen) {
              if (nxt != 0) nxt = (last + b.se() + 256) and 0xFF
              last = if (nxt != 0) nxt else last
            }
          }
        }
      }
    }
    b.ue()
    val pocType = b.ue()
    if (pocType == 0) {
      b.ue()
    } else if (pocType == 1) {
      b.bit()
      b.se()
      b.se()
      val cycle = b.ue()
      if (cycle > 255) throw IllegalArgumentException("malformed SPS")
      repeat(cycle) { b.se() }
    }
    b.ue()
    b.bit()
    val widthMbs = b.ue() + 1
    val heightUnits = b.ue() + 1
    val frameMbsOnly = b.bit()
    if (frameMbsOnly == 0) b.bit()
    b.bit()
    var width = widthMbs * 16
    var height = heightUnits * 16 * (2 - frameMbsOnly)
    if (b.bit() != 0) {
      val left = b.ue()
      val right = b.ue()
      val top = b.ue()
      val bottom = b.ue()
      val cropX = if (chroma == 1 || chroma == 2) 2 else 1
      val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
      width -= (left + right) * cropX
      height -= (top + bottom) * cropY
    }
    return width to height
  }
}

/** Reassembles RTP H.264 packets into Annex-B access units; drops units on loss until an IDR arrives. */
class H264Depacketizer {
  private val nals = mutableListOf<ByteArray>()
  private var totalBytes = 0
  private var fu: ByteArrayOutputStream? = null
  private var expectedSeq: Int? = null
  private var broken = false

  var needsKeyframe: Boolean = true
    private set

  fun push(packet: RtpPacket): ByteArray? {
    val exp = expectedSeq
    if (exp != null && packet.seq != exp) {
      drop()
    }
    expectedSeq = (packet.seq + 1) and 0xFFFF
    if (!broken) {
      consume(packet.payload)
      if (totalBytes > RtpH264.MAX_UNIT_BYTES || nals.size > RtpH264.MAX_UNIT_NALS) {
        drop()
      }
    }
    if (!packet.marker) return null
    if (fu != null) drop()

    val unitNals = nals.toList()
    val wasBroken = broken
    nals.clear()
    totalBytes = 0
    fu = null
    broken = false

    if (wasBroken || unitNals.isEmpty()) return null
    if (unitNals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 5 }) {
      needsKeyframe = false
    }
    if (needsKeyframe) return null

    val out = ByteArrayOutputStream()
    for (nal in unitNals) {
      out.write(RtpH264.START_CODE)
      out.write(nal)
    }
    return out.toByteArray()
  }

  private fun drop() {
    nals.clear()
    totalBytes = 0
    fu = null
    broken = true
    needsKeyframe = true
  }

  private fun consume(payload: ByteArray) {
    if (payload.isEmpty()) return
    totalBytes += payload.size
    val b0 = payload[0].toInt() and 0xFF
    val kind = b0 and 0x1F
    when {
      kind in 1..23 -> nals.add(payload)
      kind == 24 -> { // STAP-A
        var offset = 1
        if (offset >= payload.size) {
          drop()
          return
        }
        while (offset < payload.size) {
          if (offset + 2 > payload.size) {
            drop()
            return
          }
          val size = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
          offset += 2
          if (size == 0 || offset + size > payload.size) {
            drop()
            return
          }
          nals.add(payload.copyOfRange(offset, offset + size))
          offset += size
        }
      }
      kind == 28 && payload.size >= 2 -> { // FU-A
        val b1 = payload[1].toInt() and 0xFF
        val start = (b1 and 0x80) != 0
        val end = (b1 and 0x40) != 0
        if (start) {
          fu = ByteArrayOutputStream().apply {
            write((b0 and 0xE0) or (b1 and 0x1F))
          }
        }
        val currentFu = fu
        if (currentFu == null) {
          drop()
          return
        }
        if (payload.size > 2) {
          currentFu.write(payload, 2, payload.size - 2)
        }
        if (end) {
          nals.add(currentFu.toByteArray())
          fu = null
        }
      }
    }
  }
}
