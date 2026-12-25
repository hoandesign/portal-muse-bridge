package com.portal.pebblebridge.muse

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/**
 * Splits the /link-control stream into length-prefixed JSON messages (little-endian u32 length).
 * Messages and their 4-byte length headers may span multiple BodyChunks (upstream #470), so
 * partial bytes are buffered for the current session until complete. Port of the SDK's
 * `link_client.MessageDecoder`.
 */
class ControlDecoder(private val maxMessage: Int = 4 * 1024 * 1024) {
  init {
    require(maxMessage in 0..(Int.MAX_VALUE - 4)) { "invalid maxMessage: $maxMessage" }
  }

  private var buf = ByteArray(0)
  private var readPos = 0
  private var writePos = 0
  private var pendingError: IllegalArgumentException? = null

  /** Bytes currently buffered awaiting the rest of a header or body. */
  @Synchronized
  fun pendingBytes(): Int = writePos - readPos

  /** Raises a deferred framing error after any complete messages returned by the previous [feed]. */
  @Synchronized
  fun check() {
    val err = pendingError ?: return
    pendingError = null
    throw err
  }

  /** Drops any partial message buffered for an ended session. */
  @Synchronized
  fun reset() {
    buf = ByteArray(0)
    readPos = 0
    writePos = 0
    pendingError = null
  }

  @Synchronized
  fun feed(data: ByteArray): List<JSONObject> {
    check()
    if (data.isEmpty()) return emptyList()
    append(data)
    val out = mutableListOf<JSONObject>()
    while (writePos - readPos >= 4) {
      val length = (buf[readPos].toLong() and 0xFF) or
        ((buf[readPos + 1].toLong() and 0xFF) shl 8) or
        ((buf[readPos + 2].toLong() and 0xFF) shl 16) or
        ((buf[readPos + 3].toLong() and 0xFF) shl 24)
      if (length > maxMessage.toLong()) {
        reset()
        val err = IllegalArgumentException("inbound control message too large: $length")
        pendingError = err
        if (out.isEmpty()) {
          check()
        }
        break
      }
      val payloadLen = length.toInt()
      if ((writePos - readPos).toLong() < 4L + length) break
      val payloadStart = readPos + 4
      readPos += 4 + payloadLen
      if (payloadLen == 0) continue // keepalive
      val parsed = try {
        JSONObject(String(buf, payloadStart, payloadLen, Charsets.UTF_8))
      } catch (_: Exception) {
        null
      } catch (_: StackOverflowError) {
        // Drop overdeep JSON records (upstream #329) without stalling subsequent messages.
        null
      }
      if (parsed != null) out.add(parsed)
    }
    compact()
    return out
  }

  private fun append(data: ByteArray) {
    val available = writePos - readPos
    if (buf.size - writePos < data.size) {
      if (readPos > 0 && buf.size - available >= data.size) {
        System.arraycopy(buf, readPos, buf, 0, available)
        readPos = 0
        writePos = available
      } else {
        val needed = available.toLong() + data.size.toLong()
        require(needed <= Int.MAX_VALUE.toLong()) { "inbound control buffer overflow" }
        val doubled = minOf(buf.size.toLong() * 2L, Int.MAX_VALUE.toLong())
        val nextCap = maxOf(needed, maxOf(doubled, 1024L)).toInt()
        val grown = ByteArray(nextCap)
        if (available > 0) System.arraycopy(buf, readPos, grown, 0, available)
        buf = grown
        readPos = 0
        writePos = available
      }
    }
    System.arraycopy(data, 0, buf, writePos, data.size)
    writePos += data.size
  }

  private fun compact() {
    val remaining = writePos - readPos
    if (remaining == 0) {
      readPos = 0
      writePos = 0
      if (buf.size > 65_536) buf = ByteArray(0)
    } else if (readPos > 0 && readPos >= buf.size / 2) {
      System.arraycopy(buf, readPos, buf, 0, remaining)
      readPos = 0
      writePos = remaining
    }
  }
}

/** Splits the /chat/subscribe stream into lines: one JSON event per line (NDJSON). */
class LineBuffer(private val maxLine: Int = 256 * 1024) {
  private var buf = ByteArray(0)

  fun feed(data: ByteArray): List<String> {
    buf += data
    val lines = mutableListOf<String>()
    while (true) {
      val end = buf.indexOf('\n'.code.toByte())
      if (end < 0) break
      lines += String(buf, 0, end, Charsets.UTF_8)
      buf = buf.copyOfRange(end + 1, buf.size)
    }
    if (buf.size > maxLine) {
      buf = ByteArray(0)
      throw IllegalArgumentException("event line too long")
    }
    return lines
  }
}

/** One event from /chat/subscribe. Fields are read loosely, as the reference clients do. */
class ChatEvent(val json: JSONObject) {
  val type: String get() = json.optString("type")
  val event: String get() = json.optString("event")
  val payload: JSONObject get() = json.optJSONObject("payload") ?: JSONObject()

  fun str(key: String): String = payload.opt(key) as? String ?: ""

