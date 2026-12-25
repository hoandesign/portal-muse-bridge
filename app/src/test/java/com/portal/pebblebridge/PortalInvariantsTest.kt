package com.portal.pebblebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Deterministic Stage 1 repository invariants derived from historical Meta Portal
 * (Android 9 / API 28) escaped bugs and recurring code-review findings.
 *
 * These checks run in `./gradlew testDebugUnitTest` at zero model cost before any
 * review subagent is invoked.
 */
class PortalInvariantsTest {

  private fun mainKotlinDir(): File {
    val candidates = listOf(
      File("src/main/java/com/portal/pebblebridge"),
      File("app/src/main/java/com/portal/pebblebridge"),
    )
    return candidates.firstOrNull { it.isDirectory }
      ?: error("Could not locate main Kotlin source directory from ${File(".").absolutePath}")
  }

  private fun allMainKotlinFiles(): List<File> =
    mainKotlinDir().walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

  /**
   * Strip `//` line comments and `/* ... */` block comments without truncating URL schemes
   * such as `wss://` or `https://`.
   */
  private fun stripComments(source: String): String =
    source
      .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
      .replace(Regex("(?m)(?:^|\\s)//.*$"), "")

  @Test
  fun noDatagramSocketConnectOnApi28() {
    // Escaped Bug E6 (PR #3): DatagramSocket.connect() fails on Meta Portal API 28 UDP ICE.
    val connectPattern = Regex("""\b(?:DatagramSocket\s*\([^)]*\)\s*\.connect|socket\s*\.connect|udpSocket\s*\.connect)\s*\(""")
    val violations = allMainKotlinFiles().mapNotNull { file ->
      val code = stripComments(file.readText())
      if (connectPattern.containsMatchIn(code)) file.name else null
    }
    assertTrue(
      "Forbidden DatagramSocket.connect() found (breaks Portal API 28 UDP ICE — use unconnected DatagramSocket + DatagramPacket(data, size, addr, port)): $violations",
      violations.isEmpty(),
    )
  }

  @Test
  fun webViewAndroidViewsMustSetMatchParentAndOnRelease() {
    // Escaped Bugs E8 & E10 (PR #4): Compose AndroidView WebView collapses to ~100px without
    // MATCH_PARENT LayoutParams and leaks Chromium resources without onRelease teardown.
    val webViewFiles = allMainKotlinFiles().filter { file ->
      val code = stripComments(file.readText())
      code.contains("AndroidView(") && code.contains("WebView(")
    }
    assertTrue("Expected at least one Compose AndroidView WebView host file", webViewFiles.isNotEmpty())
    for (file in webViewFiles) {
      val code = stripComments(file.readText())
      assertTrue(
        "${file.name}: Compose AndroidView hosting WebView must set LayoutParams.MATCH_PARENT",
        code.contains("MATCH_PARENT"),
      )
      assertTrue(
        "${file.name}: Compose AndroidView hosting WebView must define onRelease teardown",
        code.contains("onRelease"),
      )
      assertTrue(
        "${file.name}: WebView host must implement shouldInterceptRequest to block loopback/LAN/file SSRF",
        code.contains("shouldInterceptRequest"),
      )
    }
  }

  @Test
  fun builtInMiniAppsMustAvoidAndroid9UnsupportedCss() {
    // Escaped Bug E9 (PR #4): Android 9 Chromium WebView (v69-74) does not support CSS clamp()
    // (Chrome 79) or flexbox gap (Chrome 84).
    val storeFile = File(mainKotlinDir(), "apps/MiniAppStore.kt")
    assertTrue("MiniAppStore.kt must exist", storeFile.isFile)
    val content = storeFile.readText()
    assertFalse(
      "MiniAppStore.kt built-in HTML must not use CSS clamp() (unsupported on Android 9 WebView)",
      Regex("""\bclamp\s*\(""").containsMatchIn(content),
    )
    assertFalse(
      "MiniAppStore.kt built-in HTML must not use CSS flex gap: (unsupported on Android 9 WebView)",
      Regex("""(?m)(?:^|[;{]\s*)(?:row-|column-)?gap\s*:""").containsMatchIn(content),
    )
  }

  @Test
  fun museNoiseLinkIncludesHatchWebAppIdAndNoGlobalMuseGadgetHeader() {
    // Escaped Bug E5 (PR #3): Muse VM rejects /voice/* calls unless Noise WS has app_id=hatch-web
    // and requests do not globally inject x-app-id: musegadget.
    val linkFile = File(mainKotlinDir(), "muse/MuseLinkClient.kt")
    assertTrue("MuseLinkClient.kt must exist", linkFile.isFile)
    val code = stripComments(linkFile.readText())
    assertTrue(
      "MuseLinkClient.kt must include app_id=hatch-web on the Noise WebSocket URL",
      code.contains("app_id=hatch-web"),
    )
    assertFalse(
      "MuseLinkClient.kt must not hardcode x-app-id: musegadget header (rejected by /voice/*)",
      Regex("""["']x-app-id["']\s*(?:to|,)\s*["']musegadget["']""", RegexOption.IGNORE_CASE)
        .containsMatchIn(code),
    )
  }

