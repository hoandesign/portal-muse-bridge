package com.portal.pebblebridge.home

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Minimal Device Admin receiver used solely for `DevicePolicyManager.lockNow()` so Muse's
 * `portal.screen_off` command can physically power off the Meta Portal display.
 *
 * Enable once over ADB:
 * `adb shell dpm set-active-admin com.portal.pebblebridge/.home.ScreenOffAdminReceiver`
 */
class ScreenOffAdminReceiver : DeviceAdminReceiver()

enum class ScreenOffResult {
  /** `DevicePolicyManager.lockNow()` physically turned off the display. */
  HARDWARE_LOCKED,
  /** Device Admin not active (or `lockNow()` failed): fell back to full-screen blackout + min brightness. */
  BLACKOUT_FALLBACK,
}

/**
 * Coordinates turning the Meta Portal display off via `portal.screen_off`.
 *
 * State machine:
 * - `AWAKE` (`isBlackout = false`) --[`turnOff`, admin active & `lockNow()` succeeds]--> `AWAKE` (`HARDWARE_LOCKED`; display sleeps)
 * - `AWAKE` (`isBlackout = false`) --[`turnOff`, admin inactive or `lockNow()` throws]--> `BLACKOUT` (`isBlackout = true`, brightness 0, clear `FLAG_KEEP_SCREEN_ON`)
 * - `BLACKOUT` --[`wake()` on tap / back / timer ring / live call / show_message]--> `AWAKE` (`isBlackout = false`, brightness restored)
 */
object ScreenController {
  private const val TAG = "ScreenController"

  const val ADMIN_GRANT_COMMAND =
    "adb shell dpm set-active-admin com.portal.pebblebridge/.home.ScreenOffAdminReceiver"

  private val _isBlackout = MutableStateFlow(false)
  val isBlackout: StateFlow<Boolean> = _isBlackout.asStateFlow()

  /** Test hook to override hardware `lockNow()` without needing a real DevicePolicyManager. */
  internal var hardwareLockOverride: ((Context?) -> Boolean)? = null

  fun adminComponent(context: Context): ComponentName =
    ComponentName(context.applicationContext, ScreenOffAdminReceiver::class.java)

  fun isDeviceAdminActive(context: Context): Boolean {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      ?: return false
    return runCatching { dpm.isAdminActive(adminComponent(context)) }.getOrDefault(false)
  }

  /**
   * Turns off the Portal screen. Attempts hardware sleep via `DevicePolicyManager.lockNow()` first;
   * if Device Admin is not enabled (or fails), activates full-screen blackout + minimum brightness
   * and clears `FLAG_KEEP_SCREEN_ON` so Android can sleep on its own timeout.
   */
  fun turnOff(context: Context?): ScreenOffResult {
    // Close any open mini-app/launcher so WebView keepScreenOn doesn't hold the display awake.
    runCatching {
      com.portal.pebblebridge.apps.MiniAppManager.closeRunningApp(reason = "screen_off", returnToLauncher = false)
      com.portal.pebblebridge.apps.MiniAppManager.closeLauncher()
    }

    val override = hardwareLockOverride
    val locked = if (override != null) {
      runCatching { override(context) }.getOrDefault(false)
    } else if (context != null) {
      tryHardwareLock(context)
    } else {
      false
    }
    if (locked) {
      _isBlackout.value = false
      DeviceEvents.emit(DeviceEvent.ScreenOff(hardwareLocked = true))
      Log.i(TAG, "Portal screen turned off via DevicePolicyManager.lockNow()")
      return ScreenOffResult.HARDWARE_LOCKED
    }

    _isBlackout.value = true
    DeviceEvents.emit(DeviceEvent.ScreenOff(hardwareLocked = false))
    Log.i(TAG, "Portal screen entered blackout fallback mode (enable Device Admin for hardware sleep)")
    return ScreenOffResult.BLACKOUT_FALLBACK
  }

  /** Exits blackout fallback mode and restores normal window brightness / keep-awake behavior. */
  fun wake() {
    if (_isBlackout.value) {
      _isBlackout.value = false
      Log.i(TAG, "Portal screen woke from blackout mode")
    }
  }

  internal fun resetForTesting() {
    _isBlackout.value = false
    hardwareLockOverride = null
  }

  private fun tryHardwareLock(context: Context): Boolean {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      ?: return false
    val admin = adminComponent(context)
    return try {
      if (!dpm.isAdminActive(admin)) return false
      dpm.lockNow()
      true
    } catch (e: SecurityException) {
      Log.w(TAG, "DevicePolicyManager.lockNow() rejected; falling back to blackout", e)
      false
    } catch (e: Exception) {
      Log.w(TAG, "DevicePolicyManager.lockNow() failed; falling back to blackout", e)
      false
    }
  }
}
