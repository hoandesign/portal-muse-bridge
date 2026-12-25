package com.portal.pebblebridge.call

import org.json.JSONObject

/**
 * Parses and formats HTTP and NDJSON stream errors for Muse live voice/video calls into
 * actionable Portal UI strings without exposing or logging raw server `message` fields.
 */
object CallErrorFormatter {

  private const val MAX_TOKEN_LEN = 64
  private const val MAX_PLAIN_BODY_LEN = 120

  data class ParsedError(
    val reason: String = "",
    val code: String = "",
    val type: String = "",
  )

  /** Strips ASCII control characters (`< 0x20` and `0x7F`), trims, and bounds length for logs and UI. */
  fun sanitizeToken(raw: String, maxLen: Int = MAX_TOKEN_LEN): String {
    val sb = StringBuilder(minOf(raw.length, maxLen))
    for (ch in raw) {
      if (ch.code < 0x20 || ch.code == 0x7F) {
        if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
      } else {
        sb.append(ch)
      }
      if (sb.length >= maxLen) break
    }
    return sb.toString().trim()
  }

  /** Reads a strict JSON string field (ignoring non-string types) and sanitizes it. */
  fun cleanToken(obj: JSONObject?, key: String, maxLen: Int = MAX_TOKEN_LEN): String {
    if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
    val value = obj.opt(key)
    return if (value is String) sanitizeToken(value, maxLen) else ""
  }

  /** Extracts structured `(reason, code, type)` from a nested `error` object or top-level JSON. */
  fun parseError(raw: String): ParsedError? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("{")) return null
    val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val errObj = root.optJSONObject("error")
    val reason = cleanToken(errObj, "reason").ifEmpty { cleanToken(root, "reason") }
    val code = cleanToken(errObj, "code").ifEmpty { cleanToken(root, "code") }
    val type = cleanToken(errObj, "type").ifEmpty { cleanToken(root, "type") }
    if (reason.isEmpty() && code.isEmpty() && type.isEmpty()) return null
    return ParsedError(reason = reason, code = code, type = type)
  }

  /** True when the server explicitly denied live voice via the account/VM `voice_gate_denied` gate. */
  fun isVoiceGateDenied(status: Int?, body: String): Boolean {
    if (status != null && status != 403 && status != 404) return false
    val parsed = parseError(body)
    return parsed?.reason == "voice_gate_denied" ||
      body.contains("\"voice_gate_denied\"")
  }

  /** Formats a refused HTTP response into a concise, actionable message without leaking JSON `error.message`. */
  fun formatHttpError(route: String, status: Int, body: String): String {
    val parsed = parseError(body)
    return when {
      parsed?.reason == "voice_gate_denied" || body.contains("\"voice_gate_denied\"") ->
        "Live calls are not enabled for this Muse account or VM (voice_gate_denied). Check whether the Call button appears in the official Muse app; text & voice notes still work. [HTTP $status · $route]"
      parsed?.code == "backend_unavailable" || parsed?.type == "backend_unavailable" ->
        "Muse live call backend is temporarily unavailable (backend_unavailable). Please try again shortly. [HTTP $status · $route]"
      parsed?.reason == "realtime_admission_required" || parsed?.code == "realtime_admission_required" ->
        "Muse rejected the call admission payload (realtime_admission_required). [HTTP $status · $route]"
      status == 401 || status == 403 ->
        "Muse rejected call authorization (HTTP $status · $route). Try reconnecting or re-pairing in Settings."
      else -> {
        val label = listOfNotNull(
          parsed?.reason?.takeIf { it.isNotEmpty() },
          parsed?.code?.takeIf { it.isNotEmpty() },
          parsed?.type?.takeIf { it.isNotEmpty() },
        ).distinct().joinToString(" / ")
        if (label.isNotEmpty()) {
          "$route refused: HTTP $status ($label)"
        } else {
          val trimmed = body.trim()
          if (trimmed.startsWith("{")) {
            "$route refused: HTTP $status"
          } else {
            val detail = sanitizeToken(trimmed, MAX_PLAIN_BODY_LEN)
            "$route refused: HTTP $status" + if (detail.isNotEmpty()) ": $detail" else ""
          }
        }
      }
    }
  }

  /** Formats a terminal NDJSON `error` event without logging or rendering raw server `message`. */
  fun formatStreamError(code: String, type: String, reason: String): String {
    val c = sanitizeToken(code)
    val t = sanitizeToken(type)
    val r = sanitizeToken(reason)
    return when {
      r == "voice_gate_denied" ->
        "Live calls are not enabled for this Muse account or VM (voice_gate_denied)."
      c == "backend_unavailable" || t == "backend_unavailable" ->
        "Muse live call backend is temporarily unavailable (backend_unavailable). Please try again shortly."
      c == "session_dead" ->
        "Voice session ended unexpectedly (session_dead)."
      else -> {
        val label = listOf(r, c, t).firstOrNull { it.isNotEmpty() } ?: "unknown"
        "Voice session failed ($label)"
      }
    }
  }
}
