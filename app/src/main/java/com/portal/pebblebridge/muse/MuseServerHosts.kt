package com.portal.pebblebridge.muse

import android.util.Log

/**
 * Known Meta Muse API and Noise ingress servers (mirrors upstream `linux/src/musegadget/server_hosts.py`).
 *
 * Credentials (`access_token`, `refresh_token`, `vm_auth_token`, `sdk_token`) are only ever sent
 * to allowlisted hosts unless [allowCustomHostsForTesting] is explicitly turned on for tests/dev.
 */
object MuseServerHosts {
  private const val TAG = "MuseServerHosts"

  const val DEFAULT_API_URL = "https://api.muse.ai"
  const val LEGACY_API_URL = "https://hatch-api.meta.ai"
  val API_URLS: Set<String> = setOf(DEFAULT_API_URL, LEGACY_API_URL)

  const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
  val NOISE_HOSTS: Set<String> = setOf(DEFAULT_NOISE_HOST)

  @Volatile
  var allowCustomHostsForTesting: Boolean = false

  fun apiAllowed(url: String?): Boolean {
    if (url.isNullOrEmpty()) return true
    return allowCustomHostsForTesting || url in API_URLS
  }

  fun noiseAllowed(host: String?): Boolean {
    if (host.isNullOrEmpty()) return true
    return allowCustomHostsForTesting || host in NOISE_HOSTS
  }

  /**
   * Resolves the Muse device API base URL: [DEFAULT_API_URL] when blank, legacy, or disallowed.
   */
  fun apiRoot(saved: String?): String {
    if (saved.isNullOrBlank()) return DEFAULT_API_URL
    if (!apiAllowed(saved)) {
      Log.w(TAG, "Saved Muse API server not allowed; using the default")
      return DEFAULT_API_URL
    }
    // Upstream `muse_api.api_root` ignores legacy `api_url` (`hatch-api.meta.ai`) and uses `api.muse.ai`.
    if (saved == LEGACY_API_URL) return DEFAULT_API_URL
    return saved.trimEnd('/')
  }

  /**
   * Resolves the Noise ingress hostname: [DEFAULT_NOISE_HOST] when blank or disallowed.
   */
  fun noiseHost(saved: String?): String {
    if (saved.isNullOrBlank()) return DEFAULT_NOISE_HOST
    if (!noiseAllowed(saved)) {
      Log.w(TAG, "Saved Noise host not allowed; using the default")
      return DEFAULT_NOISE_HOST
    }
    return saved
  }
}
