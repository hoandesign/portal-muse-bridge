package com.portal.pebblebridge.apps

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class MiniAppMeta(
  val id: String,
  val name: String,
  val description: String = "",
  val icon: String = "✨",
  val source: String = "muse", // "muse" or "builtin"
  val updatedAtMs: Long = System.currentTimeMillis(),
  val sizeBytes: Int = 0,
)

/**
 * File-backed store for HTML/CSS/JS Portal mini-apps built by Muse (or built-in starters).
 * Accepts an injectable [rootDir] so unit tests run cleanly on the JVM.
 */
class MiniAppStore(private val rootDir: File) {
  companion object {
    const val MAX_APPS = 24
    const val MAX_HTML_BYTES = 160 * 1024
    const val MAX_STATE_BYTES = 64 * 1024
    private val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")

    @Volatile private var instance: MiniAppStore? = null

    fun init(context: Context): MiniAppStore {
      instance?.let { return it }
      synchronized(this) {
        instance?.let { return it }
        val store = MiniAppStore(File(context.applicationContext.filesDir, "mini_apps"))
        store.ensureSeeded()
        instance = store
        return store
      }
    }

    fun get(): MiniAppStore? = instance

    fun validateId(raw: String): String {
      val id = raw.trim().lowercase()
      require(ID_REGEX.matches(id)) {
        "app id must be 1-40 lowercase letters, digits, '-' or '_' starting with a letter/digit"
      }
      return id
    }

    private fun safeIcon(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return "✨"
      val bi = java.text.BreakIterator.getCharacterInstance()
      bi.setText(trimmed)
      val end = bi.next()
      return if (end > 0) trimmed.substring(0, end) else "✨"
    }
  }

  private val lock = Any()
  private val manifestFile = File(rootDir, "manifest.json")
  private val _apps = MutableStateFlow<List<MiniAppMeta>>(emptyList())
  val apps: StateFlow<List<MiniAppMeta>> = _apps.asStateFlow()

  init {
    rootDir.mkdirs()
    reload()
  }

  private fun htmlFile(id: String) = File(rootDir, "$id.html")
  private fun stateFile(id: String) = File(rootDir, "$id.state.json")

  fun ensureSeeded() {
    synchronized(lock) {
      ensureSeededLocked(restoreDeleted = false)
    }
  }

  private fun ensureSeededLocked(restoreDeleted: Boolean = false) {
    val firstSeed = !manifestFile.exists()
    val existingPomodoro = _apps.value.firstOrNull { it.id == "pomodoro" }
    val needPomodoro = firstSeed ||
      (restoreDeleted && existingPomodoro == null) ||
      (existingPomodoro != null && existingPomodoro.source == "builtin" &&
        htmlFile("pomodoro").takeIf { it.isFile }?.readText(Charsets.UTF_8) != BUILTIN_POMODORO_HTML)
    if (needPomodoro) {
      installLocked(
        id = "pomodoro",
        name = "Pomodoro",
        description = "25/5 focus timer with ring progress",
        icon = "🍅",
        html = BUILTIN_POMODORO_HTML,
        source = "builtin",
      )
    }
    val existingClock = _apps.value.firstOrNull { it.id == "flip-clock" }
    val needClock = firstSeed ||
      (restoreDeleted && existingClock == null) ||
      (existingClock != null && existingClock.source == "builtin" &&
        htmlFile("flip-clock").takeIf { it.isFile }?.readText(Charsets.UTF_8) != BUILTIN_FLIP_CLOCK_HTML)
    if (needClock) {
      installLocked(
        id = "flip-clock",
        name = "Flip Clock",
        description = "Minimal full-screen desk clock",
        icon = "🕒",
        html = BUILTIN_FLIP_CLOCK_HTML,
        source = "builtin",
      )
    }
  }

  fun list(): List<MiniAppMeta> = _apps.value

  fun find(rawId: String): MiniAppMeta? {
    val id = runCatching { validateId(rawId) }.getOrNull() ?: return null
    return _apps.value.firstOrNull { it.id == id }
  }

