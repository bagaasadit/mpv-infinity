/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import android.util.Log
import app.infinity.mpvz.preferences.MpvConfigControlledFeatures
import app.infinity.mpvz.preferences.MpvConfigOverridePolicy
import app.infinity.mpvz.ui.player.PlaybackSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Simple utility for automatically loading subtitle files
 * Finds subtitles in the same directory that match the video filename
 */
object SubtitleOps {
  private const val TAG = "SubtitleOps"
  private val SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")
  private val SUBTITLE_EXTENSIONS =
    setOf(
      // Common & modern
      "srt",
      "vtt",
      "ass",
      "ssa",
      // DVD / Blu-ray
      "sub",
      "idx",
      "sup",
      // Streaming / TTML / Timed Text
      "ttml",
      "dfxp",
      "itt",
      "ebu",
      "imsc",
      "usf",
      // Online platforms
      "sbv",
      "srv1",
      "srv2",
      "srv3",
      // Legacy & niche
      "sami",
      "smi",
      "mpl",
      "pjs",
      "stl",
      "rt",
      "psb",
      "cap",
      // Broadcast captions
      "scc",
      "vttx",
      // Karaoke / lyrics
      "lrc",
      "krc",
      // Raw bitmap PGS
      "pgs",
    )

  suspend fun autoloadSubtitles(
    videoFilePath: String,
    videoFileName: String,
    networkConnectionId: Long = -1L,
    expectedGeneration: Long? = null,
    selectFirst: Boolean = true,
  ) = withContext(Dispatchers.IO) {
    try {
      if (!isGenerationCurrent(expectedGeneration)) return@withContext

      if (MpvConfigOverridePolicy.ownsAny(MpvConfigControlledFeatures.SUBTITLE_DISCOVERY)) return@withContext

      val localVideoPath = resolveLocalVideoPath(videoFilePath)
      if (localVideoPath == null) {
        Log.d(TAG, "Skipping local subtitle autoload for URI/stream: $videoFilePath")
        return@withContext
      }

      autoloadLocalSubtitles(localVideoPath, videoFileName, expectedGeneration, selectFirst)
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (e: Exception) {
      Log.e(TAG, "Error loading subtitles", e)
    }
  }

  private suspend fun autoloadLocalSubtitles(
    videoFilePath: String,
    videoFileName: String,
    expectedGeneration: Long?,
    selectFirst: Boolean,
  ) {
    val videoFile = File(videoFilePath)
    val videoDirectory = videoFile.parentFile ?: return
    val baseName = videoFileName.substringBeforeLast('.')

    val subtitles =
      videoDirectory.listFiles()?.filter { file ->
        file.isFile &&
          isSubtitleFile(file.name) &&
          subtitleMatchesVideoBaseName(file.name, baseName)
      }?.sortedBy { it.name.lowercase(Locale.ROOT) }
        ?: emptyList()

    if (subtitles.isNotEmpty()) {
      withContext(Dispatchers.Main) {
        subtitles.forEachIndexed { index, subtitle ->
          if (!isGenerationCurrent(expectedGeneration)) return@forEachIndexed
          // MPV command format: sub-add <url> [<flags> [<title>]]
          // Keep tracks available while respecting the user's current subtitle-off state.
          val flag = if (index == 0 && selectFirst) "select" else "auto"
          val added =
            expectedGeneration?.let { generation ->
              PlaybackSession.commandForGeneration(
                generation,
                "sub-add",
                subtitle.absolutePath,
                flag,
                subtitle.name,
              )
            } ?: run {
              PlaybackSession.command("sub-add", subtitle.absolutePath, flag, subtitle.name)
              true
            }
          if (!added) return@forEachIndexed
          Log.d(TAG, "Loaded local subtitle: ${subtitle.name} (flag=$flag)")
        }
      }
    }
  }

  internal fun resolveLocalVideoPath(videoFilePath: String): String? {
    val trimmed = videoFilePath.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("fd://", ignoreCase = true) ||
      trimmed.startsWith("content://", ignoreCase = true)
    ) {
      return null
    }
    if (trimmed.startsWith("file://", ignoreCase = true)) {
      return runCatching {
        val parsed = URI(trimmed)
        if (parsed.scheme.equals("file", ignoreCase = true)) {
          parsed.path?.takeIf { it.isNotBlank() }
        } else {
          null
        }
      }.getOrElse {
        trimmed
          .substringAfter("://")
          .substringBefore('?')
          .substringBefore('#')
          .takeIf { it.isNotBlank() }
      }
    }
    return if (SCHEME_REGEX.matches(trimmed)) null else trimmed
  }

  internal fun subtitleMatchesVideoBaseName(
    subtitleFileName: String,
    videoBaseName: String,
  ): Boolean {
    if (videoBaseName.isBlank()) return false
    val subtitleBase = subtitleFileName.substringBeforeLast('.')
    if (subtitleBase.equals(videoBaseName, ignoreCase = true)) return true
    if (subtitleBase.length <= videoBaseName.length) return false
    if (!subtitleBase.startsWith(videoBaseName, ignoreCase = true)) return false
    val nextChar = subtitleBase[videoBaseName.length]
    return when (nextChar) {
      '.', '_', '-', '[', '(' -> true
      ' ' -> {
        val remainder = subtitleBase.substring(videoBaseName.length).trimStart()
        remainder.isNotEmpty() && !remainder[0].isDigit()
      }
      else -> false
    }
  }

  internal fun isSubtitleFile(fileName: String): Boolean {
    val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return extension in SUBTITLE_EXTENSIONS
  }

  private fun isGenerationCurrent(expectedGeneration: Long?): Boolean =
    expectedGeneration == null || PlaybackSession.isCurrentGeneration(expectedGeneration)
}
