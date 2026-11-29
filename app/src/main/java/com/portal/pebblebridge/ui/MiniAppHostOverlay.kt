package com.portal.pebblebridge.ui

import android.annotation.SuppressLint
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.portal.pebblebridge.apps.MiniAppManager
import com.portal.pebblebridge.apps.MiniAppMeta
import com.portal.pebblebridge.apps.MiniAppStore
import com.portal.pebblebridge.apps.RunningMiniApp
import com.portal.pebblebridge.home.DeviceEvent
import com.portal.pebblebridge.home.DeviceEvents
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.state.BridgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Top-level overlay hosting both the Portal OS App Launcher and active Muse-built WebView mini-apps.
 */
@Composable
fun MiniAppHostOverlay() {
  val host by MiniAppManager.state.collectAsState()
  val running = host.runningApp
  if (running != null) {
    androidx.compose.runtime.key(running.launchToken) {
      MiniAppRuntimeView(app = running)
    }
  } else if (host.launcherOpen) {
    AppLauncherView()
  }
}

@Composable
private fun AppLauncherView() {
  val store = MiniAppStore.get()
  val apps by (store?.apps ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
  val logs by MiniAppManager.logLines.collectAsState()
  var manageMode by remember { mutableStateOf(false) }
  var pendingDelete by remember { mutableStateOf<MiniAppMeta?>(null) }
  var showLogs by remember { mutableStateOf(false) }

  BackHandler(enabled = true) {
    if (manageMode) manageMode = false else MiniAppManager.closeLauncher()
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color(0xFA0B0C10))
      .clickable(
        indication = null,
        interactionSource = remember { MutableInteractionSource() },
      ) { /* consume underlying touches */ },
  ) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 22.dp)) {
      // OS-style Top Bar
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Box(
            modifier = Modifier
              .size(12.dp)
              .background(Color(0xFF34D399), CircleShape),
          )
          Text(
            text = "Portal Apps",
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
          )
          Box(
            modifier = Modifier
              .background(Color(0xFF27272A), RoundedCornerShape(8.dp))
              .padding(horizontal = 10.dp, vertical = 4.dp),
          ) {
            Text("${apps.size} installed", color = Color(0xFFD4D4D8), fontSize = 12.sp)
          }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          if (logs.isNotEmpty()) {
            OutlinedButton(
              onClick = { showLogs = true },
              modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Logs", fontSize = 14.sp) }
          }
          OutlinedButton(
            onClick = { manageMode = !manageMode },
            colors = ButtonDefaults.outlinedButtonColors(
              contentColor = if (manageMode) Color(0xFFFBBF24) else Color(0xFFE4E4E7),
            ),
            modifier = Modifier.heightIn(min = 48.dp),
          ) {
            Text(if (manageMode) "Done" else "Manage", fontSize = 14.sp)
          }
          Button(
            onClick = { MiniAppManager.closeLauncher() },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF27272A), contentColor = Color.White),
            modifier = Modifier.heightIn(min = 48.dp),
          ) {
            Text("Home", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
          }
        }
      }

      Spacer(modifier = Modifier.height(20.dp))

      if (apps.isEmpty()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
          Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("No apps installed yet", color = Color(0xFFE4E4E7), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(
              "Ask Muse: \"Build a Pomodoro timer app and install it on my Portal\"",
              color = Color(0xFFA1A1AA),
              fontSize = 15.sp,
            )
          }
        }
      } else {
        LazyVerticalGrid(
          columns = GridCells.Adaptive(minSize = 260.dp),
          modifier = Modifier.weight(1f).fillMaxWidth(),
          contentPadding = PaddingValues(bottom = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(18.dp),
          verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
          items(apps, key = { it.id }) { app ->
            AppTileCard(
              app = app,
              manageMode = manageMode,
              onLaunch = { MiniAppManager.launchInstalled(app.id) },
              onDelete = { pendingDelete = app },
            )
          }
        }
      }

      // Bottom Muse tip strip
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .background(Color(0xFF14151B), RoundedCornerShape(12.dp))
          .border(1.dp, Color(0xFF27272A), RoundedCornerShape(12.dp))
          .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Tip: Ask Muse to build & install any mini-app on your Portal (e.g. Pomodoro, crypto ticker, notes, retro game).",
          color = Color(0xFFA1A1AA),
          fontSize = 13.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }

  pendingDelete?.let { target ->
    AlertDialog(
      onDismissRequest = { pendingDelete = null },
      title = { Text("Remove ${target.name}?") },
      text = { Text("This deletes the app (${target.id}) and its saved local state from your Portal.") },
      confirmButton = {
        Button(
          onClick = {
            MiniAppManager.removeApp(target.id)
            pendingDelete = null
          },
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
        ) { Text("Remove") }
      },
      dismissButton = {
        TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
      },
    )
  }

  if (showLogs) {
    AlertDialog(
      onDismissRequest = { showLogs = false },
      title = { Text("Last App Console Logs") },
      text = {
        val scroll = rememberScrollState()
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .height(260.dp)
            .background(Color(0xFF09090B), RoundedCornerShape(8.dp))
            .padding(10.dp)
            .verticalScroll(scroll),
        ) {
          Text(
            text = logs.joinToString("\n").ifBlank { "(no logs)" },
            color = Color(0xFFD4D4D8),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
          )
        }
      },
      confirmButton = {
        TextButton(onClick = { showLogs = false }) { Text("Close") }
      },
    )
  }
}

