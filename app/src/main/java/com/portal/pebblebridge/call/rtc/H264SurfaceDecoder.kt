package com.portal.pebblebridge.call.rtc

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Hardware-accelerated Android `MediaCodec` H.264 decoder that renders Annex-B access units
 * directly onto a [Surface] (e.g. a Compose `AndroidView(SurfaceView)`).
 */
class H264SurfaceDecoder(private val surface: Surface) {
  companion object {
    private const val TAG = "H264SurfaceDecoder"
    private const val MIME_AVC = "video/avc"
  }

  private val lock = Any()
  private var codec: MediaCodec? = null
  private var configuredWidth = 0
  private var configuredHeight = 0
  private var closed = false
  private var ptsUs = 0L

  @Volatile
  var needsKeyframe: Boolean = true
    private set

  fun writeUnit(accessUnit: ByteArray, dims: Pair<Int, Int>? = null) = synchronized(lock) {
    if (closed || !surface.isValid || accessUnit.isEmpty()) return
    val nals = RtpH264.splitAnnexB(accessUnit)
    val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
    val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
    val isIdr = nals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 5 }

    val w = dims?.first ?: 640
    val h = dims?.second ?: 480
    if (codec == null || (sps != null && (w != configuredWidth || h != configuredHeight))) {
      if (sps == null || pps == null) {
        needsKeyframe = true
        return
      }
      configureLocked(w, h, sps, pps)
    }

    val active = codec ?: return
    if (needsKeyframe && !isIdr) return
    if (isIdr) needsKeyframe = false

    try {
      drainOutputsLocked(active)
      val inputIndex = active.dequeueInputBuffer(10_000L)
      if (inputIndex >= 0) {
        val inputBuf = active.getInputBuffer(inputIndex) ?: return
        inputBuf.clear()
        if (inputBuf.remaining() < accessUnit.size) {
          active.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
          needsKeyframe = true
          return
        }
        inputBuf.put(accessUnit)
        ptsUs += 33_333L
        active.queueInputBuffer(inputIndex, 0, accessUnit.size, ptsUs, 0)
      } else {
        needsKeyframe = true
      }
      drainOutputsLocked(active)
    } catch (e: Exception) {
      Log.w(TAG, "H.264 decode error; resetting decoder", e)
      releaseCodecLocked()
      needsKeyframe = true
    }
  }

  private fun drainOutputsLocked(active: MediaCodec) {
    val info = MediaCodec.BufferInfo()
    while (true) {
      val outIndex = active.dequeueOutputBuffer(info, 0L)
      when {
        outIndex >= 0 -> active.releaseOutputBuffer(outIndex, true)
        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
        else -> break
      }
    }
  }

  private fun configureLocked(width: Int, height: Int, sps: ByteArray, pps: ByteArray) {
    releaseCodecLocked()
    var decoder: MediaCodec? = null
    try {
      val format = MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(RtpH264.START_CODE + sps))
        setByteBuffer("csd-1", ByteBuffer.wrap(RtpH264.START_CODE + pps))
      }
      decoder = MediaCodec.createDecoderByType(MIME_AVC)
      decoder.configure(format, surface, null, 0)
      decoder.start()
      codec = decoder
      configuredWidth = width
      configuredHeight = height
      Log.i(TAG, "Configured H.264 MediaCodec ${width}x${height}")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to configure H.264 decoder", e)
      if (decoder != null && decoder !== codec) {
        runCatching { decoder.release() }
      }
      releaseCodecLocked()
    }
  }

  private fun releaseCodecLocked() {
    val c = codec
    codec = null
    configuredWidth = 0
    configuredHeight = 0
    if (c != null) {
      runCatching { c.stop() }
      runCatching { c.release() }
    }
  }

  fun close() = synchronized(lock) {
    closed = true
    releaseCodecLocked()
  }
}