  val messageId: String
    get() = str("message_id").ifEmpty { json.opt("message_id") as? String ?: "" }.ifEmpty { str("id") }

  /** False only when the event says outright that its text is not final yet. */
  val ready: Boolean get() = payload.opt("display_text_ready") != false

  companion object {
    fun parse(line: String): ChatEvent? =
      runCatching { ChatEvent(JSONObject(line)) }.getOrNull()?.takeIf { it.type == "event" }
  }
}

/**
 * Strips `[[hatch_widget:...]]` option-picker markers from streaming or complete Muse replies,
 * matching upstream `muse_chat_session.cpp` (#509).
 */
class WidgetMarkerFilter {
  private var markerPrefix = 0
  private var insideMarker = false
  private var closingBracket = false

  fun feed(chunk: String): String {
    if (chunk.isEmpty()) return ""
    val out = StringBuilder(chunk.length)
    var i = 0
    while (i < chunk.length) {
      val ch = chunk[i]
      if (insideMarker) {
        val end = closingBracket && ch == ']'
        closingBracket = ch == ']'
        if (end) {
          insideMarker = false
          closingBracket = false
        }
        i++
      } else if (ch == OPEN[markerPrefix]) {
        markerPrefix++
        if (markerPrefix == OPEN.length) {
          markerPrefix = 0
          insideMarker = true
        }
        i++
      } else if (markerPrefix > 0) {
        if (markerPrefix == 2 && ch == '[') {
          // In "[[[", keep the first '[' and continue matching "[[" at the last two brackets.
          out.append('[')
          i++
        } else {
          out.append(OPEN, 0, markerPrefix)
          markerPrefix = 0
        }
      } else {
        out.append(ch)
        i++
      }
    }
    return out.toString()
  }

  /** Flushes any non-marker partial prefix; discards an unclosed marker. */
  fun finish(): String {
    val tail = if (!insideMarker && markerPrefix > 0) OPEN.substring(0, markerPrefix) else ""
    markerPrefix = 0
    insideMarker = false
    closingBracket = false
    return tail
  }

  companion object {
    const val OPEN = "[[hatch_widget:"

    fun strip(text: String): String {
      if (!text.contains(OPEN)) return text
      val f = WidgetMarkerFilter()
      return (f.feed(text) + f.finish()).trimEnd()
    }
  }
}

/**
 * One question and the answer adding up to it. Ported from hey-muse's `turn.go`
 * (https://github.com/wobsoriano/hey-muse, MIT), which extends Meta's Muse Gadget SDK (Apache-2.0). Which events belong
 * to which question is decided by [TurnRouter], since several questions can be open at once.
 */
class MuseTurn {
  private class Reply(
    val id: String,
    var text: String = "",
    var done: Boolean = false,
    val filter: WidgetMarkerFilter = WidgetMarkerFilter(),
  )

  @Volatile
  var messageId: String = ""
    private set
  private val replies = mutableListOf<Reply>()
  /** Muse saying it is still working, which holds the turn open through a pause. */
  private var busy = false
  /** What Muse heard: for a voice note, the transcript. */
  @Volatile
  var heard: String = ""
    private set
  @Volatile
  var lastEventAt: Long = System.currentTimeMillis()
    private set
  /** Set when Muse answered this question together with a later one, in that one's reply. */
  @Volatile var mergedInto: String? = null

  @Synchronized fun acknowledged(id: String) { messageId = id }

  @Synchronized fun status(e: ChatEvent, now: Long) {
    lastEventAt = now
    val activity = e.payload.opt("activity_code") as? String
    val status = e.payload.opt("status") as? String
    busy = when {
      !activity.isNullOrEmpty() -> activity != "online" && activity != "idle"
      !status.isNullOrEmpty() -> status != "completed" && status != "failed"
      else -> busy
    }
  }

  /** Muse's copy of our message; for a voice note its text is the transcript. */
  @Synchronized fun user(e: ChatEvent, now: Long) {
    lastEventAt = now
    val said = transcript(e.str("display_text"))
    if (said.isNotEmpty() && e.ready) heard = said
  }

  @Synchronized fun owns(replyId: String): Boolean {
    val bare = bareMessageId(replyId)
    return bare.isNotEmpty() && replies.any { bareMessageId(it.id) == bare }
  }

  @Synchronized fun hasReplies() = replies.isNotEmpty()

  @Synchronized fun reply(e: ChatEvent, now: Long) {
    lastEventAt = now
    val id = e.messageId
    val bare = bareMessageId(id)
    if (bare.isEmpty()) return
    val reply = replies.firstOrNull { bareMessageId(it.id) == bare } ?: Reply(id).also { if (replies.size < 32) replies += it }
    when (e.event) {
      "delta.message_start" -> Unit
      "delta.text_append" -> {
        val visible = reply.filter.feed(e.str("text"))
        if (visible.isNotEmpty()) reply.text = (reply.text + visible).take(MAX_TEXT)
      }
      else -> {
        val final = e.str("display_text").ifEmpty { e.str("content") }
        val isDone = e.event == "delta.message_done" || e.ready
        if (final.isNotEmpty()) {
          val cleaned = WidgetMarkerFilter.strip(final)
          reply.text = (if (isDone) cleaned.trimEnd() else cleaned).take(MAX_TEXT)
        } else if (isDone) {
          val tail = reply.filter.finish()
          reply.text = (reply.text + tail).trimEnd().take(MAX_TEXT)
        }
        if (isDone) reply.done = true
      }
    }
  }

