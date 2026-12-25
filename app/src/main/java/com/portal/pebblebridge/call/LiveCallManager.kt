package com.portal.pebblebridge.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.Surface
import androidx.core.content.ContextCompat
import com.portal.pebblebridge.model.LinkState
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.state.BridgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LiveCallMode { NONE, VOICE, VIDEO }
enum class LiveCallPhase { IDLE, CONNECTING, ACTIVE, ENDING, ERROR }
enum class TranscriptSpeaker { USER, MUSE }

data class TranscriptTurn(
  val id: String,
  val speaker: TranscriptSpeaker,
  val text: String,
  val isFinal: Boolean = false,
)

data class LiveCallUiState(
  val mode: LiveCallMode = LiveCallMode.NONE,
  val phase: LiveCallPhase = LiveCallPhase.IDLE,
  val statusText: String = "",
  val chatLabel: String = "Main Chat",
  val transcript: List<TranscriptTurn> = emptyList(),
  val muted: Boolean = false,
  val minimized: Boolean = false,
  val videoWidth: Int = 0,
  val videoHeight: Int = 0,
  val startedAtMs: Long = 0L,
  val lastError: String? = null,
)

/**
 * Coordinates one active Live Voice or Live Video call at a time and exposes UI state to Compose.
 */
object LiveCallManager {
  private const val MAX_TRANSCRIPT_TURNS = 40
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = MutableStateFlow(LiveCallUiState())
  val state: StateFlow<LiveCallUiState> = _state.asStateFlow()

  private var activeVoice: LiveVoiceCall? = null
  private var activeVideo: LiveVideoCall? = null
  private var startJob: Job? = null
  private var pendingSurface: Surface? = null
  private val lock = Any()
  private val callSeq = java.util.concurrent.atomic.AtomicLong(0)
  private val museTranscriptFilters = java.util.concurrent.ConcurrentHashMap<String, com.portal.pebblebridge.muse.WidgetMarkerFilter>()

  private fun hasMicPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

  private fun appendTurnDelta(speaker: TranscriptSpeaker, id: String, delta: String) {
    val phase = _state.value.phase
    if (phase == LiveCallPhase.IDLE || phase == LiveCallPhase.ENDING) return
    if (delta.isEmpty()) return
    val visible = if (speaker == TranscriptSpeaker.MUSE) {
      museTranscriptFilters.computeIfAbsent(id) { com.portal.pebblebridge.muse.WidgetMarkerFilter() }.feed(delta)
    } else {
      delta
    }
    if (visible.isEmpty()) return
    _state.update { s ->
      if (s.phase == LiveCallPhase.IDLE || s.phase == LiveCallPhase.ENDING) return@update s
      val list = s.transcript.toMutableList()
      val idx = list.indexOfLast { it.speaker == speaker && it.id == id && !it.isFinal }
      if (idx >= 0) {
        val prev = list[idx]
        list[idx] = prev.copy(text = (prev.text + visible).takeLast(1200))
      } else {
        list.add(TranscriptTurn(id = id, speaker = speaker, text = visible.trimStart(), isFinal = false))
      }
      s.copy(transcript = list.takeLast(MAX_TRANSCRIPT_TURNS))
    }
  }

  private fun finalizeTurn(speaker: TranscriptSpeaker, id: String, fullText: String) {
    val phase = _state.value.phase
    if (phase == LiveCallPhase.IDLE || phase == LiveCallPhase.ENDING) return
    val stripped = if (speaker == TranscriptSpeaker.MUSE) {
      museTranscriptFilters.remove(id)
      com.portal.pebblebridge.muse.WidgetMarkerFilter.strip(fullText)
    } else {
      fullText
    }
    val clean = stripped.trim()
    _state.update { s ->
      if (s.phase == LiveCallPhase.IDLE || s.phase == LiveCallPhase.ENDING) return@update s
      val list = s.transcript.toMutableList()
      val idx = list.indexOfLast { it.speaker == speaker && it.id == id }
      if (clean.isEmpty()) {
        if (idx < 0) return@update s
        list[idx] = list[idx].copy(isFinal = true)
      } else if (idx >= 0) {
        list[idx] = list[idx].copy(text = clean.takeLast(1200), isFinal = true)
      } else {
        list.add(TranscriptTurn(id = id, speaker = speaker, text = clean.takeLast(1200), isFinal = true))
      }
      s.copy(transcript = list.takeLast(MAX_TRANSCRIPT_TURNS))
    }
  }

