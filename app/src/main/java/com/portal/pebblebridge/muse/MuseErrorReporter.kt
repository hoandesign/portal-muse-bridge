package com.portal.pebblebridge.muse

import android.content.Context
import android.util.Log
import com.portal.pebblebridge.home.HomePrefs
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Privacy-safe crash reporter implementing `protocols/ERROR_REPORT.md` (upstream #506, #518).
 *
 * Records only uncaught-exception type (`fault.cause`) and program source location
 * (`fault.detail` as `File.kt:line in method`) — never exception messages, logs, URLs, paths,
 * network details, or device/user identifiers. Reports once on the next `link.register` ack,
 * and wipes cleanly on unpair/reset.
 */
object MuseErrorReporter {
  private const val TAG = "MuseErrorReporter"
  private const val FILE_NAME = "error_report.json"

  const val SCHEMA_VERSION = 1
  const val MAX_MESSAGE_BYTES = 512
  const val MAX_VERSION_CHARS = 31
  const val MAX_CAUSE_CHARS = 47
  const val MAX_DETAIL_CHARS = 95

  private val lock = Any()
  private val handlerInstalled = AtomicBoolean(false)

  @Volatile private var reportFile: File? = null
  @Volatile private var clockMs: () -> Long = { System.currentTimeMillis() }
  @Volatile private var enabledProvider: () -> Boolean = { HomePrefs.settings.value.errorReportingEnabled }

  fun init(
    context: Context,
    appVersion: String,
    enabledProvider: () -> Boolean = { HomePrefs.settings.value.errorReportingEnabled },
  ) {
    val file = File(context.applicationContext.filesDir, FILE_NAME)
    synchronized(lock) {
      this.reportFile = file
      this.clockMs = { System.currentTimeMillis() }
      this.enabledProvider = enabledProvider
      initializeLocked(file, appVersion)
    }
    installUncaughtHandlerOnce()
  }

  internal fun initForTesting(
    file: File,
    appVersion: String,
    clockMs: () -> Long = { System.currentTimeMillis() },
    enabledProvider: () -> Boolean = { true },
  ) {
    synchronized(lock) {
      this.reportFile = file
      this.clockMs = clockMs
      this.enabledProvider = enabledProvider
      initializeLocked(file, appVersion)
    }
  }

  internal fun resetForTesting() {
    synchronized(lock) {
      reportFile = null
      clockMs = { System.currentTimeMillis() }
      enabledProvider = { true }
    }
  }

  private fun initializeLocked(file: File, appVersion: String) {
    val saved = loadLocked(file)
    val prevRun = saved.optJSONObject("run")
    val prevFault = prevRun?.optJSONObject("fault")
    var nextRunCount = 0

    if (prevRun != null && prevFault != null) {
      val prevCount = prevRun.optInt("count", 0).coerceAtLeast(0)
      val consecutive = prevCount + 1
      nextRunCount = consecutive
      val pending = JSONObject().apply {
        put("schema_version", SCHEMA_VERSION)
        put("kind", "crash")
        put("reason", "unhandled_exception")
        put("consecutive_count", consecutive)
        val ver = printableAscii(
          if (prevRun.isNull("version")) "" else prevRun.optString("version", ""),
          MAX_VERSION_CHARS,
        )
        if (ver.isNotEmpty()) put("version", ver)
        val uptime = prevRun.optLong("uptime_seconds", -1L)
        if (uptime >= 0L) put("uptime_seconds", uptime)
        val cleanFault = sanitizeFault(prevFault)
        if (cleanFault != null) put("fault", cleanFault)
      }
      saved.put("pending", pending)
    }

    val currentRun = JSONObject().apply {
      val cleanVer = printableAscii(appVersion, MAX_VERSION_CHARS)
      if (cleanVer.isNotEmpty()) put("version", cleanVer)
      put("started_ms", clockMs())
      put("count", nextRunCount)
    }
    saved.put("run", currentRun)
    saveLocked(file, saved)
  }

  private fun installUncaughtHandlerOnce() {
    if (!handlerInstalled.compareAndSet(false, true)) return
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      runCatching { recordUncaughtException(throwable) }
      previous?.uncaughtException(thread, throwable)
    }
  }

  fun recordUncaughtException(t: Throwable) {
    if (!enabledProvider()) return
    synchronized(lock) {
      val file = reportFile ?: return
      val saved = loadLocked(file)
      val run = saved.optJSONObject("run") ?: return
      val fault = JSONObject().apply {
        val cause = printableAscii(t.javaClass.simpleName.ifBlank { "Throwable" }, MAX_CAUSE_CHARS)
          .ifEmpty { "Throwable" }
        put("cause", cause)
        buildDetail(t)?.let { put("detail", it) }
      }
      val started = run.optLong("started_ms", clockMs())
      val uptimeSec = ((clockMs() - started) / 1000L).coerceAtLeast(0L)
      run.put("fault", fault)
      run.put("uptime_seconds", uptimeSec)
      saved.put("run", run)
      saveLocked(file, saved)
    }
  }

  fun markCleanShutdown() {
    synchronized(lock) {
      val file = reportFile ?: return
      val saved = loadLocked(file)
      if (saved.remove("run") == null) return
      if (saved.length() == 0) {
        runCatching { file.delete() }
      } else {
        saveLocked(file, saved)
      }
    }
  }

  fun pendingControlMessage(): JSONObject? {
    if (!enabledProvider()) return null
    val pendingCopy = synchronized(lock) {
      val file = reportFile ?: return null
      val saved = loadLocked(file)
      val pending = saved.optJSONObject("pending") ?: return null
      JSONObject(pending.toString())
    }
    return fitBudget(pendingCopy)
  }

  fun markSent() {
    synchronized(lock) {
      val file = reportFile ?: return
      val saved = loadLocked(file)
      if (saved.remove("pending") == null) return
      if (saved.length() == 0) {
        runCatching { file.delete() }
      } else {
        saveLocked(file, saved)
      }
    }
  }

  /** Starts a fresh active run record after a new in-process pairing if already initialized. */
  fun onNewPairingIfInitialized(appVersion: String) {
    synchronized(lock) {
      val file = reportFile ?: return
      val saved = loadLocked(file)
      val currentRun = JSONObject().apply {
        val cleanVer = printableAscii(appVersion, MAX_VERSION_CHARS)
        if (cleanVer.isNotEmpty()) put("version", cleanVer)
        put("started_ms", clockMs())
        put("count", 0)
      }
      saved.put("run", currentRun)
      saveLocked(file, saved)
    }
  }

  /** Clears any pending or active crash record (called on unpair / wipe, upstream #518). */
  fun clear() {
    synchronized(lock) {
      val file = reportFile ?: return
      runCatching { file.delete() }
    }
  }

  private fun fitBudget(report: JSONObject): JSONObject? {
    fun wrap(r: JSONObject) = JSONObject()
      .put("method", "link.error_report")
      .put("report", r)

    var msg = wrap(report)
    if (msg.toString().toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES) return msg

    val fault = report.optJSONObject("fault")
    if (fault != null && fault.has("detail")) {
      fault.remove("detail")
      msg = wrap(report)
      if (msg.toString().toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES) return msg
    }

    if (report.has("fault")) {
      report.remove("fault")
      msg = wrap(report)
      if (msg.toString().toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES) return msg
    }

    return null
  }

  private fun buildDetail(t: Throwable): String? {
    val frames = t.stackTrace.takeIf { it.isNotEmpty() } ?: t.cause?.stackTrace ?: return null
    val frame = frames.firstOrNull {
      it.className.startsWith("com.portal.pebblebridge.") && !it.fileName.isNullOrBlank() && it.lineNumber > 0
    } ?: frames.firstOrNull {
      !it.fileName.isNullOrBlank() && it.lineNumber > 0
    } ?: frames.firstOrNull {
      it.methodName.isNotBlank()
    } ?: return null

    val file = frame.fileName?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
    val method = frame.methodName.trim()
    val raw = when {
      file.isNotEmpty() && frame.lineNumber > 0 && method.isNotEmpty() -> "$file:${frame.lineNumber} in $method"
      file.isNotEmpty() && frame.lineNumber > 0 -> "$file:${frame.lineNumber}"
      file.isNotEmpty() && method.isNotEmpty() -> "$file in $method"
      method.isNotEmpty() -> method
      else -> return null
    }
    return printableAscii(raw, MAX_DETAIL_CHARS).ifEmpty { null }
  }

  private fun sanitizeFault(raw: JSONObject): JSONObject? {
    val cause = printableAscii(
      if (raw.isNull("cause")) "" else raw.optString("cause", ""),
      MAX_CAUSE_CHARS,
    )
    val detail = printableAscii(
      if (raw.isNull("detail")) "" else raw.optString("detail", ""),
      MAX_DETAIL_CHARS,
    )
    if (cause.isEmpty() && detail.isEmpty()) return null
    return JSONObject().apply {
      if (cause.isNotEmpty()) put("cause", cause)
      if (detail.isNotEmpty()) put("detail", detail)
    }
  }

  internal fun printableAscii(text: String, maxChars: Int): String {
    if (text.isEmpty() || maxChars <= 0) return ""
    val sb = StringBuilder(minOf(text.length, maxChars))
    for (ch in text) {
      sb.append(if (ch in ' '..'~') ch else ' ')
    }
    return sb.toString().trim().take(maxChars)
  }

  private fun loadLocked(file: File): JSONObject =
    try {
      if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Exception) {
      JSONObject()
    }

  private fun saveLocked(file: File, json: JSONObject) {
    try {
      file.parentFile?.mkdirs()
      val tmp = File(file.parentFile, "${file.name}.tmp")
      tmp.writeText(json.toString(), Charsets.UTF_8)
      if (!tmp.renameTo(file)) {
        file.writeText(json.toString(), Charsets.UTF_8)
        tmp.delete()
      }
    } catch (e: Exception) {
      Log.w(TAG, "Could not save crash record: ${e.javaClass.simpleName}")
    }
  }
}
