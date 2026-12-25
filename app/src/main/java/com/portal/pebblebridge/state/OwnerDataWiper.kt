package com.portal.pebblebridge.state

import com.portal.pebblebridge.apps.MiniAppManager
import com.portal.pebblebridge.apps.MiniAppStore
import com.portal.pebblebridge.ble.MuseBleManager
import com.portal.pebblebridge.call.LiveCallManager
import com.portal.pebblebridge.home.Assistant
import com.portal.pebblebridge.home.History
import com.portal.pebblebridge.home.Playback
import com.portal.pebblebridge.home.Timers
import com.portal.pebblebridge.home.WakeWordEngine
import com.portal.pebblebridge.muse.MuseErrorReporter
import com.portal.pebblebridge.muse.MuseLinkClient
import com.portal.pebblebridge.muse.MuseServerHosts
import com.portal.pebblebridge.muse.RefreshGate
import com.portal.pebblebridge.muse.Speaker

/**
 * Wipes Muse pairing credentials and all owner-derived Portal data on unpair or reset
 * (upstream #589, #595, #518), safe for both Android runtime and pure JVM unit tests.
 */
object OwnerDataWiper {

  fun wipeMusePairingAndOwnerData(
    clearDeveloperSdkToken: Boolean = false,
    restartBlePairing: Boolean = true,
  ) {
    runCatching { LiveCallManager.endCall() }
    runCatching { MiniAppManager.closeRunningApp("unpair") }
    runCatching { MiniAppManager.clearLogsForWipe() }
    runCatching { Speaker.stop() }
    runCatching { Assistant.cancel() }
    runCatching { WakeWordEngine.cancelActiveCapture() }

    BridgeRepository.bumpPairingEpoch()
    val current = BridgeRepository.config.value
    BridgeRepository.updateConfig(
      current.copy(
        developerSdkToken = if (clearDeveloperSdkToken) "" else current.developerSdkToken,
        museAccessToken = "",
        museRefreshToken = "",
        museNoiseHost = "",
        musePreferredVmId = "",
        museSessionId = "",
        museApiUrl = MuseServerHosts.DEFAULT_API_URL,
      )
    )
    BridgeRepository.setPaired(false)
    BridgeRepository.setMuseName(null)
    BridgeRepository.updateMuseUnreachable(false, recovered = false)
    MuseBleManager.activeInstance?.let { BridgeRepository.nodeId = it.nodeId }
    RefreshGate.reset()

    BridgeRepository.clearNotes()
    History.wipeNow()
    Timers.wipeNow()
    Playback.wipeNow()
    runCatching { MiniAppStore.get()?.wipeUserApps() }
    runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
    runCatching { android.webkit.CookieManager.getInstance().removeAllCookies(null) }
    MuseErrorReporter.clear()
    runCatching { MuseLinkClient.activeInstance?.onUnpaired() }
    if (restartBlePairing) {
      runCatching { MuseBleManager.activeInstance?.restartPairingMode() }
    }
  }
}