  @Test
  fun homeScreenUsesFourShadeGbPaletteOnly() {
    // AGENTS.md Home Screen Rule: every color on HomeScreen & PixelRobot must come from GB.*
    // (defined in Pixel.kt) so all PixelThemes stay consistent.
    val checkedFiles = listOf(
      File(mainKotlinDir(), "ui/home/HomeScreen.kt"),
      File(mainKotlinDir(), "ui/home/PixelRobot.kt"),
    )
    val hardcodedColor = Regex("""\bColor\s*\(\s*0x[0-9A-Fa-f]{6,8}\s*\)""")
    for (file in checkedFiles) {
      assertTrue("${file.name} must exist", file.isFile)
      val code = stripComments(file.readText())
      assertFalse(
        "${file.name}: hardcoded Color(0x...) breaks 4-shade PixelTheme — use GB.Darkest/Dark/Light/Lightest",
        hardcodedColor.containsMatchIn(code),
      )
    }
  }

  @Test
  fun noDirectSecretTokenLogging() {
    // Recurring finding (PRs #1-#4): never log raw accessToken, refreshToken, or bot tokens.
    val secretLogPattern = Regex(
      """\bLog\.[vdiwe]\s*\([^)\n]*\$(?:accessToken|refreshToken|botToken|sdkToken|museSdkToken|provisionPayload)\b(?!\.(?:length|isBlank|isNotBlank|isEmpty))"""
    )
    val violations = allMainKotlinFiles().mapNotNull { file ->
      val code = stripComments(file.readText())
      if (secretLogPattern.containsMatchIn(code)) file.name else null
    }
    assertTrue(
      "Direct secret/token interpolation inside Log.* call found in: $violations",
      violations.isEmpty(),
    )
  }

  @Test
  fun liveCallsMustOmitMcuWearableDeviceClass() {
    // Upstream #580 / #587: sending device="mcu-wearable" on live calls drops opening speech.
    val callFiles = listOf(
      File(mainKotlinDir(), "call/LiveVoiceCall.kt"),
      File(mainKotlinDir(), "call/LiveVideoCall.kt"),
    )
    for (file in callFiles) {
      assertTrue("${file.name} must exist", file.isFile)
      val code = stripComments(file.readText())
      assertFalse(
        "${file.name}: live call admissions must omit mcu-wearable device class (upstream #580, #587)",
        code.contains("mcu-wearable"),
      )
    }
  }

  @Test
  fun liveVoiceCallsUseGadgetApiService6() {
    // Upstream PRs #879 / #882: gadget live voice calls moved to /api/gadget/voice/calls* on SERVICE_GADGET (6).
    val voiceFile = File(mainKotlinDir(), "call/LiveVoiceCall.kt")
    assertTrue("LiveVoiceCall.kt must exist", voiceFile.isFile)
    val code = stripComments(voiceFile.readText())
    assertTrue(
      "LiveVoiceCall.kt must use /api/gadget/voice/calls",
      code.contains("/api/gadget/voice/calls"),
    )
    assertTrue(
      "LiveVoiceCall.kt must use /api/gadget/voice/calls/end",
      code.contains("/api/gadget/voice/calls/end"),
    )
    assertTrue(
      "LiveVoiceCall.kt must route Gadget API voice calls on NoiseServiceType.GADGET",
      code.contains("NoiseServiceType.GADGET"),
    )
  }

  @Test
  fun tokenClientsMustDisableUncheckedAutoRedirects() {
    // Upstream #565 / #570 / #574: token-bearing OkHttp clients must use withSameOriginRedirects().
    val clientFiles = listOf(
      File(mainKotlinDir(), "muse/MuseLinkClient.kt"),
      File(mainKotlinDir(), "muse/MuseDeliveryClient.kt"),
    )
    for (file in clientFiles) {
      assertTrue("${file.name} must exist", file.isFile)
      val code = stripComments(file.readText())
      assertTrue(
        "${file.name}: OkHttpClient must enable withSameOriginRedirects() so tokens never redirect cross-origin",
        code.contains("withSameOriginRedirects()"),
      )
    }
  }

  @Test
  fun voiceReplyGateMustDrainTakeFlushAfterEveryFeed() {
    // PR #11 (§2 #1): VoiceReplyGate.event(), .audio(), and .interrupt() populate
    // flushPlaying/flushWaiting; omitting takeFlush() drops or delays interruption flushes.
    val voiceFile = File(mainKotlinDir(), "call/LiveVoiceCall.kt")
    assertTrue("LiveVoiceCall.kt must exist", voiceFile.isFile)
    val lines = stripComments(voiceFile.readText()).lines()
    val feedPattern = Regex("""\breplyGate\.(?:event|audio|interrupt)\s*\(""")
    val violations = lines.mapIndexedNotNull { idx, line ->
      if (!feedPattern.containsMatchIn(line)) return@mapIndexedNotNull null
      val window = lines.subList(idx, minOf(idx + 4, lines.size)).joinToString("\n")
      if (window.contains("replyGate.takeFlush()")) null else "line ${idx + 1}: ${line.trim()}"
    }
    assertTrue(
      "Every replyGate.event()/audio()/interrupt() call must drain replyGate.takeFlush() immediately afterward: $violations",
      violations.isEmpty(),
    )
  }