  private fun configuredThreadId(): Pair<String?, String> {
    val saved = BridgeRepository.config.value.museSessionId.trim()
    return if (saved.isNotEmpty()) saved to "Side Chat" else null to "Main Chat"
  }

  fun startVoiceCall(context: Context) {
    if (!hasMicPermission(context)) {
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VOICE,
        phase = LiveCallPhase.ERROR,
        lastError = "Microphone permission (RECORD_AUDIO) is required for Live Call",
      )
      return
    }
    val client = MuseLinkClient.activeInstance
    if (client == null || client.linkState.value != LinkState.CONNECTED_ONLINE) {
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VOICE,
        phase = LiveCallPhase.ERROR,
        lastError = "Meta Muse Cloud AI is not connected",
      )
      return
    }
    // Gadget API voice calls always join Main Chat (and legacy side-chat thread_id goes unanswered, upstream #598).
    val threadId: String? = null
    val chatLabel = "Main Chat"
    val micOwner = "live_call:${callSeq.incrementAndGet()}"
    synchronized(lock) {
      if (activeVoice != null || activeVideo != null) return
      lateinit var call: LiveVoiceCall
      call = LiveVoiceCall(
        linkClient = client,
        deviceId = BridgeRepository.nodeId.ifBlank { "homelink-e1890c" },
        threadId = threadId,
        onUserTranscriptDelta = { id, delta -> appendTurnDelta(TranscriptSpeaker.USER, id, delta) },
        onUserTranscriptDone = { id, text -> finalizeTurn(TranscriptSpeaker.USER, id, text) },
        onSubtitleDelta = { id, delta -> appendTurnDelta(TranscriptSpeaker.MUSE, id, delta) },
        onSubtitleDone = { id, full -> finalizeTurn(TranscriptSpeaker.MUSE, id, full) },
        onStateChanged = { msg ->
          val isCurrent = synchronized(lock) { activeVoice === call }
          if (!isCurrent) return@LiveVoiceCall
          _state.update {
            if (it.phase == LiveCallPhase.IDLE || it.phase == LiveCallPhase.ENDING || it.phase == LiveCallPhase.ERROR) {
              return@update it
            }
            val isActive = it.phase == LiveCallPhase.ACTIVE || msg.startsWith("Connected")
            it.copy(
              phase = if (isActive) LiveCallPhase.ACTIVE else LiveCallPhase.CONNECTING,
              statusText = msg,
              startedAtMs = if (msg.startsWith("Connected") && it.startedAtMs == 0L) System.currentTimeMillis() else it.startedAtMs,
            )
          }
        },
        onEnded = { reason ->
          val wasActive = synchronized(lock) {
            if (activeVoice === call) {
              activeVoice = null
              true
            } else {
              false
            }
          }
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          museTranscriptFilters.clear()
          if (wasActive && reason.startsWith("error: ")) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.VOICE,
              phase = LiveCallPhase.ERROR,
              chatLabel = chatLabel,
              startedAtMs = _state.value.startedAtMs,
              lastError = reason.removePrefix("error: ").trim().ifBlank { "Voice call failed" },
            )
          } else if (wasActive && reason.startsWith("start_failed:")) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.VOICE,
              phase = LiveCallPhase.ERROR,
              chatLabel = chatLabel,
              lastError = reason.removePrefix("start_failed:").trim().ifBlank { "Voice call failed" },
            )
          } else if (wasActive) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.NONE,
              phase = LiveCallPhase.IDLE,
              statusText = reason,
            )
          }
        },
      )
      activeVoice = call
      com.portal.pebblebridge.apps.MiniAppManager.closeRunningApp("live_call")
      com.portal.pebblebridge.muse.Speaker.stop()
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VOICE,
        phase = LiveCallPhase.CONNECTING,
        statusText = "Starting voice call…",
        chatLabel = chatLabel,
      )
      startJob = scope.launch {
        com.portal.pebblebridge.home.WakeWordEngine.acquireExternalMic(micOwner)
        val res = try {
          call.start(scope)
        } catch (e: kotlinx.coroutines.CancellationException) {
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          throw e
        }
        if (res.isFailure) {
          val wasCurrent = synchronized(lock) {
            if (activeVoice === call) {
              activeVoice = null
              true
            } else {
              false
            }
          }
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          if (wasCurrent) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.VOICE,
              phase = LiveCallPhase.ERROR,
              chatLabel = chatLabel,
              lastError = res.exceptionOrNull()?.message ?: "Voice call failed",
            )
          }
        }
      }
    }
  }

  fun startVideoCall(context: Context) {
    if (!hasMicPermission(context)) {
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VIDEO,
        phase = LiveCallPhase.ERROR,
        lastError = "Microphone permission (RECORD_AUDIO) is required for Live Call",
      )
      return
    }
    val client = MuseLinkClient.activeInstance
    if (client == null || client.linkState.value != LinkState.CONNECTED_ONLINE) {
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VIDEO,
        phase = LiveCallPhase.ERROR,
        lastError = "Meta Muse Cloud AI is not connected",
      )
      return
    }
    val (threadId, chatLabel) = configuredThreadId()
    val micOwner = "live_call:${callSeq.incrementAndGet()}"
    synchronized(lock) {
      if (activeVoice != null || activeVideo != null) return
      lateinit var call: LiveVideoCall
      call = LiveVideoCall(
        linkClient = client,
        deviceId = BridgeRepository.nodeId.ifBlank { "homelink-e1890c" },
        threadId = threadId,
        onStateChanged = { msg ->
          val isCurrent = synchronized(lock) { activeVideo === call }
          if (!isCurrent) return@LiveVideoCall
          _state.update {
            if (it.phase == LiveCallPhase.IDLE || it.phase == LiveCallPhase.ENDING || it.phase == LiveCallPhase.ERROR) {
              return@update it
            }
            it.copy(
              phase = if (msg.startsWith("Connected")) LiveCallPhase.ACTIVE else LiveCallPhase.CONNECTING,
              statusText = msg,
              startedAtMs = if (msg.startsWith("Connected") && it.startedAtMs == 0L) System.currentTimeMillis() else it.startedAtMs,
            )
          }
        },
        onVideoDimensions = { w, h ->
          _state.update { it.copy(videoWidth = w, videoHeight = h) }
        },
        onEnded = { reason ->
          val wasActive = synchronized(lock) {
            if (activeVideo === call) {
              activeVideo = null
              MuseLinkClient.chatEventListener = null
              true
            } else {
              false
            }
          }
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          museTranscriptFilters.clear()
          if (wasActive && reason.startsWith("start_failed:")) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.VIDEO,
              phase = LiveCallPhase.ERROR,
              chatLabel = chatLabel,
              lastError = reason.removePrefix("start_failed:").trim().ifBlank { "Video call failed" },
            )
          } else if (wasActive) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.NONE,
              phase = LiveCallPhase.IDLE,
              statusText = reason,
            )
          }
        },
      )
      activeVideo = call
      val surface = pendingSurface
      com.portal.pebblebridge.apps.MiniAppManager.closeRunningApp("live_call")
      com.portal.pebblebridge.muse.Speaker.stop()
      MuseLinkClient.chatEventListener = { e -> handleChatEventForVideo(e) }
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VIDEO,
        phase = LiveCallPhase.CONNECTING,
        statusText = "Starting video call…",
        chatLabel = chatLabel,
      )
      startJob = scope.launch {
        com.portal.pebblebridge.home.WakeWordEngine.acquireExternalMic(micOwner)
        val res = try {
          call.start(scope, surface)
        } catch (e: kotlinx.coroutines.CancellationException) {
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          throw e
        }
        if (res.isFailure) {
          val wasCurrent = synchronized(lock) {
            if (activeVideo === call) {
              activeVideo = null
              MuseLinkClient.chatEventListener = null
              true
            } else {
              false
            }
          }
          com.portal.pebblebridge.home.WakeWordEngine.releaseExternalMic(micOwner)
          if (wasCurrent) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.VIDEO,
              phase = LiveCallPhase.ERROR,
              chatLabel = chatLabel,
              lastError = res.exceptionOrNull()?.message ?: "Video call failed",
            )
          }
        }
      }
    }
  }

  private fun handleChatEventForVideo(e: com.portal.pebblebridge.muse.ChatEvent) {
    if (_state.value.mode != LiveCallMode.VIDEO) return
    val id = e.messageId.ifBlank { "video-muse" }
    val role = e.str("role").lowercase()
    when (e.event) {
      "delta.text_append" -> {
        val text = e.str("text")
        if (text.isNotEmpty()) appendTurnDelta(TranscriptSpeaker.MUSE, id, text)
      }
      "delta.message_done" -> {
        val text = e.str("display_text").ifEmpty { e.str("content") }
        if (text.isNotBlank()) finalizeTurn(TranscriptSpeaker.MUSE, id, text)
      }
      else -> {
        val text = e.str("display_text").ifEmpty { e.str("content") }.ifEmpty { e.str("text") }
        if (text.isBlank()) return
        if (role == "user" || e.event.contains("user", ignoreCase = true)) {
          val clean = com.portal.pebblebridge.muse.MuseTurn.transcript(text)
          if (clean.isNotBlank()) finalizeTurn(TranscriptSpeaker.USER, id, clean)
        } else if (role == "assistant" || role == "muse" || e.event.contains("message", ignoreCase = true)) {
          finalizeTurn(TranscriptSpeaker.MUSE, id, text)
        }
      }
    }
  }

  fun isCallActive(): Boolean = synchronized(lock) {
    activeVoice != null || activeVideo != null
  }

  fun attachVideoSurface(surface: Surface) {
    synchronized(lock) {
      pendingSurface = surface
      activeVideo?.attachSurface(surface)
    }
  }

  fun detachVideoSurface() {
    synchronized(lock) {
      pendingSurface = null
      activeVideo?.detachSurface()
    }
  }

  fun toggleMute() {
    val next = !_state.value.muted
    synchronized(lock) {
      activeVoice?.muted = next
      activeVideo?.muted = next
    }
    _state.update { it.copy(muted = next) }
  }

  fun setMinimized(minimized: Boolean) {
    _state.update { s ->
      if (s.phase == LiveCallPhase.ACTIVE || s.phase == LiveCallPhase.CONNECTING) {
        s.copy(minimized = minimized)
      } else {
        s
      }
    }
  }

  fun toggleMinimized() {
    setMinimized(!_state.value.minimized)
  }

  fun interruptMuse() {
    synchronized(lock) { activeVoice }?.bargeIn()
  }

  fun dismissError() {
    if (_state.value.phase == LiveCallPhase.ERROR) {
      _state.value = LiveCallUiState()
    }
  }

  fun endCall() {
    val jobToCancel: Job?
    val v: LiveVoiceCall?
    val vid: LiveVideoCall?
    synchronized(lock) {
      jobToCancel = startJob
      startJob = null
      v = activeVoice
      vid = activeVideo
      MuseLinkClient.chatEventListener = null
    }
    jobToCancel?.cancel()
    museTranscriptFilters.clear()
    if (v == null && vid == null) {
      _state.value = LiveCallUiState()
      return
    }
    _state.update { it.copy(phase = LiveCallPhase.ENDING, statusText = "Ending call…") }
    scope.launch {
      v?.end("user_hangup")
      vid?.end("user_hangup")
    }
  }
}