  fun readHtml(rawId: String): String? {
    val id = validateId(rawId)
    synchronized(lock) {
      val f = htmlFile(id)
      return if (f.isFile) f.readText(Charsets.UTF_8) else null
    }
  }

  fun readInstalled(rawId: String): Pair<MiniAppMeta, String>? {
    val id = runCatching { validateId(rawId) }.getOrNull() ?: return null
    synchronized(lock) {
      val meta = _apps.value.firstOrNull { it.id == id } ?: return null
      val f = htmlFile(id)
      if (!f.isFile) return null
      return meta to f.readText(Charsets.UTF_8)
    }
  }

  fun install(
    id: String,
    name: String,
    html: String,
    description: String = "",
    icon: String = "✨",
    source: String = "muse",
  ): MiniAppMeta = synchronized(lock) {
    installLocked(id, name, description, icon, html, source)
  }

  private fun installLocked(
    id: String,
    name: String,
    description: String,
    icon: String,
    html: String,
    source: String,
  ): MiniAppMeta {
    val cleanId = validateId(id)
    val cleanName = name.trim().take(40).ifEmpty { cleanId }
    val cleanDesc = description.trim().take(120)
    val cleanIcon = safeIcon(icon)
    val htmlBytes = html.toByteArray(Charsets.UTF_8)
    require(htmlBytes.isNotEmpty()) { "html cannot be empty" }
    require(htmlBytes.size <= MAX_HTML_BYTES) { "html exceeds ${MAX_HTML_BYTES / 1024} KB limit" }

    val existing = _apps.value.toMutableList()
    val idx = existing.indexOfFirst { it.id == cleanId }
    if (idx < 0 && existing.size >= MAX_APPS) {
      throw IllegalStateException("maximum $MAX_APPS installed apps reached; remove one first")
    }

    rootDir.mkdirs()
    writeAtomic(htmlFile(cleanId), htmlBytes)

    val meta = MiniAppMeta(
      id = cleanId,
      name = cleanName,
      description = cleanDesc,
      icon = cleanIcon,
      source = if (source == "builtin") "builtin" else "muse",
      updatedAtMs = System.currentTimeMillis(),
      sizeBytes = htmlBytes.size,
    )
    if (idx >= 0) existing[idx] = meta else existing.add(0, meta)
    saveManifestLocked(existing)
    _apps.value = existing.toList()
    return meta
  }

  fun remove(rawId: String): Boolean {
    val id = validateId(rawId)
    synchronized(lock) {
      val existing = _apps.value.toMutableList()
      val removed = existing.removeAll { it.id == id }
      htmlFile(id).delete()
      stateFile(id).delete()
      if (removed) {
        saveManifestLocked(existing)
        _apps.value = existing.toList()
      }
      return removed
    }
  }

  /**
   * Removes all non-builtin apps, all `.html` files not belonging to built-ins, and all
   * `.state.json` files (including built-in app state), keeping starter built-in apps intact.
   */
  fun wipeUserApps() {
    synchronized(lock) {
      val builtins = _apps.value.filter { it.source == "builtin" }
      val keepIds = builtins.map { it.id }.toSet()
      rootDir.listFiles()?.forEach { f ->
        val name = f.name
        when {
          name.endsWith(".state.json") -> f.delete()
          name.endsWith(".html") && name.removeSuffix(".html") !in keepIds -> f.delete()
        }
      }
      saveManifestLocked(builtins)
      _apps.value = builtins.toList()
      ensureSeededLocked(restoreDeleted = true)
    }
  }

  fun saveState(rawId: String, stateJson: String) {
    val id = validateId(rawId)
    val bytes = stateJson.toByteArray(Charsets.UTF_8)
    require(bytes.size <= MAX_STATE_BYTES) { "app state exceeds ${MAX_STATE_BYTES / 1024} KB limit" }
    synchronized(lock) {
      require(_apps.value.any { it.id == id }) { "app '$id' is not installed" }
      rootDir.mkdirs()
      writeAtomic(stateFile(id), bytes)
    }
  }

