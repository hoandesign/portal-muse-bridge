package com.portal.pebblebridge.home

import com.portal.pebblebridge.muse.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the robot's bubble is playing: one page of one item. */
data class NowPlaying(val historyId: String, val label: String, val pages: List<String>, val page: Int, val queued: Int) {
  val text: String get() = pages[page]
}

/**
 * Auto play: finished answers, Muse's messages and timers are shown (and spoken) one after
 * another, so a second answer never interrupts the first. Long text is split into pages that
 * flip like a Game Boy dialog. With auto play off, items only go to [History].
 */
object Playback {
  /** Characters per bubble page (about six lines of the bubble at 34 sp). */
  const val PAGE_CHARS = 160
  private const val TYPE_MS_PER_CHAR = 35L
  private const val PAGE_PAUSE_MS = 1_800L
  private const val BETWEEN_ITEMS_MS = 2_500L

  private val queue = MutableStateFlow<List<String>>(emptyList())
  private val _now = MutableStateFlow<NowPlaying?>(null)
  val now: StateFlow<NowPlaying?> = _now.asStateFlow()

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var worker: Job? = null
  private var current: Job? = null
  private val wipeGen = java.util.concurrent.atomic.AtomicLong(0L)

  /** Queues a history entry for playing; [force] plays even with auto play off (from History). */
  fun enqueue(historyId: String, force: Boolean = false, front: Boolean = false) {
    if (!force && !HomePrefs.settings.value.autoPlay) return
    queue.update { q -> if (historyId in q) q else if (front) listOf(historyId) + q else q + historyId }
    ensureWorker()
  }

  /** Plays an entry right away (tapped in History), ahead of anything queued. */
  fun playNow(historyId: String) {
    queue.update { listOf(historyId) + (it - historyId) }
    skip()
    ensureWorker()
  }

  /** Tap on the bubble: stop this item and go to the next. */
  fun skip() {
    Speaker.stop()
    current?.cancel()
  }

  /** Immediately stops current bubble/speech and clears pending playback queue (used on unpair/wipe). */
  fun wipeNow() {
    wipeGen.incrementAndGet()
    queue.value = emptyList()
    Speaker.stop()
    current?.cancel()
    current = null
    _now.value = null
  }

  fun queuedCount() = queue.value.size

  private fun ensureWorker() {
    if (worker?.isActive == true) return
    worker = scope.launch {
      while (true) {
        val id = queue.first { it.isNotEmpty() }.first()
        val startGen = wipeGen.get()
        queue.update { it - id }
        val entry = History.get(id) ?: continue
        if (wipeGen.get() != startGen) continue
        History.update(id) { it.copy(played = true) }
        val job = launch { play(entry, startGen) }
        current = job
        job.join()
        _now.value = null
        if (queue.value.isNotEmpty()) delay(600)
      }
    }
  }

  private suspend fun play(entry: HistoryEntry, startGen: Long) {
    if (wipeGen.get() != startGen) return
    val pages = capPages(paginate(forDisplay(entry.answer)))
    if (pages.isEmpty()) return
    val displayLabel = if (entry.kind == HistoryEntry.Kind.TIMER) {
      entry.label
    } else {
      com.portal.pebblebridge.state.BridgeRepository.asciiPixelLabel(
        com.portal.pebblebridge.state.BridgeRepository.museName.value,
        fallback = entry.label,
      )
    }
    if (wipeGen.get() != startGen) return
    if (HomePrefs.settings.value.speakAnswers) Speaker.speak(entry.answer)
    for ((i, page) in pages.withIndex()) {
      if (wipeGen.get() != startGen) return
      _now.value = NowPlaying(entry.id, displayLabel, pages, i, queue.value.size)
      delay(page.length * TYPE_MS_PER_CHAR + PAGE_PAUSE_MS)
    }
    // Let speech finish, then linger: briefly if more is waiting, longer otherwise.
    withTimeoutOrNull(5 * 60_000L) { Speaker.speaking.first { !it } }
    if (wipeGen.get() != startGen) return
    delay(if (queue.value.isNotEmpty()) BETWEEN_ITEMS_MS else HomePrefs.settings.value.bubbleSeconds * 1000L)
  }

  /** Long answers show their first pages; the whole text is in History. */
  const val MAX_PAGES = 8

  fun capPages(pages: List<String>): List<String> =
    if (pages.size <= MAX_PAGES) pages else pages.take(MAX_PAGES - 1) + "...THE REST IS IN HISTORY."

  /** Markdown marks and widget markers read as noise in a pixel dialog box: drop them, keep the words. */
  fun forDisplay(text: String): String = com.portal.pebblebridge.muse.WidgetMarkerFilter.strip(text)
    .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
    .replace(Regex("""(?m)^\s*#+\s*"""), "")
    .replace(Regex("""(?m)^\s*[-*]\s+"""), "• ")
    .replace(Regex("""[*_`]+"""), "")

  /** Splits text into bubble pages at word boundaries (paragraph breaks start a new page). */
  fun paginate(text: String, max: Int = PAGE_CHARS): List<String> {
    val pages = mutableListOf<String>()
    for (para in listOf(text.trim().replace(Regex("\\s+"), " ")).filter { it.isNotEmpty() }) {
      var line = StringBuilder()
      for (word in para.split(' ')) {
        if (line.isNotEmpty() && line.length + 1 + word.length > max) {
          pages += line.toString(); line = StringBuilder()
        }
        if (word.length > max) {
          word.chunked(max).forEach { if (line.isNotEmpty()) { pages += line.toString(); line = StringBuilder() }; pages += it }
          continue
        }
        if (line.isNotEmpty()) line.append(' ')
        line.append(word)
      }
      if (line.isNotEmpty()) pages += line.toString()
    }
    return pages
  }
}
