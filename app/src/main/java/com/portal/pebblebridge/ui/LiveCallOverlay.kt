package com.portal.pebblebridge.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.portal.pebblebridge.call.LiveCallManager
import com.portal.pebblebridge.call.LiveCallMode
import com.portal.pebblebridge.call.LiveCallPhase
import com.portal.pebblebridge.call.LiveCallUiState
import com.portal.pebblebridge.call.TranscriptSpeaker
import com.portal.pebblebridge.call.TranscriptTurn
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Full-screen overlay (or draggable floating PiP thumbnail) for active Meta Muse Live Voice and Video calls.
 */
@Composable
fun LiveCallOverlay() {
  val call by LiveCallManager.state.collectAsState()
  if (call.phase == LiveCallPhase.IDLE) return

  val museName by com.portal.pebblebridge.state.BridgeRepository.museName.collectAsState()
  val displayMuse = museName ?: "Muse"
  val context = LocalContext.current
  val view = LocalView.current

  // Keep the Meta Portal screen awake while a call is active.
  DisposableEffect(view) {
    val prev = view.keepScreenOn
    view.keepScreenOn = true
    onDispose { view.keepScreenOn = prev }
  }

  var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(call.phase, call.startedAtMs) {
    while (call.phase == LiveCallPhase.ACTIVE && call.startedAtMs > 0L) {
      nowMs = System.currentTimeMillis()
      delay(1_000L)
    }
  }

  val elapsedText = remember(nowMs, call.startedAtMs, call.phase) {
    if (call.phase == LiveCallPhase.ACTIVE && call.startedAtMs > 0L) {
      val secs = ((nowMs - call.startedAtMs) / 1000L).coerceAtLeast(0L)
      String.format("%02d:%02d", secs / 60, secs % 60)
    } else {
      ""
    }
  }

  // Floating draggable Picture-in-Picture mode (lets user interact with Home / Mini-Apps underneath)
  if (call.minimized && call.phase != LiveCallPhase.ERROR) {
    FloatingCallPip(call = call, displayMuse = displayMuse, elapsedText = elapsedText)
    return
  }

  // Back minimizes an active call to PiP, or dismisses an error.
  BackHandler(enabled = true) {
    if (call.phase == LiveCallPhase.ERROR) {
      LiveCallManager.dismissError()
    } else {
      LiveCallManager.setMinimized(true)
    }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color(0xF509090B))
      .clickable(
        indication = null,
        interactionSource = remember { MutableInteractionSource() },
      ) { /* consume pointer events so underlying screens cannot be tapped */ },
  ) {
    // Top status bar
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .align(Alignment.TopCenter)
        .background(Color(0x99000000))
        .padding(horizontal = 24.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
          .weight(1f, fill = false)
          .semantics {
            contentDescription = "Call status: ${call.statusText.ifBlank { call.phase.name }}"
          },
      ) {
        val dotColor = when (call.phase) {
          LiveCallPhase.ACTIVE -> Color(0xFF34D399)
          LiveCallPhase.ERROR -> Color(0xFFF87171)
          else -> Color(0xFFFBBF24)
        }
        Box(modifier = Modifier.size(10.dp).background(dotColor, CircleShape))
        Text(
          text = if (call.mode == LiveCallMode.VIDEO) "$displayMuse Live Video Call" else "$displayMuse Live Voice Call",
          color = Color.White,
          fontSize = 16.sp,
          fontWeight = FontWeight.Bold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        Box(
          modifier = Modifier
            .background(Color(0x33FFFFFF), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
          Text(call.chatLabel, color = Color(0xFFE4E4E7), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
        if (call.statusText.isNotBlank()) {
          Text("· ${call.statusText}", color = Color(0xFFD4D4D8), fontSize = 13.sp)
        }
      }
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        if (elapsedText.isNotEmpty()) {
          Text(elapsedText, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        if (call.phase == LiveCallPhase.ACTIVE || call.phase == LiveCallPhase.CONNECTING) {
          OutlinedButton(
            onClick = { LiveCallManager.setMinimized(true) },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE4E4E7)),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            modifier = Modifier
              .heightIn(min = 44.dp)
              .semantics { contentDescription = "Minimize call to floating PiP" },
          ) {
            Text("PiP", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
          }
        }
      }
    }

    // Center content: Error, Video split-screen (rounded video left + transcript right), or Voice
    if (call.phase == LiveCallPhase.ERROR) {
      val errorShape = RoundedCornerShape(16.dp)
      Column(
        modifier = Modifier
          .align(Alignment.Center)
          .padding(32.dp)
          .widthIn(max = 720.dp)
          .background(Color(0xFF27272A), errorShape)
          .border(1.dp, Color(0x33FFFFFF), errorShape)
          .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Text(
          if (call.startedAtMs > 0L) "Call Interrupted" else "Call Could Not Start",
          color = Color(0xFFF87171),
          fontSize = 20.sp,
          fontWeight = FontWeight.Bold,
        )
        Text(
          call.lastError ?: "Unknown error",
          color = Color(0xFFE4E4E7),
          fontSize = 15.sp,
          lineHeight = 20.sp,
          textAlign = TextAlign.Center,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
          OutlinedButton(
            onClick = { LiveCallManager.dismissError() },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE4E4E7)),
            border = BorderStroke(1.dp, Color(0x66FFFFFF)),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
            modifier = Modifier.heightIn(min = 56.dp),
          ) { Text("Close", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
          Button(
            onClick = {
              val mode = call.mode
              LiveCallManager.dismissError()
              if (mode == LiveCallMode.VIDEO) {
                LiveCallManager.startVideoCall(context)
              } else {
                LiveCallManager.startVoiceCall(context)
              }
            },
            colors = ButtonDefaults.buttonColors(
              containerColor = Color(0xFF2563EB),
              contentColor = Color.White,
            ),
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp),
            modifier = Modifier.heightIn(min = 56.dp),
          ) { Text("Retry", fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }
      }
    } else if (call.mode == LiveCallMode.VIDEO) {
      Row(
        modifier = Modifier
          .fillMaxSize()
          .padding(start = 28.dp, end = 28.dp, top = 66.dp, bottom = 104.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        // Left: Rounded rectangle video card (TextureView supports native rounded clipping on API 28)
        Box(
          modifier = Modifier
            .weight(0.42f)
            .fillMaxHeight(),
          contentAlignment = Alignment.Center,
        ) {
          val ratio = if (call.videoWidth > 0 && call.videoHeight > 0) {
            (call.videoWidth.toFloat() / call.videoHeight.toFloat()).coerceIn(0.45f, 1.8f)
          } else {
            448f / 768f
          }
          val cardShape = RoundedCornerShape(24.dp)
          Box(
            modifier = Modifier
              .fillMaxHeight()
              .aspectRatio(ratio, matchHeightConstraintsFirst = true)
              .clip(cardShape)
              .background(Color(0xFF18181B))
              .border(1.5.dp, Color(0x33FFFFFF), cardShape),
            contentAlignment = Alignment.Center,
          ) {
            AndroidView(
              factory = { ctx ->
                TextureView(ctx).apply {
                  var activeSurface: Surface? = null
                  surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                      activeSurface?.release()
                      val s = Surface(st)
                      activeSurface = s
                      LiveCallManager.attachVideoSurface(s)
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                      LiveCallManager.detachVideoSurface()
                      activeSurface?.release()
                      activeSurface = null
                      return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                  }
                }
              },
              modifier = Modifier.fillMaxSize(),
            )
          }
        }

        // Right: Live Transcript panel
        TranscriptPanel(
          turns = call.transcript,
          displayMuse = displayMuse,
          emptyHint = if (call.muted) "Microphone is muted" else "Live transcript will appear here as you talk…",
          modifier = Modifier
            .weight(0.58f)
            .fillMaxHeight(),
        )
      }
    } else if (call.mode == LiveCallMode.VOICE) {
      Column(
        modifier = Modifier
          .align(Alignment.Center)
          .fillMaxWidth(0.84f)
          .padding(top = 64.dp, bottom = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        BridgeAvatar(modifier = Modifier.size(104.dp))
        Text(
          text = if (call.muted) "Microphone Muted" else if (call.phase == LiveCallPhase.ACTIVE) "Listening & Speaking Live" else call.statusText,
          color = if (call.muted) Color(0xFFFBBF24) else Color(0xFF34D399),
          fontSize = 15.sp,
          fontWeight = FontWeight.SemiBold,
        )
        TranscriptPanel(
          turns = call.transcript,
          displayMuse = displayMuse,
          emptyHint = "Speak naturally — live transcript appears here…",
          modifier = Modifier
            .fillMaxWidth()
            .height(220.dp),
        )
      }
    }

    // Bottom call controls (large 56dp Portal touch targets)
    if (call.phase != LiveCallPhase.ERROR) {
      Row(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .fillMaxWidth()
          .background(Color(0xAA000000))
          .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedButton(
          onClick = { LiveCallManager.toggleMute() },
          colors = ButtonDefaults.outlinedButtonColors(
            contentColor = if (call.muted) Color(0xFFFBBF24) else Color.White,
          ),
          modifier = Modifier
            .heightIn(min = 56.dp)
            .semantics { contentDescription = if (call.muted) "Unmute microphone" else "Mute microphone" },
        ) {
          Text(if (call.muted) "Unmute Mic" else "Mute Mic", fontSize = 15.sp)
        }

        if (call.mode == LiveCallMode.VOICE) {
          Spacer(modifier = Modifier.size(16.dp))
          OutlinedButton(
            onClick = { LiveCallManager.interruptMuse() },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF60A5FA)),
            modifier = Modifier
              .heightIn(min = 56.dp)
              .semantics { contentDescription = "Interrupt Muse" },
          ) {
            Text("Interrupt", fontSize = 15.sp)
          }
        }

        Spacer(modifier = Modifier.size(20.dp))

        Button(
          onClick = { LiveCallManager.endCall() },
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626), contentColor = Color.White),
          modifier = Modifier
            .heightIn(min = 56.dp)
            .semantics { contentDescription = "End live call" },
        ) {
          Text("End Call", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

@Composable
private fun TranscriptPanel(
  turns: List<TranscriptTurn>,
  displayMuse: String,
  emptyHint: String,
  modifier: Modifier = Modifier,
) {
  val panelShape = RoundedCornerShape(20.dp)
  Column(
    modifier = modifier
      .clip(panelShape)
      .background(Color(0xCC18181B))
      .border(1.dp, Color(0x22FFFFFF), panelShape)
      .padding(18.dp),
  ) {
    Text(
      text = "LIVE TRANSCRIPT",
      color = Color(0xFFA1A1AA),
      fontSize = 11.sp,
      fontWeight = FontWeight.Bold,
      letterSpacing = 1.sp,
    )
    Spacer(modifier = Modifier.height(12.dp))
    if (turns.isEmpty()) {
      Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
          text = emptyHint,
          color = Color(0xFF71717A),
          fontSize = 15.sp,
          textAlign = TextAlign.Center,
        )
      }
    } else {
      val scroll = rememberScrollState()
      LaunchedEffect(turns.size, turns.lastOrNull()?.text?.length) {
        scroll.scrollTo(scroll.maxValue)
      }
      Column(
        modifier = Modifier
          .fillMaxSize()
          .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        for (turn in turns) {
          val isUser = turn.speaker == TranscriptSpeaker.USER
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .background(
                if (isUser) Color(0x3338BDF8) else Color(0x2234D399),
                RoundedCornerShape(12.dp),
              )
              .padding(horizontal = 14.dp, vertical = 10.dp),
          ) {
            Text(
              text = if (isUser) "You" else displayMuse,
              color = if (isUser) Color(0xFF7DD3FC) else Color(0xFF6EE7B7),
              fontSize = 12.sp,
              fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
              text = turn.text,
              color = Color(0xFFF4F4F5),
              fontSize = 17.sp,
              lineHeight = 24.sp,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun FloatingCallPip(
  call: LiveCallUiState,
  displayMuse: String,
  elapsedText: String,
) {
  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val isVideo = call.mode == LiveCallMode.VIDEO
    val pipW = if (isVideo) 188.dp else 284.dp
    val pipH = if (isVideo) 280.dp else 112.dp
    val marginPx = with(density) { 16.dp.toPx() }
    val maxX = (with(density) { maxWidth.toPx() } - with(density) { pipW.toPx() } - marginPx).coerceAtLeast(marginPx)
    val maxY = (with(density) { maxHeight.toPx() } - with(density) { pipH.toPx() } - marginPx).coerceAtLeast(marginPx)

    var offsetX by remember(isVideo) { mutableFloatStateOf(maxX) }
    var offsetY by remember(isVideo) { mutableFloatStateOf(maxY) }
    val cardShape = RoundedCornerShape(22.dp)

    Box(
      modifier = Modifier
        .offset { IntOffset(offsetX.coerceIn(marginPx, maxX).roundToInt(), offsetY.coerceIn(marginPx, maxY).roundToInt()) }
        .width(pipW)
        .height(pipH)
        .shadow(14.dp, cardShape)
        .clip(cardShape)
        .background(Color(0xF014151A))
        .border(1.5.dp, if (call.muted) Color(0xFFFBBF24) else Color(0xFF34D399), cardShape)
        .pointerInput(isVideo, maxX, maxY) {
          detectDragGestures { change, dragAmount ->
            change.consume()
            offsetX = (offsetX + dragAmount.x).coerceIn(marginPx, maxX)
            offsetY = (offsetY + dragAmount.y).coerceIn(marginPx, maxY)
          }
        },
    ) {
      if (isVideo) {
        // Live H.264 thumbnail video (tapping expands to full screen)
        AndroidView(
          factory = { ctx ->
            TextureView(ctx).apply {
              var activeSurface: Surface? = null
              surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                  activeSurface?.release()
                  val s = Surface(st)
                  activeSurface = s
                  LiveCallManager.attachVideoSurface(s)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                  LiveCallManager.detachVideoSurface()
                  activeSurface?.release()
                  activeSurface = null
                  return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
              }
            }
          },
          modifier = Modifier
            .fillMaxSize()
            .clickable { LiveCallManager.setMinimized(false) },
        )

        // Top-left live badge + timer
        Row(
          modifier = Modifier
            .align(Alignment.TopStart)
            .padding(8.dp)
            .background(Color(0xAA000000), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Box(
            modifier = Modifier
              .size(7.dp)
              .background(if (call.muted) Color(0xFFFBBF24) else Color(0xFF34D399), CircleShape),
          )
          Text(
            text = elapsedText.ifBlank { "LIVE" },
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
          )
        }

        // Bottom mini-controls
        Row(
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(Color(0xCC09090B))
            .padding(horizontal = 4.dp, vertical = 2.dp),
          horizontalArrangement = Arrangement.SpaceEvenly,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          TextButton(
            onClick = { LiveCallManager.toggleMute() },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            modifier = Modifier.heightIn(min = 42.dp),
          ) {
            Text(
              if (call.muted) "Unmute" else "Mute",
              color = if (call.muted) Color(0xFFFBBF24) else Color.White,
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold,
            )
          }
          TextButton(
            onClick = { LiveCallManager.setMinimized(false) },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            modifier = Modifier.heightIn(min = 42.dp),
          ) {
            Text("Full", color = Color(0xFF93C5FD), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
          }
          TextButton(
            onClick = { LiveCallManager.endCall() },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            modifier = Modifier.heightIn(min = 42.dp),
          ) {
            Text("End", color = Color(0xFFF87171), fontSize = 11.sp, fontWeight = FontWeight.Bold)
          }
        }
      } else {
        // Floating draggable Voice Call card
        Column(
          modifier = Modifier
            .fillMaxSize()
            .clickable { LiveCallManager.setMinimized(false) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
          verticalArrangement = Arrangement.SpaceBetween,
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Row(
              modifier = Modifier.weight(1f, fill = false),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Box(
                modifier = Modifier
                  .size(9.dp)
                  .background(if (call.muted) Color(0xFFFBBF24) else Color(0xFF34D399), CircleShape),
              )
              Text(
                text = "$displayMuse Voice",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            Text(
              text = elapsedText.ifBlank { call.statusText },
              color = Color(0xFFD4D4D8),
              fontSize = 12.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1,
            )
          }

          val lastLine = call.transcript.lastOrNull()?.text.orEmpty()
          if (lastLine.isNotBlank()) {
            Text(
              text = lastLine,
              color = Color(0xFFA1A1AA),
              fontSize = 12.sp,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            TextButton(
              onClick = { LiveCallManager.toggleMute() },
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
              modifier = Modifier.heightIn(min = 40.dp),
            ) {
              Text(
                if (call.muted) "Unmute" else "Mute",
                color = if (call.muted) Color(0xFFFBBF24) else Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
              )
            }
            TextButton(
              onClick = { LiveCallManager.setMinimized(false) },
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
              modifier = Modifier.heightIn(min = 40.dp),
            ) {
              Text("Full", color = Color(0xFF93C5FD), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton(
              onClick = { LiveCallManager.endCall() },
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
              modifier = Modifier.heightIn(min = 40.dp),
            ) {
              Text("End", color = Color(0xFFF87171), fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
          }
        }
      }
    }
  }
}