  fun loadState(rawId: String): String {
    val id = validateId(rawId)
    synchronized(lock) {
      val f = stateFile(id)
      return if (f.isFile) f.readText(Charsets.UTF_8) else ""
    }
  }

  private fun reload() {
    synchronized(lock) {
      if (!manifestFile.isFile) {
        _apps.value = emptyList()
        return
      }
      val parsed = runCatching {
        val arr = JSONArray(manifestFile.readText(Charsets.UTF_8))
        buildList {
          for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = runCatching { validateId(o.optString("id")) }.getOrNull() ?: continue
            if (!htmlFile(id).isFile) continue
            add(
              MiniAppMeta(
                id = id,
                name = o.optString("name", id),
                description = o.optString("description", ""),
                icon = o.optString("icon", "✨"),
                source = o.optString("source", "muse"),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                sizeBytes = o.optInt("sizeBytes", htmlFile(id).length().toInt()),
              ),
            )
          }
        }
      }.getOrDefault(emptyList())
      _apps.value = parsed
    }
  }

  private fun saveManifestLocked(list: List<MiniAppMeta>) {
    val arr = JSONArray()
    for (m in list) {
      arr.put(
        JSONObject()
          .put("id", m.id)
          .put("name", m.name)
          .put("description", m.description)
          .put("icon", m.icon)
          .put("source", m.source)
          .put("updatedAtMs", m.updatedAtMs)
          .put("sizeBytes", m.sizeBytes),
      )
    }
    writeAtomic(manifestFile, arr.toString().toByteArray(Charsets.UTF_8))
  }

  private fun writeAtomic(target: File, bytes: ByteArray) {
    val tmp = File(target.parentFile, "${target.name}.tmp")
    tmp.writeBytes(bytes)
    if (!tmp.renameTo(target)) {
      target.writeBytes(bytes)
      tmp.delete()
    }
  }
}

private val BUILTIN_POMODORO_HTML = """
<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; font-family: system-ui, -apple-system, sans-serif; }
  html, body { width: 100%; height: 100%; overflow: hidden; background: #0f1115; color: #f4f4f5; user-select: none; }
  body { display: flex; align-items: center; justify-content: center; padding: 64px 40px 24px; }
  .ring { position: relative; width: 300px; height: 300px; max-width: 38vw; max-height: 60vh; flex-shrink: 0; display: flex; align-items: center; justify-content: center; margin-right: 48px; }
  svg { transform: rotate(-90deg); width: 100%; height: 100%; }
  .time { position: absolute; font-size: 64px; font-weight: 700; letter-spacing: 2px; font-variant-numeric: tabular-nums; }
  .panel { display: flex; flex-direction: column; min-width: 0; }
  .mode { font-size: 20px; color: #34d399; font-weight: 700; letter-spacing: 1px; text-transform: uppercase; margin-bottom: 18px; }
  .pills, .btns { display: flex; flex-wrap: wrap; margin-bottom: 16px; }
  button { font-size: 18px; font-weight: 600; padding: 14px 24px; border-radius: 14px; border: 1px solid #27272a; background: #18181b; color: #f4f4f5; cursor: pointer; min-height: 48px; margin-right: 12px; margin-bottom: 10px; }
  button.primary { background: #10b981; color: #052e16; border-color: #10b981; }
  button:active { transform: scale(0.97); }
  .pills button { padding: 10px 16px; font-size: 15px; }
  .pills button.active { background: #27272a; border-color: #34d399; color: #34d399; }
</style>
</head>
<body>
  <div class="ring">
    <svg viewBox="0 0 120 120">
      <circle cx="60" cy="60" r="52" stroke="#27272a" stroke-width="8" fill="none" />
      <circle id="arc" cx="60" cy="60" r="52" stroke="#10b981" stroke-width="8" fill="none" stroke-linecap="round" stroke-dasharray="326.73" stroke-dashoffset="0" />
    </svg>
    <div id="time" class="time">25:00</div>
  </div>
  <div class="panel">
    <div id="mode" class="mode">Focus Session</div>
    <div class="pills">
      <button id="p25" class="active" onclick="setMode(25,'Focus Session')">25m Focus</button>
      <button id="p5" onclick="setMode(5,'Short Break')">5m Break</button>
      <button id="p15" onclick="setMode(15,'Long Break')">15m Rest</button>
    </div>
    <div class="btns">
      <button id="toggle" class="primary" onclick="toggle()">Start</button>
      <button onclick="reset()">Reset</button>
    </div>
  </div>
<script>
  const C = 2 * Math.PI * 52;
  let total = 25 * 60, left = total, running = false, timer = null;
  function render() {
    const m = String(Math.floor(left / 60)).padStart(2, '0');
    const s = String(left % 60).padStart(2, '0');
    document.getElementById('time').textContent = m + ':' + s;
    document.getElementById('arc').style.strokeDashoffset = String(C * (1 - left / total));
    document.getElementById('toggle').textContent = running ? 'Pause' : 'Start';
  }
  function setMode(mins, label) {
    running = false; clearInterval(timer);
    total = mins * 60; left = total;
    document.getElementById('mode').textContent = label;
    ['p25','p5','p15'].forEach(id => document.getElementById(id).classList.remove('active'));
    document.getElementById('p' + mins).classList.add('active');
    render();
  }
  function toggle() {
    if (!running && left <= 0) left = total;
    running = !running;
    if (running) {
      timer = setInterval(() => {
        if (left > 0) { left--; render(); }
        else { running = false; clearInterval(timer); render(); if (window.PortalBridge) PortalBridge.celebrate(); }
      }, 1000);
    } else { clearInterval(timer); }
    render();
  }
  function reset() { running = false; clearInterval(timer); left = total; render(); }
  render();
</script>
</body>
</html>
""".trimIndent()

