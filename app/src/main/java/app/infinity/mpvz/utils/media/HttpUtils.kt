/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import android.net.Uri
import android.util.Log
import app.infinity.mpvz.network.SharedHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

object HttpUtils {
  private const val TAG = "HttpUtils"
  private const val CONNECTION_TIMEOUT_MS = 3000L
  private const val READ_TIMEOUT_MS = 3000L
  private val httpClient: OkHttpClient by lazy {
    SharedHttpClient.derive {
      connectTimeout(CONNECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
  }
  internal val directMediaExtensions =
    setOf(
      "mp4",
      "m4v",
      "mkv",
      "webm",
      "avi",
      "mov",
      "wmv",
      "flv",
      "ts",
      "m2ts",
      "mp3",
      "m4a",
      "aac",
      "flac",
      "wav",
      "ogg",
      "opus",
      "m3u",
      "m3u8",
      "mpd",
    )
  private val genericRouteTitles =
    setOf(
      "watch",
      "stream",
      "video",
      "play",
      "embed",
      "download",
      "media",
      "live",
      "reel",
      "reels",
      "short",
      "shorts",
      "player",
    )

  data class YouTubeMetadata(
    val title: String,
    val author: String? = null,
    val thumbnailUrl: String? = null,
  )

  internal fun isYouTubeHost(rawHost: String?): Boolean {
    val host = rawHost?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (host.isEmpty()) return false
    return host == "youtube.com" ||
      host.endsWith(".youtube.com") ||
      host == "youtube-nocookie.com" ||
      host.endsWith(".youtube-nocookie.com") ||
      host == "youtu.be"
  }

  internal fun parseHttpUriSchemeAndHost(url: String?): Pair<String, String>? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = parsed.host?.takeIf { it.isNotBlank() } ?: return null
    return scheme to host
  }

  fun isYouTubeUrl(url: String?): Boolean {
    val (_, host) = parseHttpUriSchemeAndHost(url) ?: return false
    return isYouTubeHost(host)
  }

  fun isYouTubeUrl(uri: Uri?): Boolean {
    if (uri == null) return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "http" && scheme != "https") return false
    return isYouTubeHost(uri.host)
  }

  fun extractYouTubeVideoId(uri: Uri?): String? {
    if (uri == null || !isYouTubeUrl(uri)) return null
    val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
    val path = uri.path.orEmpty()
    return when {
      host == "youtu.be" -> uri.pathSegments.firstOrNull()?.trim()
      isYouTubeHost(host) -> {
        when {
          path.contains("/watch") -> uri.getQueryParameter("v")?.trim()
          path.contains("/shorts/") -> uri.pathSegments.getOrNull(1)?.trim()
          path.contains("/live/") -> uri.pathSegments.getOrNull(1)?.trim()
          path.contains("/embed/") -> uri.pathSegments.getOrNull(1)?.trim()
          else -> uri.getQueryParameter("v")?.trim()
        }
      }
      else -> null
    }?.takeIf { it.isNotBlank() && it.length in 5..30 }
  }