  @Test
  fun liveCallManagerMustRouteStartFailedToError() {
    // PR #11 (§3 #2): LiveVoiceCall/LiveVideoCall invoke onEnded("start_failed: ...") before
    // returning Result.failure; both onEnded handlers must transition to LiveCallPhase.ERROR.
    val managerFile = File(mainKotlinDir(), "call/LiveCallManager.kt")
    assertTrue("LiveCallManager.kt must exist", managerFile.isFile)
    val code = stripComments(managerFile.readText())
    val handlerPattern = Regex("""reason\.startsWith\(\s*"start_failed:"\s*\)[\s\S]{0,220}LiveCallPhase\.ERROR""")
    val matches = handlerPattern.findAll(code).count()
    assertTrue(
      "LiveCallManager.kt must map start_failed: to LiveCallPhase.ERROR for both voice and video calls (found $matches)",
      matches >= 2,
    )
  }

  @Test
  fun callErrorsMustNotEchoJsonBodiesOrLogRawVideoExceptions() {
    // PR #11 (§2 #2, §4 #1): Never echo raw JSON error bodies or log raw server error.message.
    val formatterFile = File(mainKotlinDir(), "call/CallErrorFormatter.kt")
    assertTrue("CallErrorFormatter.kt must exist", formatterFile.isFile)
    val formatterCode = stripComments(formatterFile.readText())
    assertFalse(
      "CallErrorFormatter.kt must not log server error payloads directly",
      Regex("""\bLog\.[vdiwe]\s*\(""").containsMatchIn(formatterCode),
    )
    assertTrue(
      "CallErrorFormatter.formatHttpError must suppress raw JSON bodies starting with '{'",
      formatterCode.contains("trimmed.startsWith(\"{\")") &&
        formatterCode.contains("\"\$route refused: HTTP \$status\""),
    )

    val videoFile = File(mainKotlinDir(), "call/LiveVideoCall.kt")
    assertTrue("LiveVideoCall.kt must exist", videoFile.isFile)
    val videoCode = stripComments(videoFile.readText())
    val rawVideoLog = Regex(
      "\\bLog\\.[vdiwe]\\s*\\([^)\\n]*(?:\\$(?:e|body|msg|detail)\\b(?!\\.javaClass)|\\$\\{(?:e|body|msg|detail)(?:\\.message)?\\}|,\\s*e\\s*\\))"
    )
    assertFalse(
      "LiveVideoCall.kt must not log raw exception/body/message values (use e.javaClass.simpleName and parsed reason/code)",
      rawVideoLog.containsMatchIn(videoCode),
    )
  }

  @Test
  fun vmWakeLimiterSyncEpochMustBeMonotonic() {
    // PR #11 (§2 #4, §3 #8, §4 #2): Stale pairingEpoch values must never rewind ownerEpoch or wipe holds.
    val limiterFile = File(mainKotlinDir(), "muse/VmWakeLimiter.kt")
    assertTrue("VmWakeLimiter.kt must exist", limiterFile.isFile)
    val code = stripComments(limiterFile.readText())
    val start = code.indexOf("fun syncEpochLocked")
    assertTrue("VmWakeLimiter.syncEpochLocked not found", start >= 0)
    val openBrace = code.indexOf('{', start)
    assertTrue("VmWakeLimiter.syncEpochLocked missing opening brace", openBrace >= 0)
    var depth = 0
    var closeBrace = -1
    for (i in openBrace until code.length) {
      when (code[i]) {
        '{' -> depth++
        '}' -> {
          depth--
          if (depth == 0) {
            closeBrace = i
            break
          }
        }
      }
    }
    assertTrue("VmWakeLimiter.syncEpochLocked missing closing brace", closeBrace > openBrace)
    val body = code.substring(openBrace + 1, closeBrace)
    assertTrue(
      "VmWakeLimiter.syncEpochLocked must only advance on pairingEpoch > ownerEpoch",
      body.contains("pairingEpoch > ownerEpoch"),
    )
    assertTrue(
      "VmWakeLimiter.syncEpochLocked must reject stale epochs (return pairingEpoch == ownerEpoch)",
      body.contains("return pairingEpoch == ownerEpoch"),
    )
    assertFalse(
      "VmWakeLimiter.syncEpochLocked must not reset holds on != (allows epoch rewind)",
      body.contains("!="),
    )
  }
}
