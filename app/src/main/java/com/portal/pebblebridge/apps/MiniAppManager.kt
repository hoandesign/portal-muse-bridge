package com.portal.pebblebridge.apps

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RunningMiniApp(
  val id: String,
  val name: String,
  val html: String,
  val launchToken: Long = System.nanoTime(),
)

data class MiniAppHostState(
  val launcherOpen: Boolean = false,
  val runningApp: RunningMiniApp? = null,
  val lastStoppedReason: String = "",
)

/**
 * Coordinates the Portal OS App Launcher and active WebView mini-app lifecycle + console logs.
 */
object MiniAppManager {
  private const val MAX_LOGS = 100
  private val _state = MutableStateFlow(MiniAppHostState())
  val state: StateFlow<MiniAppHostState> = _state.asStateFlow()

  private val logLock = Any()
  private val logs = ArrayDeque<String>(MAX_LOGS)
  private val _logLines = MutableStateFlow<List<String>>(emptyList())
  val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

  fun init(context: Context) {
    MiniAppStore.init(context)
  }

  fun openLauncher() {
    _state.update { it.copy(launcherOpen = true) }
  }

  fun closeLauncher() {
    _state.update { it.copy(launcherOpen = false) }
  }

  fun launchInstalled(id: String): Result<MiniAppMeta> {
    val store = MiniAppStore.get() ?: return Result.failure(IllegalStateException("App store not initialized"))
    val meta = store.find(id) ?: return Result.failure(IllegalArgumentException("App '$id' is not installed"))
    val html = store.readHtml(meta.id) ?: return Result.failure(IllegalStateException("App '${meta.id}' HTML missing"))
    clearLogs()
    appendLog("INFO", "Launching ${meta.name} (${meta.id})")
    com.portal.pebblebridge.home.ScreenController.wake()
    _state.update {
      it.copy(
        launcherOpen = false,
        runningApp = RunningMiniApp(id = meta.id, name = meta.name, html = html),
        lastStoppedReason = "",
      )
    }
    return Result.success(meta)
  }

  fun runInline(
    id: String,
    name: String,
    html: String,
    install: Boolean = false,
    description: String = "",
    icon: String = "✨",
  ): Result<String> {
    val cleanId = runCatching { MiniAppStore.validateId(id) }.getOrElse { return Result.failure(it) }
    val bytes = html.toByteArray(Charsets.UTF_8)
    if (bytes.isEmpty()) return Result.failure(IllegalArgumentException("html cannot be empty"))
    if (bytes.size > MiniAppStore.MAX_HTML_BYTES) {
      return Result.failure(IllegalArgumentException("html exceeds ${MiniAppStore.MAX_HTML_BYTES / 1024} KB limit"))
    }
    val cleanName = name.trim().take(40).ifEmpty { cleanId }
    if (install) {
      val store = MiniAppStore.get() ?: return Result.failure(IllegalStateException("App store not initialized"))
      runCatching {
        store.install(cleanId, cleanName, html, description = description, icon = icon, source = "muse")
      }.onFailure { return Result.failure(it) }
    }
    clearLogs()
    appendLog("INFO", "Running $cleanName ($cleanId)" + if (install) " [installed]" else " [preview]")
    com.portal.pebblebridge.home.ScreenController.wake()
    _state.update {
      it.copy(
        launcherOpen = false,
        runningApp = RunningMiniApp(id = cleanId, name = cleanName, html = html),
        lastStoppedReason = "",
      )
    }
    return Result.success(cleanId)
  }

  fun closeRunningApp(reason: String = "user_exit", returnToLauncher: Boolean = false) {
    val current = _state.value.runningApp
    if (current != null) {
      appendLog("INFO", "Closed ${current.id} ($reason)")
    }
    _state.update {
      it.copy(
        runningApp = null,
        launcherOpen = returnToLauncher,
        lastStoppedReason = reason,
      )
    }
  }

  fun removeApp(id: String): Boolean {
    val store = MiniAppStore.get() ?: return false
    val cleanId = runCatching { MiniAppStore.validateId(id) }.getOrNull() ?: return false
    if (_state.value.runningApp?.id == cleanId) {
      closeRunningApp("removed")
    }
    return store.remove(cleanId)
  }

  fun saveAppState(id: String, json: String): Boolean {
    val store = MiniAppStore.get() ?: return false
    return runCatching { store.saveState(id, json); true }.getOrDefault(false)
  }

  fun loadAppState(id: String): String {
    val store = MiniAppStore.get() ?: return ""
    return runCatching { store.loadState(id) }.getOrDefault("")
  }

  fun appendLog(level: String, message: String) {
    val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    val line = "[$ts][$level] ${message.take(400)}"
    synchronized(logLock) {
      if (logs.size >= MAX_LOGS) logs.removeFirst()
      logs.addLast(line)
      _logLines.value = logs.toList()
    }
  }

  fun getLogs(): List<String> = synchronized(logLock) { logs.toList() }

  private fun clearLogs() {
    synchronized(logLock) {
      logs.clear()
      _logLines.value = emptyList()
    }
  }
}
