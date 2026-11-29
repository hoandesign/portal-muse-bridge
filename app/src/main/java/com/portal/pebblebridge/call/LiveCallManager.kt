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

data class LiveCallUiState(
  val mode: LiveCallMode = LiveCallMode.NONE,
  val phase: LiveCallPhase = LiveCallPhase.IDLE,
  val statusText: String = "",
  val subtitle: String = "",
  val muted: Boolean = false,
  val videoWidth: Int = 0,
  val videoHeight: Int = 0,
  val startedAtMs: Long = 0L,
  val lastError: String? = null,
)

/**
 * Coordinates one active Live Voice or Live Video call at a time and exposes UI state to Compose.
 */
object LiveCallManager {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = MutableStateFlow(LiveCallUiState())
  val state: StateFlow<LiveCallUiState> = _state.asStateFlow()

  private var activeVoice: LiveVoiceCall? = null
  private var activeVideo: LiveVideoCall? = null
  private var startJob: Job? = null
  private var pendingSurface: Surface? = null
  private val lock = Any()

  private fun hasMicPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
    synchronized(lock) {
      if (activeVoice != null || activeVideo != null) return
      val call = LiveVoiceCall(
        linkClient = client,
        deviceId = BridgeRepository.nodeId.ifBlank { "homelink-e1890c" },
        threadId = BridgeRepository.config.value.museSessionId.ifBlank { null },
        onSubtitleDelta = { delta ->
          _state.update { it.copy(subtitle = (it.subtitle + delta).takeLast(1200)) }
        },
        onSubtitleDone = { full ->
          _state.update { it.copy(subtitle = full.takeLast(1200)) }
        },
        onStateChanged = { msg ->
          _state.update {
            it.copy(
              phase = if (msg.startsWith("Connected")) LiveCallPhase.ACTIVE else LiveCallPhase.CONNECTING,
              statusText = msg,
              startedAtMs = if (msg.startsWith("Connected") && it.startedAtMs == 0L) System.currentTimeMillis() else it.startedAtMs,
            )
          }
        },
        onEnded = { reason ->
          val wasActive = synchronized(lock) {
            if (activeVoice != null) {
              activeVoice = null
              true
            } else {
              false
            }
          }
          if (wasActive && !reason.startsWith("start_failed:")) {
            _state.value = LiveCallUiState(
              mode = LiveCallMode.NONE,
              phase = LiveCallPhase.IDLE,
              statusText = reason,
            )
          }
        },
      )
      activeVoice = call
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VOICE,
        phase = LiveCallPhase.CONNECTING,
        statusText = "Starting voice call…",
      )
      startJob = scope.launch {
        val res = call.start(scope)
        if (res.isFailure) {
          synchronized(lock) {
            if (activeVoice === call) activeVoice = null
          }
          _state.value = LiveCallUiState(
            mode = LiveCallMode.VOICE,
            phase = LiveCallPhase.ERROR,
            lastError = res.exceptionOrNull()?.message ?: "Voice call failed",
          )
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
    synchronized(lock) {
      if (activeVoice != null || activeVideo != null) return
      val call = LiveVideoCall(
        linkClient = client,
        deviceId = BridgeRepository.nodeId.ifBlank { "homelink-e1890c" },
        threadId = BridgeRepository.config.value.museSessionId.ifBlank { null },
        onStateChanged = { msg ->
          _state.update {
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
            if (activeVideo != null) {
              activeVideo = null
              true
            } else {
              false
            }
          }
          if (wasActive && !reason.startsWith("start_failed:")) {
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
      _state.value = LiveCallUiState(
        mode = LiveCallMode.VIDEO,
        phase = LiveCallPhase.CONNECTING,
        statusText = "Starting video call…",
      )
      startJob = scope.launch {
        val res = call.start(scope, surface)
        if (res.isFailure) {
          synchronized(lock) {
            if (activeVideo === call) activeVideo = null
          }
          _state.value = LiveCallUiState(
            mode = LiveCallMode.VIDEO,
            phase = LiveCallPhase.ERROR,
            lastError = res.exceptionOrNull()?.message ?: "Video call failed",
          )
        }
      }
    }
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
    }
    jobToCancel?.cancel()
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
