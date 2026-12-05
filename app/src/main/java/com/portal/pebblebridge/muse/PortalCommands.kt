package com.portal.pebblebridge.muse

import android.content.Context
import android.media.AudioManager
import com.portal.pebblebridge.home.DeviceEvent
import com.portal.pebblebridge.home.DeviceEvents
import com.portal.pebblebridge.home.HomePrefs
import com.portal.pebblebridge.home.Timers
import com.portal.pebblebridge.home.describeDuration
import com.portal.pebblebridge.ui.home.THEMES
import org.json.JSONArray
import org.json.JSONObject

/** One parameter of a Muse command: type is "string", "integer" or "boolean". */
data class CommandParam(val name: String, val type: String, val description: String)

/**
 * A command Muse may call on this Portal. Muse reads [description] to decide when, so each says
 * when to use it. [run] gets the params and returns the payload of `link.result`.
 */
data class PortalCommand(
  val name: String,
  val description: String,
  val required: List<CommandParam> = emptyList(),
  val optional: List<CommandParam> = emptyList(),
  val run: (JSONObject) -> JSONObject,
)

class CommandError(message: String) : Exception(message)

/**
 * What Muse can do on the Portal, announced in `link.register` as `commands_v2` (the SDK
 * executor's format) and run on `link.invoke` / `client.invoke`. Everything acts on this Portal
 * only: nothing runs shell commands, reads files or reaches other devices.
 */
object PortalCommands {
  @Volatile private var appContext: Context? = null
  /** Test hook for intercepting `portal.start_call` without launching LiveCallManager/Activity. */
  internal var callStarterOverride: ((String) -> String?)? = null

  fun init(context: Context) {
    appContext = context.applicationContext
    PortalAniClient.init(context)
    com.portal.pebblebridge.apps.MiniAppManager.init(context)
  }

  private fun ok(result: String) = JSONObject().put("result", result)

