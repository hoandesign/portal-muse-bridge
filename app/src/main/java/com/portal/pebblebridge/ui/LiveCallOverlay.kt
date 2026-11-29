package com.portal.pebblebridge.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.portal.pebblebridge.call.LiveCallManager
import com.portal.pebblebridge.call.LiveCallMode
import com.portal.pebblebridge.call.LiveCallPhase
import kotlinx.coroutines.delay

/**
 * Full-screen overlay for active Meta Muse Live Voice and Live Video calls on Meta Portal.
 */
@Composable
fun LiveCallOverlay() {
  val call by LiveCallManager.state.collectAsState()
  if (call.phase == LiveCallPhase.IDLE) return

  val context = LocalContext.current

  // Prevent Back button from hiding an active call behind HomeScreen/BridgeScreen.
  BackHandler(enabled = true) {
    if (call.phase == LiveCallPhase.ERROR) {
      LiveCallManager.dismissError()
    }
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

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color(0xF209090B))
      .clickable(
        indication = null,
        interactionSource = remember { MutableInteractionSource() },
      ) { /* consume pointer events so underlying screens cannot be tapped */ },
  ) {
    if (call.mode == LiveCallMode.VIDEO && call.phase != LiveCallPhase.ERROR) {
      val videoModifier = if (call.videoWidth > 0 && call.videoHeight > 0) {
        Modifier
          .align(Alignment.Center)
          .aspectRatio(call.videoWidth.toFloat() / call.videoHeight.toFloat())
      } else {
        Modifier.fillMaxSize()
      }
      AndroidView(
        factory = { ctx ->
          SurfaceView(ctx).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
              override fun surfaceCreated(holder: SurfaceHolder) {
                LiveCallManager.attachVideoSurface(holder.surface)
              }
              override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // Keep existing decoder on layout pass; LiveVideoCall skips duplicate attach.
              }
              override fun surfaceDestroyed(holder: SurfaceHolder) {
                LiveCallManager.detachVideoSurface()
              }
            })
          }
        },
        modifier = videoModifier,
      )
    }

    // Top status bar
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .align(Alignment.TopCenter)
        .background(Color(0x99000000))
        .padding(horizontal = 24.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.semantics {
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
          text = if (call.mode == LiveCallMode.VIDEO) "Muse Live Video Call" else "Muse Live Voice Call",
          color = Color.White,
          fontSize = 16.sp,
          fontWeight = FontWeight.Bold,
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
      if (elapsedText.isNotEmpty()) {
        Text(elapsedText, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
      }
    }

    // Center content for Voice Call or Error
    if (call.phase == LiveCallPhase.ERROR) {
      Column(
        modifier = Modifier
          .align(Alignment.Center)
          .padding(32.dp)
          .background(Color(0xFF27272A), RoundedCornerShape(16.dp))
          .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text("Call Could Not Start", color = Color(0xFFF87171), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(
          call.lastError ?: "Unknown error",
          color = Color(0xFFE4E4E7),
          fontSize = 14.sp,
          textAlign = TextAlign.Center,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          OutlinedButton(
            onClick = { LiveCallManager.dismissError() },
            modifier = Modifier.heightIn(min = 52.dp),
          ) { Text("Close") }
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
            modifier = Modifier.heightIn(min = 52.dp),
          ) { Text("Retry") }
        }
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
        if (call.transcript.isNotEmpty()) {
          val scroll = rememberScrollState()
          LaunchedEffect(call.transcript.size, call.transcript.lastOrNull()?.text?.length) {
            scroll.scrollTo(scroll.maxValue)
          }
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .height(200.dp)
              .background(Color(0xCC18181B), RoundedCornerShape(14.dp))
              .padding(16.dp)
              .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            for (turn in call.transcript) {
              val isUser = turn.speaker == com.portal.pebblebridge.call.TranscriptSpeaker.USER
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .background(
                    if (isUser) Color(0x3338BDF8) else Color(0x2234D399),
                    RoundedCornerShape(10.dp),
                  )
                  .padding(horizontal = 12.dp, vertical = 8.dp),
              ) {
                Text(
                  text = if (isUser) "You" else "Muse",
                  color = if (isUser) Color(0xFF7DD3FC) else Color(0xFF6EE7B7),
                  fontSize = 12.sp,
                  fontWeight = FontWeight.Bold,
                )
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
