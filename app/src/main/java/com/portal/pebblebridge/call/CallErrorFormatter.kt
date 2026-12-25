package com.portal.pebblebridge.call

import org.json.JSONObject

/**
 * Parses and formats HTTP and NDJSON stream errors for Muse live voice/video calls into
 * actionable Portal UI strings without exposing or logging raw server `message` fields.
 */
object CallErrorFormatter {

  data class ParsedError(
    val reason: String = "",
    val code: String = "",
    val type: String = "",
  )

  private fun JSONObject.optCleanString(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val value = opt(key)
    return if (value is String) value.trim() else ""
  }

  /** Extracts structured `(reason, code, type)` from a nested `error` object or top-level JSON. */
  fun parseError(raw: String): ParsedError? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("{")) return null
    val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val errObj = root.optJSONObject("error")
    val reason = errObj?.optCleanString("reason").orEmpty()
      .ifEmpty { root.optCleanString("reason") }
    val code = errObj?.optCleanString("code").orEmpty()
      .ifEmpty { root.optCleanString("code") }
    val type = errObj?.optCleanString("type").orEmpty()
      .ifEmpty { root.optCleanString("type") }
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

  /** Formats a refused HTTP response into a concise, actionable message (max 240 chars fallback). */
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
          val detail = body.trim().take(240)
          "$route refused: HTTP $status" + if (detail.isNotEmpty()) ": $detail" else ""
        }
      }
    }
  }

  /** Formats a terminal NDJSON `error` event without logging or rendering raw server `message`. */
  fun formatStreamError(code: String, type: String, reason: String): String {
    val c = code.trim()
    val t = type.trim()
    val r = reason.trim()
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