  /** The answer so far: every reply message with words, a blank line between them. */
  @Synchronized
  fun text(): String = replies.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n")

  /** Complete as far as anyone can tell: words, every reply done, Muse not working on more. */
  @Synchronized
  fun whole(): Boolean = !busy && replies.isNotEmpty() && replies.all { it.done } && text().isNotEmpty()

  companion object {
    private const val MAX_TEXT = 256 * 1024
    private const val CANONICAL_ASSISTANT_PREFIX = "assistant-msg-"

    /**
     * Normalizes canonical transcript IDs (`assistant-msg-<id>`) to their bare ID (upstream #807).
     * Returns `""` for an empty ID or the bare prefix alone.
     */
    internal fun bareMessageId(id: String): String {
      if (id.isEmpty()) return ""
      if (id.startsWith(CANONICAL_ASSISTANT_PREFIX)) {
        return id.removePrefix(CANONICAL_ASSISTANT_PREFIX)
      }
      return id
    }

    /** A stored voice note's text is the words then a "[file:audio/wav …]" line; keep the words. */
    fun transcript(display: String): String =
      display.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("[file:") }.joinToString(" ")
  }
}

/**
 * Routes /chat/subscribe events to the open questions. Several can be open at once (two quick
 * ring notes, or a voice question while a note's answer streams).
 *
 * Seen on a real Muse: when two messages are queued, Muse answers them in ONE reply that names
 * neither. So a new reply goes to the newest question still waiting, and older waiting questions
 * are marked [MuseTurn.mergedInto] it. A reply that already started stays with its question.
 * Events are held while any open question still lacks its id (they can beat the acknowledgment).
 */
class TurnRouter {
  private val open = mutableListOf<MuseTurn>()
  private val pending = mutableListOf<ChatEvent>()

  @Synchronized fun open(t: MuseTurn) { open += t }
  @Synchronized fun close(t: MuseTurn) { open -= t; if (open.isEmpty()) pending.clear() }
  @Synchronized fun closeAll() { open.clear(); pending.clear() }
  @Synchronized fun isOpen(t: MuseTurn) = t in open
  @Synchronized fun openCount() = open.size

  @Synchronized fun acknowledged(t: MuseTurn, id: String, now: Long = System.currentTimeMillis()) {
    t.acknowledged(id)
    val held = pending.toList()
    pending.clear()
    held.forEach { if (!route(it, now) && pending.size < 256) pending += it }
  }

  @Synchronized fun add(e: ChatEvent, now: Long = System.currentTimeMillis()) {
    if (open.isEmpty()) return
    if (!route(e, now) && pending.size < 256) pending += e
  }

  /** False when the event must wait for an acknowledgment. */
  private fun route(e: ChatEvent, now: Long): Boolean {
    val unacked = open.any { it.messageId.isEmpty() }
    when (e.event) {
      "agent.status", "task.status" -> open.forEach { it.status(e, now) }
      "message.user" -> {
        val t = open.firstOrNull { it.messageId == e.messageId } ?: return !unacked
        t.user(e, now)
      }
      "delta.message_start", "delta.text_append", "delta.message_done", "message.assistant" -> {
        val id = e.messageId
        val bareId = MuseTurn.bareMessageId(id)
        if (bareId.isEmpty()) return true
        open.firstOrNull { it.owns(id) }?.let { it.reply(e, now); return true }
        val parent = e.str("reply_to_message_id").ifEmpty { e.str("parent_message_id") }
        val bareParent = MuseTurn.bareMessageId(parent)
        if (bareParent.isNotEmpty() && bareParent != bareId) {
          open.firstOrNull { it.messageId == parent || it.owns(parent) }?.let { it.reply(e, now); return true }
        }
        if (unacked) return false
        if (e.event == "delta.text_append") return true // the start of a reply we don't follow
        val waiting = open.filter { !it.hasReplies() && it.mergedInto == null }
        val owner = waiting.lastOrNull() ?: return true // not an answer to us
        waiting.dropLast(1).forEach { it.mergedInto = owner.messageId }
        owner.reply(e, now)
      }
    }
    return true
  }
}

/** The message id from the /chat/stream acknowledgment: `message_id` or `result.message_id`. */
fun ackMessageId(body: String): String = runCatching {
  val o = JSONObject(body)
  (o.optJSONObject("result")?.optString("message_id")).orEmpty().ifEmpty { o.optString("message_id") }
}.getOrDefault("")

/** A 16-bit mono PCM recording as a WAV file, the format Muse transcribes. */
fun pcmToWav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray {
  val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
    put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
    put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
    putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
    put("data".toByteArray()); putInt(pcm.size)
  }.array()
  return header + pcm
}