private val BUILTIN_FLIP_CLOCK_HTML = """
<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; font-family: system-ui, -apple-system, sans-serif; }
  html, body { width: 100%; height: 100%; overflow: hidden; background: #09090b; color: #fafafa; user-select: none; }
  body { display: flex; flex-direction: column; align-items: center; justify-content: center; padding: 64px 32px 24px; }
  .row { display: flex; align-items: center; justify-content: center; width: 100%; margin-bottom: 28px; }
  .card { background: #18181b; border: 1px solid #27272a; border-radius: 24px; width: 24vw; max-width: 260px; height: 38vh; max-height: 260px; display: flex; align-items: center; justify-content: center; font-size: 13vw; font-weight: 800; font-variant-numeric: tabular-nums; position: relative; box-shadow: 0 20px 50px rgba(0,0,0,0.6); }
  .card::after { content: ''; position: absolute; left: 0; right: 0; top: 50%; height: 3px; background: #09090b; }
  .colon { font-size: 9vw; font-weight: 800; color: #52525b; margin: 0 14px; }
  .date { font-size: 24px; color: #a1a1aa; letter-spacing: 3px; text-transform: uppercase; font-weight: 600; text-align: center; }
</style>
</head>
<body>
  <div class="row">
    <div id="hh" class="card">00</div>
    <div class="colon">:</div>
    <div id="mm" class="card">00</div>
    <div class="colon">:</div>
    <div id="ss" class="card">00</div>
  </div>
  <div id="date" class="date"></div>
<script>
  function tick() {
    const d = new Date();
    document.getElementById('hh').textContent = String(d.getHours()).padStart(2, '0');
    document.getElementById('mm').textContent = String(d.getMinutes()).padStart(2, '0');
    document.getElementById('ss').textContent = String(d.getSeconds()).padStart(2, '0');
    document.getElementById('date').textContent = d.toLocaleDateString(undefined, { weekday: 'long', month: 'long', day: 'numeric' });
  }
  tick();
  setInterval(tick, 1000);
</script>
</body>
</html>
""".trimIndent()
