package com.portal.pebblebridge.call

import org.json.JSONObject

/**
 * Provider-audio fencing after local or server-side interruption.
 * Exact Kotlin port of upstream `linux/src/musegadget/voice_gate.py`.
 *
 * CAVD provider IDs, not mapper `response.created` IDs, identify stale PCM. A new caller's
 * matching turn admits its reply and later continuations. Transcript text belongs to the
 * latest `response.created` and tracks the audio of providers first heard since.
 */
class VoiceReplyGate {

  enum class Verdict { DROP, HOLD, PLAY }

  enum class ProviderState { STALE, WAITING, PLAYING, CONTINUING }

  data class FlushFlags(val flushPlaying: Boolean, val flushWaiting: Boolean)

  companion object {
    const val MAX_IDS = 128

    fun identifier(value: Any?): String? {
      if (value !is String || value.isEmpty() || value.indexOf('\u0000') >= 0) return null
      return if (value.toByteArray(Charsets.UTF_8).size <= 128) value else null
    }

    fun providerId(event: JSONObject): String? {
      if (event.optString("type", "") != "continuous_audio_video.delta") return null
      return if (event.isNull("response_id")) null else identifier(event.opt("response_id"))
    }
  }

  private val ids = LinkedHashMap<String, ProviderState>()
  private val items = HashSet<String>()
  private var fenced = false
  var item: String? = null
    private set
  private var confirmed = false
  private var blocked = false
  private var turnFresh = false
  private var flushPlaying = false
  private var flushWaiting = false
  var openResponse: String? = null
    private set
  private var wordsFenced = false
  private val wordsIds = ArrayList<String>()

  val waiting: Boolean
    get() = ids.values.any { it == ProviderState.WAITING }

  val playing: Boolean
    get() = ids.values.any { it == ProviderState.PLAYING || it == ProviderState.CONTINUING }

  val isConfirmed: Boolean
    get() = confirmed

  val holding: Boolean
    get() = fenced && item != null && !blocked && !confirmed

  fun reset() {
    ids.clear()
    items.clear()
    fenced = false
    item = null
    confirmed = false
    blocked = false
    turnFresh = false
    flushPlaying = false
    flushWaiting = false
    openResponse = null
    wordsFenced = false
    wordsIds.clear()
  }

  fun interrupt(newItem: String? = null) {
    fenced = true
    wordsFenced = true
    replaceAll(ProviderState.STALE)
    item = newItem
    confirmed = false
    blocked = false
    turnFresh = false
    openResponse = null
    flushPlaying = true
    flushWaiting = true
  }

  private fun replaceAll(target: ProviderState) {
    for (key in ids.keys.toList()) {
      ids[key] = target
    }
  }

  private fun replace(states: Set<ProviderState>, target: ProviderState) {
    for ((key, state) in ids.entries.toList()) {
      if (state in states) {
        ids[key] = target
      }
    }
  }

  private fun hasState(state: ProviderState): Boolean =
    ids.values.any { it == state }

  fun takeFlush(): FlushFlags {
    val flags = FlushFlags(flushPlaying = flushPlaying, flushWaiting = flushWaiting)
    flushPlaying = false
    flushWaiting = false
    return flags
  }

  fun event(event: JSONObject) {
    when (val kind = event.optString("type", "")) {
      "input_audio_buffer.speech_started" -> {
        val callerItem = if (event.isNull("item_id")) null else identifier(event.opt("item_id"))
        if (callerItem != null) {
          if (callerItem in items) {
            return // A delayed/repeated speech start cannot select an older caller.
          }
          if (items.size >= MAX_IDS) {
            throw IllegalStateException("too many caller input identities")
          }
          items.add(callerItem)
        }
        interrupt(callerItem)
      }
      "hatch.voice.turn_started" -> {
        val callerItem = if (event.isNull("item_id")) null else identifier(event.opt("item_id"))
        val submissionId = if (event.isNull("submission_message_id")) null else identifier(event.opt("submission_message_id"))
        if (item == null || callerItem == null || submissionId == null) {
          return
        }
        if (callerItem != item) {
          flushWaiting = flushWaiting || waiting
          flushPlaying = flushPlaying || hasState(ProviderState.CONTINUING)
          replace(setOf(ProviderState.WAITING, ProviderState.CONTINUING), ProviderState.STALE)
          blocked = true
          turnFresh = false
          return
        }
        val hadReply = waiting || playing
        replace(setOf(ProviderState.WAITING, ProviderState.CONTINUING), ProviderState.PLAYING)
        confirmed = true
        blocked = false
        turnFresh = !hadReply
      }
      "hatch.voice.input_suppressed" -> {
        val callerItem = if (event.isNull("item_id")) null else identifier(event.opt("item_id"))
        if (item != null && callerItem == item) {
          interrupt()
        }
      }
      "response.created", "response.done", "response.completed" -> {
        if (kind == "response.created") {
          wordsFenced = false
          wordsIds.clear()
        }
        val response = event.optJSONObject("response")
        val responseId = if (response != null && !response.isNull("id")) {
          identifier(response.opt("id"))
        } else {
          null
        }
        if (responseId != null) {
          if (kind == "response.created") {
            openResponse = responseId
          } else if (responseId == openResponse) {
            openResponse = null
          }
        }
      }
    }
  }

  fun words(): Verdict {
    if (wordsFenced) return Verdict.DROP
    if (wordsIds.isNotEmpty()) {
      val states = wordsIds.mapNotNull { ids[it] }.toSet()
      if (ProviderState.PLAYING in states || ProviderState.CONTINUING in states) {
        return Verdict.PLAY
      }
      return if (ProviderState.WAITING in states) Verdict.HOLD else Verdict.DROP
    }
    if (fenced && (item == null || blocked)) return Verdict.DROP
    return if (holding) Verdict.HOLD else Verdict.PLAY
  }

  fun audio(event: JSONObject): Verdict {
    val responseId = providerId(event) ?: return if (fenced) Verdict.DROP else Verdict.PLAY
    ids[responseId]?.let { existing ->
      return when (existing) {
        ProviderState.WAITING -> Verdict.HOLD
        ProviderState.STALE -> Verdict.DROP
        ProviderState.PLAYING, ProviderState.CONTINUING -> Verdict.PLAY
      }
    }
    if (ids.size >= MAX_IDS) {
      throw IllegalStateException("too many provider response identities")
    }
    val state = when {
      !fenced -> ProviderState.PLAYING
      item == null || blocked -> ProviderState.STALE
      confirmed -> {
        flushPlaying = flushPlaying || playing
        replace(setOf(ProviderState.PLAYING, ProviderState.CONTINUING), ProviderState.STALE)
        val next = if (turnFresh) ProviderState.PLAYING else ProviderState.CONTINUING
        turnFresh = false
        next
      }
      else -> {
        flushWaiting = flushWaiting || waiting
        replace(setOf(ProviderState.WAITING), ProviderState.STALE)
        ProviderState.WAITING
      }
    }
    ids[responseId] = state
    wordsIds.add(responseId)
    return when (state) {
      ProviderState.WAITING -> Verdict.HOLD
      ProviderState.STALE -> Verdict.DROP
      ProviderState.PLAYING, ProviderState.CONTINUING -> Verdict.PLAY
    }
  }
}