@Composable
private fun AppTileCard(
  app: MiniAppMeta,
  manageMode: Boolean,
  onLaunch: () -> Unit,
  onDelete: () -> Unit,
) {
  val cardShape = RoundedCornerShape(20.dp)
  val isMuse = app.source != "builtin"
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .heightIn(min = 204.dp)
      .clip(cardShape)
      .background(Color(0xFF18181B))
      .border(1.dp, if (manageMode) Color(0x66FBBF24) else Color(0xFF27272A), cardShape)
      .clickable(enabled = !manageMode, onClick = onLaunch)
      .padding(18.dp)
      .semantics { contentDescription = "App ${app.name}" },
    verticalArrangement = Arrangement.SpaceBetween,
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.Top,
    ) {
      Box(
        modifier = Modifier
          .size(54.dp)
          .clip(RoundedCornerShape(14.dp))
          .background(if (isMuse) Color(0x3334D399) else Color(0x3360A5FA)),
        contentAlignment = Alignment.Center,
      ) {
        Text(app.icon, fontSize = 28.sp)
      }
      Box(
        modifier = Modifier
          .background(
            if (isMuse) Color(0x2234D399) else Color(0x2260A5FA),
            RoundedCornerShape(6.dp),
          )
          .padding(horizontal = 8.dp, vertical = 3.dp),
      ) {
        Text(
          text = if (isMuse) "Muse" else "Built-in",
          color = if (isMuse) Color(0xFF6EE7B7) else Color(0xFF93C5FD),
          fontSize = 11.sp,
          fontWeight = FontWeight.SemiBold,
        )
      }
    }

    Column {
      Text(
        text = app.name,
        color = Color.White,
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (app.description.isNotBlank()) {
        Spacer(modifier = Modifier.height(3.dp))
        Text(
          text = app.description,
          color = Color(0xFFA1A1AA),
          fontSize = 13.sp,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          lineHeight = 17.sp,
        )
      }
    }

    if (manageMode) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("${(app.sizeBytes / 1024).coerceAtLeast(1)} KB", color = Color(0xFF71717A), fontSize = 12.sp)
        Button(
          onClick = onDelete,
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626), contentColor = Color.White),
          contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
          modifier = Modifier.heightIn(min = 48.dp),
        ) {
          Text("Remove", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

private class PortalWebBridge(private val appId: String) {
  companion object {
    private const val MAX_CHAT_CHARS = 2_000
    private const val SEND_COOLDOWN_MS = 2_000L
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val lastSendMs = java.util.concurrent.atomic.AtomicLong(0L)

  fun dispose() {
    scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
  }

  @JavascriptInterface
  fun saveState(json: String?): Boolean {
    if (json == null) return false
    return MiniAppManager.saveAppState(appId, json)
  }

  @JavascriptInterface
  fun loadState(): String = MiniAppManager.loadAppState(appId)

  @JavascriptInterface
  fun log(message: String?) {
    if (!message.isNullOrEmpty()) MiniAppManager.appendLog("APP", message)
  }

  @JavascriptInterface
  fun celebrate() {
    DeviceEvents.emit(DeviceEvent.Celebrate)
  }

  @JavascriptInterface
  fun sendToMuse(text: String?): Boolean {
    val clean = text?.trim()?.take(MAX_CHAT_CHARS) ?: return false
    if (clean.isEmpty()) return false
    val client = MuseLinkClient.activeInstance ?: return false
    val now = System.currentTimeMillis()
    val prev = lastSendMs.get()
    if (now - prev < SEND_COOLDOWN_MS || !lastSendMs.compareAndSet(prev, now)) return false
    val session = BridgeRepository.config.value.museSessionId
    scope.launch {
      runCatching { client.sendChat(clean, session) }
        .onFailure { MiniAppManager.appendLog("ERROR", "sendToMuse failed: ${it.message}") }
    }
    return true
  }

  @JavascriptInterface
  fun closeApp() {
    MiniAppManager.closeRunningApp("app_requested", returnToLauncher = true)
  }
}

private fun isBlockedMiniAppRequest(uri: android.net.Uri?): Boolean {
  if (uri == null) return true
  val scheme = uri.scheme?.lowercase() ?: return true
  if (scheme == "about" || scheme == "data" || scheme == "blob") return false
  if (scheme != "https" && scheme != "http") return true
  val host = uri.host?.lowercase() ?: return true
  if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]" || host == "0.0.0.0") return true
  if (host.endsWith(".local") || host.endsWith(".internal")) return true
  if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) return true
  if (host.startsWith("172.")) {
    val second = host.split('.').getOrNull(1)?.toIntOrNull()
    if (second != null && second in 16..31) return true
  }
  if (host.startsWith("100.")) {
    val second = host.split('.').getOrNull(1)?.toIntOrNull()
    if (second != null && second in 64..127) return true
  }
  return false
}

private fun appOriginHost(appId: String): String {
  val digest = java.security.MessageDigest.getInstance("SHA-256")
    .digest(appId.toByteArray(Charsets.UTF_8))
  val hex = digest.take(8).joinToString("") { "%02x".format(it) }
  return "app-$hex.portal-app.local"
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MiniAppRuntimeView(app: RunningMiniApp) {
  val view = LocalView.current
  DisposableEffect(view) {
    val prev = view.keepScreenOn
    view.keepScreenOn = true
    onDispose { view.keepScreenOn = prev }
  }

  BackHandler(enabled = true) {
    MiniAppManager.closeRunningApp("back_pressed", returnToLauncher = true)
  }

  val appHost = remember(app.id) { appOriginHost(app.id) }
  val baseUrl = remember(appHost) { "https://$appHost/" }
  val bridge = remember(app.launchToken) { PortalWebBridge(app.id) }

  DisposableEffect(app.launchToken) {
    onDispose { bridge.dispose() }
  }

  Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    AndroidView(
      factory = { ctx ->
        WebView(ctx).apply {
          layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
          )
          setBackgroundColor(android.graphics.Color.BLACK)
          settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
          }
          addJavascriptInterface(bridge, "PortalBridge")
          webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
              val level = cm.messageLevel()?.name ?: "LOG"
              MiniAppManager.appendLog(level, "${cm.message()} (line ${cm.lineNumber()})")
              return true
            }
          }
          webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
              val uri = request?.url ?: return true
              return uri.toString() != "about:blank"
            }

            override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?,
            ): android.webkit.WebResourceResponse? {
              val uri = request?.url
              if (uri != null && uri.scheme?.lowercase() == "https" && uri.host?.lowercase() == appHost) {
                return null
              }
              if (isBlockedMiniAppRequest(uri)) {
                return android.webkit.WebResourceResponse(
                  "text/plain",
                  "UTF-8",
                  403,
                  "Forbidden",
                  emptyMap(),
                  java.io.ByteArrayInputStream(ByteArray(0)),
                )
              }
              return null
            }
          }
          loadDataWithBaseURL(baseUrl, app.html, "text/html", "UTF-8", null)
        }
      },
      onRelease = { wv ->
        bridge.dispose()
        wv.stopLoading()
        wv.webChromeClient = null
        wv.webViewClient = WebViewClient()
        wv.removeJavascriptInterface("PortalBridge")
        wv.loadUrl("about:blank")
        wv.clearHistory()
        wv.removeAllViews()
        wv.destroy()
      },
      modifier = Modifier.fillMaxSize(),
    )

    // Floating semi-transparent OS navigation pill in top-right corner (>=48dp touch targets)
    Row(
      modifier = Modifier
        .align(Alignment.TopEnd)
        .padding(top = 12.dp, end = 16.dp)
        .clip(RoundedCornerShape(999.dp))
        .background(Color(0xBB18181B))
        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(999.dp))
        .padding(horizontal = 10.dp, vertical = 2.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = app.name,
        color = Color(0xFFD4D4D8),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
          .padding(start = 8.dp, end = 4.dp)
          .widthIn(max = 180.dp),
      )
      TextButton(
        onClick = { MiniAppManager.closeRunningApp("user_launcher", returnToLauncher = true) },
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = Modifier.heightIn(min = 48.dp),
      ) {
        Text("Apps", color = Color(0xFF93C5FD), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
      }
      TextButton(
        onClick = { MiniAppManager.closeRunningApp("user_home", returnToLauncher = false) },
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = Modifier.heightIn(min = 48.dp),
      ) {
        Text("Home", color = Color(0xFFFCA5A5), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
      }
    }
  }
}