  suspend fun fetchYouTubeMetadata(url: String): YouTubeMetadata? =
    withContext(Dispatchers.IO) {
      if (!isYouTubeUrl(url)) return@withContext null
      try {
        val oEmbedUrl =
          "https://www.youtube.com/oembed?url=" + URLEncoder.encode(url, "UTF-8") + "&format=json"
        val request =
          Request
            .Builder()
            .url(oEmbedUrl)
            .get()
            .header("User-Agent", "mpvZero/1.0")
            .build()
        httpClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext null
          val responseBody = response.body.string()
          val json = org.json.JSONObject(responseBody)
          val title = json.optString("title").takeIf { it.isNotBlank() }
          val author = json.optString("author_name").takeIf { it.isNotBlank() }
          val thumbnail = json.optString("thumbnail_url").takeIf { it.isNotBlank() }
          if (title != null) {
            YouTubeMetadata(title = title, author = author, thumbnailUrl = thumbnail)
          } else {
            null
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Failed to fetch YouTube oEmbed metadata: ${e.message}")
        null
      }
    }

  suspend fun extractFilenameFromUrl(url: String): String? =
    withContext(Dispatchers.IO) {
      try {
        val uri = Uri.parse(url)
        if (isYouTubeUrl(uri)) {
          val yt = fetchYouTubeMetadata(url)
          if (yt != null && yt.title.isNotBlank()) {
            Log.d(TAG, "Extracted YouTube title: ${yt.title}")
            return@withContext yt.title
          }
          val videoId = extractYouTubeVideoId(uri)
          if (!videoId.isNullOrBlank()) {
            return@withContext "YouTube Video ($videoId)"
          }
        }

        val filenameFromHeaders = getFilenameFromHttpHeaders(url)
        if (filenameFromHeaders != null) {
          Log.d(TAG, "Extracted filename from headers: $filenameFromHeaders")
          return@withContext filenameFromHeaders
        }
        val filenameFromUrl = extractFilenameFromUrlPath(uri)
        Log.d(TAG, "Extracted filename from URL: $filenameFromUrl")
        return@withContext filenameFromUrl
      } catch (e: Exception) {
        Log.e(TAG, "Error extracting filename: ${e.message}")
        null
      }
    }

  internal fun getFilenameFromHttpHeaders(
    url: String,
    client: OkHttpClient = httpClient,
  ): String? {
    val parsedUrl = url.toHttpUrlOrNull() ?: return null
    return try {
      val headRequest =
        Request
          .Builder()
          .url(parsedUrl)
          .head()
          .header("User-Agent", "mpvZero/1.0")
          .build()
      client.newCall(headRequest).execute().use { response ->
        if (response.isSuccessful) {
          extractFilenameFromResponse(response)?.let { return it }
        }
        val shouldRetryWithRangeGet = !response.isSuccessful || response.code == 405 || response.code == 501
        if (!shouldRetryWithRangeGet) return null
      }

      val getRequest =
        Request
          .Builder()
          .url(parsedUrl)
          .get()
          .header("User-Agent", "mpvZero/1.0")
          .header("Range", "bytes=0-0")
          .build()
      client.newCall(getRequest).execute().use { response ->
        if (!response.isSuccessful) {
          Log.w(TAG, "HTTP response: ${response.code}")
          return null
        }
        extractFilenameFromResponse(response)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Error resolving filename headers: ${e.message}")
      null
    }
  }

  private fun extractFilenameFromResponse(response: Response): String? {
    response.header("Content-Disposition")?.let { header ->
      parseContentDisposition(header)?.let { filename -> return filename }
    }
    response.header("Content-Location")?.let { location ->
      return extractFilenameFromUrlPath(Uri.parse(location))
    }
    return null
  }

  internal fun parseContentDisposition(contentDisposition: String): String? {
    try {
      val filenameStarPattern = Regex("""filename\*=(?:UTF-8|utf-8)?''?"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)
      filenameStarPattern.find(contentDisposition)?.let { match ->
        val encodedFilename = match.groupValues[1]
        val decoded =
          try {
            URLDecoder.decode(encodedFilename, "UTF-8")
          } catch (_: Exception) {
            encodedFilename
          }
        sanitizeDispositionFilename(decoded)?.let { return it }
      }

      val filenamePattern = Regex("""filename="?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)
      filenamePattern.find(contentDisposition)?.let { match ->
        sanitizeDispositionFilename(match.groupValues[1])?.let { return it }
      }

      return null
    } catch (e: Exception) {
      Log.e(TAG, "Error parsing Content-Disposition: ${e.message}")
      return null
    }
  }

  private fun sanitizeDispositionFilename(rawName: String): String? {
    val leaf =
      rawName
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .trim()
    return leaf.takeIf { it.isNotEmpty() && it != "." && it != ".." }
  }

  private fun extractFilenameFromUrlPath(uri: Uri): String {
    val path = uri.path ?: return uri.host ?: "Network Stream"
    val lastSegment = path.substringAfterLast("/")

    if (lastSegment.isNotBlank()) {
      return try {
        URLDecoder
          .decode(lastSegment, "UTF-8")
          .substringBefore("?")
          .substringBefore("#")
          .takeIf { it.isNotBlank() } ?: uri.host ?: "Network Stream"
      } catch (e: Exception) {
        lastSegment.substringBefore("?").substringBefore("#")
      }
    }

    return uri.host ?: "Network Stream"
  }

  fun isNetworkStream(uri: Uri?): Boolean {
    if (uri == null) return false
    val scheme = uri.scheme?.lowercase()
    return scheme in
      listOf("http", "https", "rtmp", "rtmps", "rtsp", "rtsps", "mms", "mmsh", "ftp", "ftps", "gopher", "sctp")
  }

  fun shouldPreferResolvedMediaTitle(
    uri: Uri?,
    fallbackTitle: String?,
  ): Boolean {
    if (uri == null || !isNetworkStream(uri)) return false
    val scheme = uri.scheme?.lowercase()
    if (scheme !in listOf("http", "https")) return false
    return isLikelyJunkTitle(fallbackTitle) || !hasDirectMediaExtension(uri)
  }

  /**
   * True when [uri] is a network stream that points directly at a media/manifest file
   * (e.g. .m3u8/.mpd/.mp4/.ts). Such URLs should bypass yt-dlp and be handed straight to
   * mpv/ffmpeg's native demuxers, exactly like a dedicated player (MX Player/VLC) would.
   */
  fun isDirectMediaUrl(uri: Uri?): Boolean {
    if (uri == null || !isNetworkStream(uri)) return false
    return hasDirectMediaExtension(uri)
  }

  private fun hasDirectMediaExtension(uri: Uri): Boolean {
    val lastSegment =
      uri.lastPathSegment
        ?.substringAfterLast('/')
        ?.let(Uri::decode)
        .orEmpty()
    if (lastSegment.isBlank()) return false
    val extension = lastSegment.substringAfterLast('.', "").lowercase()
    return extension in directMediaExtensions
  }

  /**
   * Extracts the referer domain from a Uri.
   * Returns the full origin (scheme + host + port) to be used as Referer header.
   *
   * @param uri The Uri to extract the referer from
   * @return The referer origin string, or null if extraction fails
   */
  fun extractRefererDomain(uri: Uri?): String? {
    if (uri == null) return null

    return try {
      val scheme = uri.scheme ?: return null
      val host = uri.host ?: return null
      val port = uri.port

      // Build the referer origin
      if (port != -1 && port != 80 && port != 443) {
        // Include non-standard port
        "$scheme://$host:$port"
      } else {
        // Standard port or no port specified
        "$scheme://$host"
      }
    } catch (e: Exception) {
      Log.e(TAG, "Error extracting referer domain: ${e.message}")
      null
    }
  }

  /**
   * Checks if a title is likely to be a raw URL, query string, or generic filename
   * rather than a human-readable media title.
   */
  fun isLikelyJunkTitle(title: String?): Boolean {
    if (title.isNullOrBlank()) return true

    val lower = title.lowercase()

    if (lower in genericRouteTitles) return true

    // Check for common URL patterns
    if (lower.startsWith("http") || lower.contains("://") || lower.contains("www.")) return true

    // Check for query parameters or common dynamic file types
    if (lower.contains("?") ||
      lower.contains("&") ||
      lower.contains("=") ||
      lower.contains(".aspx") ||
      lower.contains(".php") ||
      lower.contains(".jsp") ||
      lower.contains(".cfm")
    ) {
      return true
    }

    // Check for "download" prefix followed by nonsense
    if (lower.startsWith("download.")) return true

    // Check for specific junk seen in user screenshots
    if (lower.contains("share=") || lower.contains("tokens=")) return true

    // Unusually long strings with no spaces are likely URLs or hashes
    if (title.length > 60 && !title.contains(" ")) return true

    return false
  }
}