  val all: List<PortalCommand> = listOf(
    PortalCommand(
      "portal.show_message",
      "Use when asked to show, display or say something on the Portal's screen, or to leave a note or message on it. The robot shows it in a speech bubble and reads it aloud if speaking is on.",
      required = listOf(CommandParam("text", "string", "What to show, short and plain.")),
      optional = listOf(CommandParam("title", "string", "A one-word heading, e.g. REMINDER. Default MUSE.")),
    ) { p ->
      val text = p.optString("text").trim().ifEmpty { throw CommandError("text is empty") }
      val title = p.optString("title").trim().uppercase().take(16).ifEmpty { "MUSE" }
      com.portal.pebblebridge.home.ScreenController.wake()
      val id = java.util.UUID.randomUUID().toString()
      com.portal.pebblebridge.home.History.add(com.portal.pebblebridge.home.HistoryEntry(
        id, System.currentTimeMillis(), com.portal.pebblebridge.home.HistoryEntry.Kind.MESSAGE,
        question = title, answer = text.take(2000), status = com.portal.pebblebridge.home.HistoryEntry.Status.ANSWERED))
      com.portal.pebblebridge.home.Playback.enqueue(id)
      ok("Shown on the Portal.")
    },
    PortalCommand(
      "portal.start_timer",
      "Use when asked to set or start a timer or countdown on the Portal.",
      required = listOf(CommandParam("seconds", "integer", "Length of the timer in seconds, 1 to 86400.")),
      optional = listOf(CommandParam("label", "string", "What the timer is for, e.g. tea.")),
    ) { p ->
      val seconds = p.optLong("seconds", -1)
      if (seconds !in 1..86_400) throw CommandError("seconds must be between 1 and 86400")
      val t = Timers.startTimer(seconds, p.optString("label").trim().uppercase().take(24))
      ok("Timer '${t.label}' set for ${describeDuration(seconds * 1000)}.")
    },
    PortalCommand(
      "portal.set_alarm",
      "Use when asked to set an alarm or a reminder at a clock time on the Portal, or to be woken at a time.",
      required = listOf(CommandParam("time", "string", "24-hour local time, HH:MM, e.g. 07:30.")),
      optional = listOf(CommandParam("label", "string", "What the alarm is for.")),
    ) { p ->
      val (h, m) = Timers.parseTime(p.optString("time")) ?: throw CommandError("time must be HH:MM in 24-hour form")
      val t = Timers.setAlarm(h, m, p.optString("label").trim().uppercase().take(24))
      ok("Alarm '${t.label}' set for %02d:%02d, in ${describeDuration(t.endsAt - System.currentTimeMillis())}.".format(h, m))
    },
    PortalCommand(
      "portal.list_timers",
      "Use when asked what timers or alarms are set on the Portal, or how long is left.",
    ) { _ ->
      val now = System.currentTimeMillis()
      val list = Timers.timers.value
      val items = JSONArray()
      list.forEach {
        items.put(JSONObject().put("label", it.label).put("kind", if (it.isAlarm) "alarm" else "timer")
          .put("remaining", describeDuration(it.endsAt - now)))
      }
      JSONObject().put("result", if (list.isEmpty()) "No timers or alarms." else "${list.size} set.").put("items", items)
    },
    PortalCommand(
      "portal.cancel_timers",
      "Use when asked to cancel, stop or delete a timer or alarm on the Portal: the one named, or all of them.",
      optional = listOf(CommandParam("label", "string", "Cancel only those whose label contains this. Empty cancels all.")),
    ) { p ->
      val n = Timers.cancel(p.optString("label").trim())
      ok(if (n == 0) "Nothing matched." else "Cancelled $n.")
    },
    PortalCommand(
      "portal.set_volume",
      "Use when asked to make the Portal louder or quieter, or set its volume.",
      required = listOf(CommandParam("level", "integer", "Volume from 0 (silent) to 100 (loudest).")),
    ) { p ->
      val level = p.optInt("level", -1)
      if (level !in 0..100) throw CommandError("level must be 0 to 100")
      val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        ?: throw CommandError("audio is not available")
      val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
      am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(level / 100f * max), 0)
      ok("Volume set to $level%.")
    },
    PortalCommand(
      "portal.set_theme",
      "Use when asked to change the colors or theme of the Portal's screen.",
      required = listOf(CommandParam("name", "string", "One of: ${THEMES.joinToString(", ") { it.name.lowercase() }}.")),
    ) { p ->
      val wanted = p.optString("name").trim()
      val index = THEMES.indexOfFirst { it.name.equals(wanted, ignoreCase = true) }
      if (index < 0) throw CommandError("unknown theme; use one of ${THEMES.joinToString { it.name.lowercase() }}")
      HomePrefs.update { it.copy(themeIndex = index) }
      ok("Theme set to ${THEMES[index].name.lowercase()}.")
    },
    PortalCommand(
      "portal.celebrate",
      "Use when asked to celebrate, dance, cheer or make the Portal's robot happy.",
    ) { _ ->
      com.portal.pebblebridge.home.ScreenController.wake()
      DeviceEvents.emit(DeviceEvent.Celebrate)
      ok("The robot is celebrating.")
    },
    PortalCommand(
      "portal.screen_off",
      "Use when asked to turn off, sleep, dim to black, or shut off the Portal's screen or display.",
    ) { _ ->
      if (com.portal.pebblebridge.call.LiveCallManager.isCallActive()) {
        throw CommandError("Cannot turn off screen while a live call is active; end the call first.")
      }
      when (com.portal.pebblebridge.home.ScreenController.turnOff(appContext)) {
        com.portal.pebblebridge.home.ScreenOffResult.HARDWARE_LOCKED ->
          ok("Turned off the Portal screen.")
        com.portal.pebblebridge.home.ScreenOffResult.BLACKOUT_FALLBACK ->
          ok("Dimmed and blacked out the Portal screen (tap to wake; enable Device Admin via ADB for hardware display sleep).")
      }
    },
    PortalCommand(
      "portal.start_call",
      "Use when asked to start, place, or activate a live voice or video call with Muse on the Portal.",
      optional = listOf(CommandParam("mode", "string", "Call mode: 'voice' or 'video'. Default 'voice'.")),
    ) { p ->
      val mode = if (p.isNull("mode")) {
        "voice"
      } else {
        p.optString("mode", "voice").trim().lowercase().ifEmpty { "voice" }
      }
      if (mode != "voice" && mode != "video") {
        throw CommandError("mode must be 'voice' or 'video'")
      }
      if (com.portal.pebblebridge.call.LiveCallManager.isCallActive()) {
        com.portal.pebblebridge.call.LiveCallManager.setMinimized(false)
        ok("A live call is already active on the Portal.")
      } else {
        com.portal.pebblebridge.home.ScreenController.wake()
        Speaker.stop()
        val override = callStarterOverride
        if (override != null) {
          val err = override(mode)
          if (err != null) throw CommandError(err)
          ok("Started a live $mode call on the Portal.")
        } else {
          val ctx = appContext ?: throw CommandError("Portal is not ready to start a call")
          if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
          ) {
            throw CommandError("Microphone permission is required on the Portal to start a call.")
          }
          runCatching {
            ctx.startActivity(
              android.content.Intent(ctx, com.portal.pebblebridge.ui.MainActivity::class.java)
                .addFlags(
                  android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            )
          }
          if (mode == "video") {
            com.portal.pebblebridge.call.LiveCallManager.startVideoCall(ctx)
          } else {
            com.portal.pebblebridge.call.LiveCallManager.startVoiceCall(ctx)
          }
          ok("Started a live $mode call on the Portal.")
        }
      }
    },
    PortalCommand(
      "portal.end_call",
      "Use when the user says goodbye, asks to hang up, or wants to end the currently active live voice or video call on the Portal.",
    ) { _ ->
      val wasActive = com.portal.pebblebridge.call.LiveCallManager.isCallActive()
      if (wasActive) {
        com.portal.pebblebridge.call.LiveCallManager.endCall()
        ok("Ended the active call on the Portal.")
      } else {
        ok("No active call on the Portal.")
      }
    },
    PortalCommand(
      "portal.app_guide",
      "Use BEFORE building a Portal mini-app to learn the Portal's exact screen dimensions, HTML/CSS/JS WebView runtime rules, and window.PortalBridge JavaScript API.",
    ) { _ ->
      val dm = appContext?.resources?.displayMetrics
      val widthPx = dm?.widthPixels ?: 1280
      val heightPx = dm?.heightPixels ?: 800
      val density = dm?.density ?: 1f
      val cssW = (widthPx / density).toInt()
      val cssH = (heightPx / density).toInt()
      JSONObject()
        .put("screen_px", "${widthPx}x${heightPx}")
        .put("viewport_css_px", "${cssW}x${cssH}")
        .put("density", density.toDouble())
        .put("max_html_bytes", com.portal.pebblebridge.apps.MiniAppStore.MAX_HTML_BYTES)
        .put("max_apps", com.portal.pebblebridge.apps.MiniAppStore.MAX_APPS)
        .put("js_bridge", JSONObject()
          .put("window.PortalBridge.saveState(jsonString)", "Persist up to 64 KB of JSON state for this app")
          .put("window.PortalBridge.loadState()", "Returns saved JSON string or empty string")
          .put("window.PortalBridge.log(message)", "Write a debug line readable via portal.app_logs")
          .put("window.PortalBridge.sendToMuse(text)", "Send a chat message back to Muse")
          .put("window.PortalBridge.celebrate()", "Trigger the Portal robot celebration")
          .put("window.PortalBridge.closeApp()", "Exit back to the Portal Apps launcher"))
        .put(
          "tips",
          "Include <meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no'> and html,body{width:100%;height:100%;overflow:hidden}. " +
            "Design for the exact ${cssW}x${cssH} CSS viewport. Meta Portal runs Android 9 WebView (older Chromium): avoid CSS clamp() and flexbox gap (use margin + %/vw/vh/max-width instead). " +
            "Keep >=64px top padding so the floating top-right Apps/Home pill never overlaps controls, use dark-friendly high-contrast UI, and >=56px touch targets.",
        )
    },
    PortalCommand(
      "portal.app_run",
      "Run a Portal mini-app full-screen on the Portal. Either pass an already-installed 'id', OR pass 'id' + 'name' + self-contained 'html' (HTML/CSS/JS) to preview or install+run it immediately.",
      required = listOf(CommandParam("id", "string", "Short lowercase app id, e.g. 'pomodoro' or 'crypto-desk'.")),
      optional = listOf(
        CommandParam("name", "string", "Display name shown in the Portal Apps launcher."),
        CommandParam("html", "string", "Self-contained HTML/CSS/JS document (omit to launch an already-installed app)."),
        CommandParam("install", "boolean", "If true and html is provided, also save the app to the Portal Apps launcher. Default false."),
        CommandParam("description", "string", "Short 1-line description for the launcher card."),
        CommandParam("icon", "string", "Single emoji icon for the launcher card, e.g. '🍅'."),
      ),
    ) { p ->
      com.portal.pebblebridge.home.ScreenController.wake()
      if (com.portal.pebblebridge.call.LiveCallManager.isCallActive()) {
        com.portal.pebblebridge.call.LiveCallManager.setMinimized(true)
      }
      val id = p.optString("id").trim()
      val html = p.optString("html")
      if (html.isBlank()) {
        val res = com.portal.pebblebridge.apps.MiniAppManager.launchInstalled(id)
        val meta = res.getOrElse { throw CommandError(it.message ?: "Failed to launch app") }
        ok("Launched installed app '${meta.name}' (${meta.id}) on the Portal.")
      } else {
        val res = com.portal.pebblebridge.apps.MiniAppManager.runInline(
          id = id,
          name = p.optString("name", id),
          html = html,
          install = p.optBoolean("install", false),
          description = p.optString("description", ""),
          icon = p.optString("icon", "✨"),
        )
        val cleanId = res.getOrElse { throw CommandError(it.message ?: "Failed to run app") }
        ok("Running app '$cleanId' on the Portal.")
      }
    },
    PortalCommand(
      "portal.app_install",
      "Install or update a self-contained HTML/CSS/JS mini-app in the Portal Apps launcher so the user can open it anytime from App Mode.",
      required = listOf(
        CommandParam("id", "string", "Short lowercase app id, e.g. 'pomodoro'."),
        CommandParam("name", "string", "Display name for the launcher card."),
        CommandParam("html", "string", "Self-contained HTML/CSS/JS document (max 160 KB)."),
      ),
      optional = listOf(
        CommandParam("description", "string", "Short 1-line description for the launcher card."),
        CommandParam("icon", "string", "Single emoji icon, e.g. '✨'."),
        CommandParam("run", "boolean", "If true, launch the app immediately after installing. Default false."),
      ),
    ) { p ->
      val store = com.portal.pebblebridge.apps.MiniAppStore.get()
        ?: throw CommandError("App store not ready")
      val meta = runCatching {
        store.install(
          id = p.optString("id"),
          name = p.optString("name"),
          html = p.optString("html"),
          description = p.optString("description", ""),
          icon = p.optString("icon", "✨"),
          source = "muse",
        )
      }.getOrElse { throw CommandError(it.message ?: "Failed to install app") }
      val wantRun = p.optBoolean("run", false)
      val launched = if (wantRun) {
        if (com.portal.pebblebridge.call.LiveCallManager.isCallActive()) {
          com.portal.pebblebridge.call.LiveCallManager.setMinimized(true)
        }
        com.portal.pebblebridge.apps.MiniAppManager.launchInstalled(meta.id).isSuccess
      } else {
        false
      }
      ok(
        if (launched) "Installed and launched '${meta.name}' (${meta.id}) in Portal Apps."
        else "Installed '${meta.name}' (${meta.id}) in Portal Apps.",
      )
    },
    PortalCommand(
      "portal.app_list",
      "List all mini-apps installed on the Portal and which app (if any) is currently running.",
    ) { _ ->
      val store = com.portal.pebblebridge.apps.MiniAppStore.get()
      val items = JSONArray()
      store?.list()?.forEach { m ->
        items.put(JSONObject()
          .put("id", m.id)
          .put("name", m.name)
          .put("description", m.description)
          .put("icon", m.icon)
          .put("source", m.source)
          .put("size_bytes", m.sizeBytes))
      }
      val running = com.portal.pebblebridge.apps.MiniAppManager.state.value.runningApp
      JSONObject()
        .put("result", "${items.length()} apps installed.")
        .put("running_app", running?.id ?: JSONObject.NULL)
        .put("apps", items)
    },
    PortalCommand(
      "portal.app_remove",
      "Uninstall a mini-app from the Portal Apps launcher by its id.",
      required = listOf(CommandParam("id", "string", "The app id to remove.")),
    ) { p ->
      val id = p.optString("id").trim()
      val removed = com.portal.pebblebridge.apps.MiniAppManager.removeApp(id)
      ok(if (removed) "Removed app '$id'." else "App '$id' was not found.")
    },
    PortalCommand(
      "portal.app_logs",
      "Read recent console.log / error lines from the currently running or last-run Portal mini-app to debug issues.",
    ) { _ ->
      val lines = com.portal.pebblebridge.apps.MiniAppManager.getLogs()
      JSONObject()
        .put("result", "${lines.size} log lines.")
        .put("logs", JSONArray(lines))
    },
    PortalCommand(
      "portal.anilist_lists",
      "Use when asked about the user's anime lists on AniList or Portal Ani (what anime they are watching, planning to watch, completed, paused, or dropped).",
      optional = listOf(
        CommandParam("status", "string", "List status: CURRENT (or WATCHING), PLANNING, COMPLETED, PAUSED, DROPPED, REPEATING, or ALL. Default CURRENT."),
        CommandParam("query", "string", "Optional title or genre filter."),
        CommandParam("limit", "integer", "Max anime to return, 1 to 50. Default 25."),
        CommandParam("refresh", "boolean", "If true, bypass the 24h local cache and fetch fresh from AniList. Default false."),
      ),
    ) { p ->
      val req = JSONObject()
        .put("status", p.optString("status", "CURRENT"))
        .put("query", p.optString("query"))
        .put("limit", p.optInt("limit", 25).coerceIn(1, 50))
        .put("refresh", p.optBoolean("refresh", p.optBoolean("forceRefresh", false)))
      val res = PortalAniClient.call("lists", req)
      if (!res.optBoolean("ok", true)) throw CommandError(res.optString("error", "AniList lists lookup failed"))
      res
    },
    PortalCommand(
      "portal.anilist_airing",
      "Use when asked what anime episodes are airing today or this week on AniList or Portal Ani, or when the next episode airs.",
      optional = listOf(
        CommandParam("days", "integer", "Days ahead from today, 1 to 14. Default 7."),
        CommandParam("only_my_list", "boolean", "If true, only return episodes for anime on the user's AniList. Default false."),
        CommandParam("limit", "integer", "Max episodes to return, 1 to 50. Default 30."),
        CommandParam("refresh", "boolean", "If true, bypass the 24h local cache and fetch fresh from AniList. Default false."),
      ),
    ) { p ->
      val req = JSONObject()
        .put("days", p.optInt("days", 7).coerceIn(1, 14))
        .put("onlyMyList", p.optBoolean("only_my_list", p.optBoolean("onlyMyList", false)))
        .put("limit", p.optInt("limit", 30).coerceIn(1, 50))
        .put("refresh", p.optBoolean("refresh", p.optBoolean("forceRefresh", false)))
      val res = PortalAniClient.call("airing", req)
      if (!res.optBoolean("ok", true)) throw CommandError(res.optString("error", "AniList airing schedule lookup failed"))
      res
    },
    PortalCommand(
      "portal.anilist_search",
      "Use when asked to search for an anime on AniList or get details, synopsis, score, or airing status for an anime title via Portal Ani.",
      required = listOf(CommandParam("query", "string", "Anime title to search on AniList.")),
      optional = listOf(CommandParam("limit", "integer", "Max results, 1 to 10. Default 5.")),
    ) { p ->
      val query = p.optString("query").trim().ifEmpty { throw CommandError("query is empty") }
      val req = JSONObject()
        .put("query", query)
        .put("limit", p.optInt("limit", 5).coerceIn(1, 10))
      val res = PortalAniClient.call("search", req)
      if (!res.optBoolean("ok", true)) throw CommandError(res.optString("error", "AniList search failed"))
      res
    },
    PortalCommand(
      "portal.anilist_update",
      "Use when asked to update an anime on the user's AniList (mark episodes watched/progress, change status to WATCHING/PLANNING/COMPLETED/PAUSED/DROPPED, or score an anime).",
      required = listOf(CommandParam("media_id", "integer", "AniList media ID of the anime (use portal.anilist_search or portal.anilist_lists first if needed).")),
      optional = listOf(
        CommandParam("status", "string", "CURRENT (or WATCHING), PLANNING, COMPLETED, PAUSED, DROPPED, or REPEATING."),
        CommandParam("progress", "integer", "Number of episodes watched (>= 0)."),
        CommandParam("score", "number", "Score from 0 to 10."),
      ),
    ) { p ->
      val mediaId = p.optInt("media_id", p.optInt("mediaId", 0))
      if (mediaId <= 0) throw CommandError("media_id must be a positive integer")
      val req = JSONObject().put("mediaId", mediaId)
      p.optString("status").trim().takeIf { it.isNotEmpty() && it != "null" }?.let { req.put("status", it) }
      if (p.has("progress") && !p.isNull("progress")) {
        val prog = p.optInt("progress", -1)
        if (prog < 0) throw CommandError("progress must be an integer >= 0")
        req.put("progress", prog)
      }
      if (p.has("score") && !p.isNull("score")) {
        val sc = p.optDouble("score", -1.0)
        if (sc.isNaN() || sc !in 0.0..10.0) throw CommandError("score must be a number between 0 and 10")
        req.put("score", sc)
      }
      val res = PortalAniClient.call("update_list", req)
      if (!res.optBoolean("ok", true)) throw CommandError(res.optString("error", "AniList update failed"))
      res
    },
  )

  private val byName = all.associateBy { it.name }

  /**
   * `commands_v2` for `link.register`. `device.guide` is always included as read-only device
   * metadata (per `protocols/DEVICE.md`); `portal.*` action commands are included when [enabled].
   */
  fun registerSpec(enabled: Boolean = HomePrefs.settings.value.museCommands): JSONObject {
    val spec = JSONObject()
    spec.put(DeviceGuide.COMMAND, DeviceGuide.spec())
    if (!enabled) return spec
    for (c in all) {
      fun params(list: List<CommandParam>) = JSONObject().apply {
        list.forEach { put(it.name, JSONObject().put("type", it.type).put("description", it.description)) }
      }
      spec.put(c.name, JSONObject()
        .put("description", c.description)
        .put("required", params(c.required))
        .put("optional", params(c.optional))
        .put("timeout_ms", 30_000))
    }
    return spec
  }

  /** Runs a command and builds the link.result fields: ok + payload, or ok=false + error. */
  fun invoke(name: String, params: JSONObject?): JSONObject {
    val result = JSONObject()
    if (name == DeviceGuide.COMMAND) {
      return result.put("ok", true).put("payload", DeviceGuide.payload())
    }
    val command = byName[name]
    if (command == null || !HomePrefs.settings.value.museCommands) {
      return result.put("ok", false).put("error", "unsupported command: $name")
    }
    for (p in command.required) {
      if (params == null || !params.has(p.name)) return result.put("ok", false).put("error", "missing parameter: ${p.name}")
    }
    return try {
      result.put("ok", true).put("payload", command.run(params ?: JSONObject()))
    } catch (e: CommandError) {
      result.put("ok", false).put("error", e.message)
    } catch (e: Exception) {
      result.put("ok", false).put("error", "failed: ${e.message}")
    }
  }
}
