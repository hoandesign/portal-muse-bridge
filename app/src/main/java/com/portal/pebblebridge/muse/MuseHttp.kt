package com.portal.pebblebridge.muse

import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Same-origin bounded redirect enforcement for HTTP API calls and WebSocket upgrades carrying
 * Muse tokens (mirrors upstream `muse_api.same_origin` + `_RedirectWithinOrigin` /
 * `_connect_within_origin`, PRs #565, #570, #574).
 */
object MuseHttp {
  private const val TAG = "MuseHttp"
  const val MAX_REDIRECTS = 5

  private val DEFAULT_PORTS = mapOf(
    "http" to 80,
    "ws" to 80,
    "https" to 443,
    "wss" to 443,
  )

  private val NETLOC_REGEX = Regex("""^(?:\[([^\[\]@]*)\]|([^\[\]:@]+))(?::([0-9]*))?$""")
  private val SCHEME_PREFIX_REGEX = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://(.*)$""")

  data class Origin(val scheme: String, val host: String, val port: Int)

  /**
   * Parses `(scheme, normalizedHost, port)` from [url] without triggering DNS lookups.
   * Rejects userinfo (`@`), bracketed non-IPv6 hostnames (`[api.muse.ai].evil.example`),
   * backslashes, invalid ports, and unknown schemes.
   */
  fun parseOrigin(url: String): Origin? {
    val schemeMatch = SCHEME_PREFIX_REGEX.matchEntire(url) ?: return null
    val scheme = schemeMatch.groupValues[1].lowercase()
    val defaultPort = DEFAULT_PORTS[scheme] ?: return null

    val rest = schemeMatch.groupValues[2]
    val authEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authEnd)
    if (authority.isEmpty() || authority.contains('@') || authority.contains('\\')) return null

    val m = NETLOC_REGEX.matchEntire(authority) ?: return null
    val ipv6Raw = m.groupValues[1]
    val hostRaw = m.groupValues[2]
    val portRaw = m.groupValues[3]

    val host = if (ipv6Raw.isNotEmpty()) {
      normalizeIpv6Literal(ipv6Raw) ?: return null
    } else {
      if (hostRaw.isEmpty() || hostRaw.any { it <= ' ' || it.code == 0x7F || it == ';' }) return null
      hostRaw.lowercase()
    }

    val port = if (portRaw.isEmpty()) {
      defaultPort
    } else {
      val parsed = portRaw.toIntOrNull() ?: return null
      if (parsed !in 1..65535) return null
      parsed
    }

    return Origin(scheme, host, port)
  }

  private fun normalizeIpv6Literal(literal: String): String? {
    if (!literal.contains(':')) return null
    if (!literal.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
      return null
    }
    return try {
      when (val addr = InetAddress.getByName("[$literal]")) {
        is Inet6Address -> addr.hostAddress?.lowercase()
        is Inet4Address -> addr.hostAddress?.let { "::ffff:$it" }
        else -> null
      }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * True when [target] has the exact same `(scheme, host, port)` as [url].
   * Never allows host changes, port changes, or TLS downgrades (`https` -> `http`, `wss` -> `ws`).
   */
  fun sameOrigin(url: String, target: String): Boolean {
    val here = parseOrigin(url) ?: return false
    return here == parseOrigin(target)
  }
}

/**
 * Follows HTTP redirects only within the request's own origin, preserving `POST` only on 307/308,
 * stripping `Proxy-Authorization`, and bounding hops to [maxRedirects]. Cross-origin or unsafe
 * redirects stop and return the 3xx [Response] without contacting the redirect target.
 */
class SameOriginRedirectInterceptor(
  private val maxRedirects: Int = MuseHttp.MAX_REDIRECTS,
) : Interceptor {

  companion object {
    private const val TAG = "MuseHttp"
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
  }

  override fun intercept(chain: Interceptor.Chain): Response {
    var currentReq = chain.request()
    var redirects = 0

    while (true) {
      val response = chain.proceed(currentReq)
      val code = response.code
      if (code !in REDIRECT_CODES) return response

      val rawLocation = response.header("Location")?.trim()
      if (rawLocation.isNullOrEmpty()) return response

      val resolved = resolveSameOriginTarget(currentReq, rawLocation)
      if (resolved == null) {
        Log.w(TAG, "HTTP $code: not following redirect to another or invalid origin")
        return response
      }

      if (currentReq.method != "GET" && code !in setOf(307, 308)) {
        Log.w(TAG, "HTTP $code: not following redirect of ${currentReq.method}")
        return response
      }

      if (redirects >= maxRedirects) {
        Log.w(TAG, "HTTP $code: not following more than $maxRedirects redirects")
        return response
      }

      response.close()
      redirects++
      currentReq = currentReq.newBuilder()
        .url(resolved)
        .removeHeader("Proxy-Authorization")
        .build()
    }
  }

  private fun resolveSameOriginTarget(req: okhttp3.Request, rawLocation: String): okhttp3.HttpUrl? {
    if (rawLocation.any { it < ' ' || it.code == 0x7F }) return null
    val currentUrl = req.url.toString()
    val isWebSocket = req.header("Upgrade").equals("websocket", ignoreCase = true)

    val candidateForOriginCheck: String
    val locationForHttpUrl: String

    when {
      rawLocation.contains("://") -> {
        val scheme = rawLocation.substringBefore("://").lowercase()
        val mapped = when {
          isWebSocket && scheme == "wss" && req.url.isHttps -> "https://" + rawLocation.substring(6)
          isWebSocket && scheme == "ws" && !req.url.isHttps -> "http://" + rawLocation.substring(5)
          else -> rawLocation
        }
        candidateForOriginCheck = mapped
        locationForHttpUrl = mapped
      }
      rawLocation.startsWith("//") -> {
        candidateForOriginCheck = "${req.url.scheme}:$rawLocation"
        locationForHttpUrl = rawLocation
      }
      else -> {
        // Reject scheme-relative/opaque URIs like "https:evil.com" or "javascript:...".
        val beforeSlash = rawLocation.substringBefore('/').substringBefore('?').substringBefore('#')
        if (beforeSlash.contains(':')) return null
        val resolved = req.url.resolve(rawLocation) ?: return null
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) return null
        return if (MuseHttp.sameOrigin(currentUrl, resolved.toString())) resolved else null
      }
    }

    if (!MuseHttp.sameOrigin(currentUrl, candidateForOriginCheck)) return null
    val resolved = req.url.resolve(locationForHttpUrl) ?: return null
    if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) return null
    return if (MuseHttp.sameOrigin(currentUrl, resolved.toString())) resolved else null
  }
}

fun OkHttpClient.Builder.withSameOriginRedirects(
  maxRedirects: Int = MuseHttp.MAX_REDIRECTS,
): OkHttpClient.Builder =
  followRedirects(false)
    .followSslRedirects(false)
    .addInterceptor(SameOriginRedirectInterceptor(maxRedirects))
