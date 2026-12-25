package com.portal.pebblebridge.muse

import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Bounded per-pairing / per-VM rate limiter for `POST /vm/wake` triggered only when the Noise
 * WebSocket upgrade returns HTTP 502/503/504 (mirrors upstream `d2d33aff` and `78178573`).
 */
class VmWakeLimiter(
  private val clockMs: () -> Long = { System.currentTimeMillis() },
  private val jitterFactor: () -> Double = { Math.random() },
) {
  companion object {
    const val FLOOR_MS = 30_000L
    const val REFUSED_HOLD_MS = 10 * 60_000L
    const val LIMITED_BASE_MS = 60_000L
    const val LIMITED_MAX_MS = 60 * 60_000L
    const val MAX_HELD_VMS = 64
    private const val MAX_JITTER_RATIO = 0.25
    private const val MIN_VALID_EPOCH_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
    private const val MAX_DELTA_DIGITS = 12

    private val HTTP_DATE_FORMATS = listOf(
      DateTimeFormatter.RFC_1123_DATE_TIME,
    )

    /** Only edge-unreachable 5xx responses justify waking a potentially suspended VM. */
    fun isVmUnreachableStatus(httpStatus: Int?): Boolean =
      httpStatus == 502 || httpStatus == 503 || httpStatus == 504

    /**
     * Parses RFC 9110 `Retry-After` (delta-seconds or IMF-fixdate relative to [dateHeader] or [nowMs]),
     * clamping the result to `[0, LIMITED_MAX_MS]`. Returns `null` when missing or invalid.
     */
    fun parseRetryAfterMs(retryAfter: String?, dateHeader: String?, nowMs: Long): Long? {
      val raw = retryAfter?.trim().orEmpty()
      if (raw.isEmpty()) return null
      if (raw.all { it in '0'..'9' }) {
        val stripped = raw.trimStart('0').ifEmpty { "0" }
        if (stripped.length > MAX_DELTA_DIGITS) return LIMITED_MAX_MS
        val seconds = stripped.toLongOrNull() ?: return LIMITED_MAX_MS
        return minOf(seconds * 1_000L, LIMITED_MAX_MS)
      }
      val targetMs = parseHttpDateMs(raw) ?: return null
      val baseMs = parseHttpDateMs(dateHeader) ?: nowMs.takeIf { it >= MIN_VALID_EPOCH_MS } ?: return null
      return (targetMs - baseMs).coerceIn(0L, LIMITED_MAX_MS)
    }

    private fun parseHttpDateMs(value: String?): Long? {
      val trimmed = value?.trim().orEmpty()
      if (trimmed.isEmpty()) return null
      for (fmt in HTTP_DATE_FORMATS) {
        val parsed = runCatching { ZonedDateTime.parse(trimmed, fmt).withZoneSameInstant(ZoneOffset.UTC).toInstant() }.getOrNull()
        if (parsed != null) return parsed.toEpochMilli()
      }
      return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }
  }

  private data class VmHold(
    var holdUntilMs: Long = Long.MIN_VALUE,
    var limitedStreak: Int = 0,
  )

  private var ownerEpoch: Long = Long.MIN_VALUE
  private var nextGlobalWakeMs: Long = Long.MIN_VALUE
  private val holds = LinkedHashMap<String, VmHold>()

  private fun syncEpochLocked(pairingEpoch: Long): Boolean {
    if (ownerEpoch == Long.MIN_VALUE || pairingEpoch > ownerEpoch) {
      ownerEpoch = pairingEpoch
      nextGlobalWakeMs = Long.MIN_VALUE
      holds.clear()
      return true
    }
    return pairingEpoch == ownerEpoch
  }

  private fun jittered(durationMs: Long): Long {
    val ratio = jitterFactor().coerceIn(0.0, 1.0) * MAX_JITTER_RATIO
    return durationMs + (durationMs * ratio).toLong()
  }

  private fun getOrCreateHoldLocked(vmId: String, nowMs: Long): VmHold? {
    holds[vmId]?.let { return it }
    if (holds.size >= MAX_HELD_VMS) {
      val expiredKey = holds.entries.firstOrNull { nowMs >= it.value.holdUntilMs }?.key ?: return null
      holds.remove(expiredKey)
    }
    return VmHold().also { holds[vmId] = it }
  }

  @Synchronized
  fun canWake(pairingEpoch: Long, vmId: String): Boolean {
    if (vmId.isBlank()) return false
    if (!syncEpochLocked(pairingEpoch)) return false
    val now = clockMs()
    if (now < nextGlobalWakeMs) return false
    val hold = holds[vmId]
    if (hold != null && now < hold.holdUntilMs) return false
    return hold != null || holds.size < MAX_HELD_VMS || holds.values.any { now >= it.holdUntilMs }
  }

  @Synchronized
  fun markWakeStarted(pairingEpoch: Long, vmId: String) {
    if (vmId.isBlank()) return
    if (!syncEpochLocked(pairingEpoch)) return
    val now = clockMs()
    nextGlobalWakeMs = now + jittered(FLOOR_MS)
    getOrCreateHoldLocked(vmId, now)
  }

  @Synchronized
  fun recordResult(
    pairingEpoch: Long,
    vmId: String,
    status: Int?,
    retryAfterHeader: String? = null,
    dateHeader: String? = null,
  ) {
    if (vmId.isBlank() || ownerEpoch != pairingEpoch) return
    val now = clockMs()
    val hold = getOrCreateHoldLocked(vmId, now) ?: return
    when {
      status == null -> Unit
      status in 200..299 -> {
        hold.limitedStreak = 0
        hold.holdUntilMs = Long.MIN_VALUE
      }
      status == 401 || status == 403 || status == 404 -> {
        hold.limitedStreak = 0
        hold.holdUntilMs = now + jittered(REFUSED_HOLD_MS)
      }
      status == 429 -> {
        val headerWait = parseRetryAfterMs(retryAfterHeader, dateHeader, now)
        val baseWait = if (headerWait != null) {
          maxOf(headerWait, FLOOR_MS)
        } else {
          val exp = minOf(LIMITED_BASE_MS shl minOf(hold.limitedStreak, 6), LIMITED_MAX_MS)
          hold.limitedStreak = minOf(hold.limitedStreak + 1, 6)
          exp
        }
        hold.holdUntilMs = now + jittered(baseWait)
      }
      status == 503 -> {
        val headerWait = parseRetryAfterMs(retryAfterHeader, dateHeader, now) ?: return
        hold.holdUntilMs = now + jittered(maxOf(headerWait, FLOOR_MS))
      }
    }
  }
}
