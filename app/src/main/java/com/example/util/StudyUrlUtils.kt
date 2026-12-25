package com.example.util

import java.net.URI

/**
 * Helpers for validating, normalizing, and converting study lecture links (YouTube & web URLs)
 * so they can be saved reliably and opened inside StudyShield's in-app WebView browser.
 */
object StudyUrlUtils {
  private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,20}$")
  private val HOST_WITH_DOT_REGEX = Regex("^[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(/.*)?$")

  /**
   * Trims whitespace and prepends `https://` when a user pastes a bare domain such as
   * `youtu.be/abc123` or `www.youtube.com/watch?v=abc123`.
   */
  fun normalizeUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val withScheme =
        when {
          trimmed.startsWith("http://", ignoreCase = true) ||
              trimmed.startsWith("https://", ignoreCase = true) -> trimmed
          trimmed.startsWith("//") -> "https:$trimmed"
          HOST_WITH_DOT_REGEX.matches(trimmed) -> "https://$trimmed"
          else -> trimmed
        }
    return withScheme.take(300)
  }

  /**
   * Returns true if blank (optional) or a valid HTTP/HTTPS web URL with a non-blank host.
   */
  fun isValidOptionalUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return true
    val normalized = normalizeUrl(trimmed)
    return try {
      val uri = URI(normalized)
      val scheme = uri.scheme?.lowercase()
      val host = uri.host
      (scheme == "http" || scheme == "https") && !host.isNullOrBlank() && host.contains('.')
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Converts YouTube watch, short (`youtu.be`), Shorts, Live, and mobile links into clean
   * embed URLs for distraction-free playback inside WebView, preserving start time if present.
   */
  fun toInAppBrowserUrl(raw: String): String {
    val normalized = normalizeUrl(raw)
    if (normalized.isEmpty()) return ""
    return try {
      val uri = URI(normalized)
      val host = uri.host?.lowercase() ?: return normalized
      val path = uri.path ?: ""
      val queryParams = parseQueryParams(uri.rawQuery)

      val videoId =
          when {
            host == "youtu.be" || host == "www.youtu.be" ->
                path.trim('/').substringBefore('/')
            host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com") ->
                when {
                  path.startsWith("/watch") -> queryParams["v"]
                  path.startsWith("/embed/") -> path.removePrefix("/embed/").substringBefore('/')
                  path.startsWith("/shorts/") -> path.removePrefix("/shorts/").substringBefore('/')
                  path.startsWith("/live/") -> path.removePrefix("/live/").substringBefore('/')
                  else -> null
                }
            else -> null
          }

      if (!videoId.isNullOrBlank() && VIDEO_ID_REGEX.matches(videoId)) {
        val startSeconds = parseStartSeconds(queryParams["t"] ?: queryParams["start"])
        if (startSeconds != null && startSeconds > 0L) {
          "https://www.youtube.com/embed/$videoId?start=$startSeconds&rel=0"
        } else {
          "https://www.youtube.com/embed/$videoId?rel=0"
        }
      } else {
        normalized
      }
    } catch (_: Exception) {
      normalized
    }
  }

  private fun parseQueryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrBlank()) return emptyMap()
    return rawQuery
        .split('&')
        .mapNotNull { pair ->
          val idx = pair.indexOf('=')
          if (idx <= 0) null
          else pair.substring(0, idx) to pair.substring(idx + 1)
        }
        .toMap()
  }

  private fun parseStartSeconds(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    raw.toLongOrNull()?.let { return it }
    var total = 0L
    val regex = Regex("(\\d+)([hms])", RegexOption.IGNORE_CASE)
    val matches = regex.findAll(raw).toList()
    if (matches.isEmpty()) return raw.filter { it.isDigit() }.toLongOrNull()
    for (match in matches) {
      val value = match.groupValues[1].toLongOrNull() ?: continue
      total +=
          when (match.groupValues[2].lowercase()) {
            "h" -> value * 3600L
            "m" -> value * 60L
            else -> value
          }
    }
    return total.takeIf { it > 0L }
  }
}
