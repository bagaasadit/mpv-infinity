/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.repository.subtitle

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import app.infinity.mpvz.preferences.SubtitlesPreferences
import app.infinity.mpvz.utils.media.ChecksumUtils
import app.infinity.mpvz.utils.media.resolveSubtitleStorageDirectory
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.Locale

class OnlineSubtitleFileStore(
  private val context: Context,
  private val preferences: SubtitlesPreferences,
) {
  fun save(
    bytes: ByteArray,
    subtitle: OnlineSubtitle,
    mediaTitle: String,
  ): Uri {
    if (SubtitleArchiveExtractor.looksLikeHtml(bytes)) {
      throw IllegalStateException("Downloaded file is HTML, not a subtitle")
    }

    val selectedEpisode = subtitle.selectedSubdlGroupEpisode()
    val extracted =
      SubtitleArchiveExtractor.extractBest(
        bytes = bytes,
        preferredName = subtitle.fileName ?: subtitle.displayName,
        preferredEpisode = selectedEpisode,
      )
    if (extracted == null && SubtitleArchiveExtractor.isSupportedArchive(bytes)) {
      val selectedEpisodeMessage = selectedEpisode?.let { " for episode $it" }.orEmpty()
      throw IllegalStateException(
        "Downloaded subtitle archive did not contain a supported subtitle file$selectedEpisodeMessage",
      )
    }
    val extension =
      extracted?.extension
        ?: subtitle.format?.lowercase()?.takeIf { it in STANDARD_SUBTITLE_EXTENSIONS }
        ?: SubtitleArchiveExtractor.extensionFromName(subtitle.fileName)?.takeIf { it in STANDARD_SUBTITLE_EXTENSIONS }
        ?: SubtitleArchiveExtractor.extensionFromName(subtitle.url)?.takeIf { it in STANDARD_SUBTITLE_EXTENSIONS }
        ?: "srt"

    val rawPayload = extracted?.bytes ?: bytes
    if (SubtitleArchiveExtractor.looksLikeHtml(rawPayload)) {
      throw IllegalStateException("Downloaded file is HTML, not a subtitle")
    }
    val payload =
      normalizeSubtitleEncoding(
        rawBytes = rawPayload,
        extension = extension,
        declaredEncoding = subtitle.encoding,
        language = subtitle.language ?: subtitle.displayLanguage,
      )

    val saveFolderUri = preferences.subtitleSaveFolder.get()
    val folderName = ChecksumUtils.getCRC32(mediaTitle)
    val subFileName =
      buildSubtitleFileName(
        mediaTitle = mediaTitle,
        subtitle = subtitle,
        extractedFileName = extracted?.fileName,
        extension = extension,
      )

    if (saveFolderUri.isNotBlank()) {
      val parentDir = resolveSubtitleStorageDirectory(context, saveFolderUri, createIfMissing = true)
      if (parentDir?.exists() == true) {
        val movieDir = parentDir.findFile(folderName) ?: parentDir.createDirectory(folderName)
        if (movieDir != null) {
          val subFile = movieDir.findFile(subFileName) ?: movieDir.createFile(mimeForSubtitle(extension), subFileName)
          if (subFile != null) {
            context.contentResolver.openOutputStream(subFile.uri)?.use { it.write(payload) }
            return subFile.uri
          }
        }
      }
    }

    val internalMoviesDir = File(context.getExternalFilesDir(null), "Movies")
    val movieDir = File(internalMoviesDir, folderName).apply { if (!exists()) mkdirs() }
    val file = File(movieDir, subFileName)
    FileOutputStream(file).use { it.write(payload) }
    return Uri.fromFile(file)
  }

  fun delete(uri: Uri): Boolean {
    val file =
      if (uri.scheme == "content") {
        DocumentFile.fromSingleUri(context, uri)
      } else {
        DocumentFile.fromFile(File(uri.path ?: uri.toString()))
      }
    return file?.takeIf { it.exists() }?.delete() == true
  }

  private fun String.sanitizeFilePart(): String =
    replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
      .replace(Regex("""\s+"""), " ")
      .trim(' ', '.')
      .ifBlank { "subtitle" }

  private fun buildSubtitleFileName(
    mediaTitle: String,
    subtitle: OnlineSubtitle,
    extractedFileName: String?,
    extension: String,
  ): String {
    val mediaBase =
      cleanFileStem(mediaTitle)
        ?.takeUnless(::isGenericSubtitleName)
        ?: cleanFileStem(subtitle.media)
        ?: "subtitle"
    val sourcePart = cleanSourceName(subtitle.source)
    val releasePart =
      listOf(
        subtitle.fileName,
        extractedFileName,
        subtitle.release,
        subtitle.displayName,
      ).firstNotNullOfOrNull { raw ->
        cleanFileStem(raw)
          ?.takeIf { isUsefulDescriptor(it, mediaBase, sourcePart) }
      }
    val languagePart =
      (subtitle.language ?: subtitle.displayLanguage)
        .sanitizeFilePart()
        .takeUnless(::isGenericSubtitleName)
        ?: "und"

    val parts =
      listOf(mediaBase, releasePart, sourcePart, languagePart)
        .mapNotNull { it?.sanitizeFilePart()?.takeIf(String::isNotBlank) }
        .distinctBy { it.normalizedFilePart() }
        .map { it.take(MAX_FILE_PART_LENGTH).trim(' ', '.') }

    return "${parts.joinToString(".").take(MAX_FILE_STEM_LENGTH).trim(' ', '.')}.$extension"
  }

  private fun cleanSourceName(value: String?): String? =
    cleanFileStem(value)
      ?.replace(Regex("""\s+(com|org|net)$""", RegexOption.IGNORE_CASE), "")
      ?.trim()
      ?.takeUnless(::isGenericSubtitleName)

  private fun cleanFileStem(value: String?): String? {
    if (value.isNullOrBlank()) return null
    var stem =
      value
        .substringBefore('?')
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .trim()
    while (true) {
      val extension = stem.substringAfterLast('.', "").lowercase(Locale.ROOT)
      if (extension !in STRIPPED_FILE_EXTENSIONS || !stem.contains('.')) break
      stem = stem.substringBeforeLast('.').trim()
    }
    return stem
      .replace(Regex("""[._]+"""), " ")
      .sanitizeFilePart()
      .takeIf { it.isNotBlank() }
  }

  private fun isUsefulDescriptor(
    value: String,
    mediaBase: String,
    sourcePart: String?,
  ): Boolean {
    if (isGenericSubtitleName(value)) return false
    val normalized = value.normalizedFilePart()
    if (normalized == mediaBase.normalizedFilePart()) return false
    if (sourcePart != null && normalized == sourcePart.normalizedFilePart()) return false
    if (normalized.length <= 3 && mediaBase.normalizedFilePart().contains(normalized)) return false
    return true
  }

  private fun isGenericSubtitleName(value: String): Boolean = value.normalizedFilePart() in GENERIC_SUBTITLE_NAMES

  private fun String.normalizedFilePart(): String = lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9]+"""), "")

  private fun mimeForSubtitle(extension: String): String =
    when (extension) {
      "vtt" -> "text/vtt"
      "srt", "ass", "ssa", "sub" -> "text/plain"
      else -> "application/octet-stream"
    }

  companion object {
    internal fun normalizeSubtitleEncoding(
      rawBytes: ByteArray,
      extension: String,
      declaredEncoding: String? = null,
      language: String? = null,
    ): ByteArray {
      if (extension !in STANDARD_SUBTITLE_EXTENSIONS) return rawBytes
      if (rawBytes.isEmpty()) return rawBytes

      // 1. Check for UTF-8 Byte Order Mark (BOM: EF BB BF)
      if (rawBytes.size >= 3 &&
        rawBytes[0] == 0xEF.toByte() &&
        rawBytes[1] == 0xBB.toByte() &&
        rawBytes[2] == 0xBF.toByte()
      ) {
        return rawBytes.copyOfRange(3, rawBytes.size)
      }

      // 2. Check for UTF-16LE BOM (FF FE)
      if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
        return runCatching {
          String(rawBytes, 2, rawBytes.size - 2, Charsets.UTF_16LE).toByteArray(Charsets.UTF_8)
        }.getOrDefault(rawBytes)
      }

      // 3. Check for UTF-16BE BOM (FE FF)
      if (rawBytes.size >= 2 && rawBytes[0] == 0xFE.toByte() && rawBytes[1] == 0xFF.toByte()) {
        return runCatching {
          String(rawBytes, 2, rawBytes.size - 2, Charsets.UTF_16BE).toByteArray(Charsets.UTF_8)
        }.getOrDefault(rawBytes)
      }

      // 4. Verify if rawBytes is already valid UTF-8
      val utf8Decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

      try {
        utf8Decoder.decode(ByteBuffer.wrap(rawBytes))
        return rawBytes
      } catch (_: Exception) {
        // Non-UTF-8 byte sequence; resolve charset from declared metadata or subtitle language.
      }

      val legacyCharset = resolveLegacySubtitleCharset(declaredEncoding, language) ?: return rawBytes
      return runCatching {
        val decoder =
          legacyCharset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(rawBytes)).toString().toByteArray(Charsets.UTF_8)
      }.getOrElse {
        runCatching {
          String(rawBytes, legacyCharset).toByteArray(Charsets.UTF_8)
        }.getOrDefault(rawBytes)
      }
    }

    private fun resolveLegacySubtitleCharset(
      declaredEncoding: String?,
      language: String?,
    ): Charset? {
      val explicit = declaredEncoding?.trim()?.takeIf { it.isNotEmpty() }
      if (explicit != null && !explicit.equals("utf-8", true) && !explicit.equals("utf8", true)) {
        val resolvedExplicit = runCatching {
          if (Charset.isSupported(explicit)) Charset.forName(explicit) else null
        }.getOrNull()
        if (resolvedExplicit != null) return resolvedExplicit
      }

      val normalizedLang = language?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
      val charsetName =
        if (normalizedLang in setOf("zh-tw", "zh-hk", "zh-hant", "cht", "zh_tw", "zh_hk")) {
          "Big5"
        } else {
          when (normalizedLang.substringBefore('-').substringBefore('_')) {
            "ru", "uk", "be", "bg", "sr", "mk", "rus", "ukr", "bul", "russian" -> "windows-1251"
            "ar", "fa", "ur", "ara", "fas", "per", "urd", "arabic", "persian" -> "windows-1256"
            "ja", "jp", "jpn", "japanese" -> "Shift_JIS"
            "zh", "zho", "chi", "chs", "chinese" -> "GB18030"
            "ko", "kor", "korean" -> "EUC-KR"
            "el", "ell", "gre", "greek" -> "windows-1253"
            "tr", "tur", "turkish" -> "windows-1254"
            "he", "iw", "heb", "hebrew" -> "windows-1255"
            "th", "tha", "thai" -> "TIS-620"
            "vi", "vie", "vietnamese" -> "windows-1258"
            "pl", "pol", "cs", "ces", "cze", "hu", "hun", "ro", "ron", "rum",
            "hr", "hrv", "sk", "slk", "slo", "sl", "slv", "polish", "czech",
            "hungarian", "romanian", "croatian", "slovak", "slovenian",
            -> "windows-1250"
            "en", "eng", "es", "spa", "fr", "fra", "fre", "de", "deu", "ger",
            "it", "ita", "pt", "por", "nl", "nld", "dut", "sv", "swe", "no",
            "nor", "nb", "nn", "da", "dan", "fi", "fin", "id", "ind", "ms",
            "msa", "may", "is", "isl", "ca", "cat", "gl", "eu", "english",
            "spanish", "french", "german", "italian", "portuguese", "dutch",
            "indonesian",
            -> "windows-1252"
            else -> null
          }
        } ?: return null

      return runCatching {
        if (Charset.isSupported(charsetName)) Charset.forName(charsetName) else null
      }.getOrNull()
    }

    private val STANDARD_SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub")
    private val STRIPPED_FILE_EXTENSIONS =
      STANDARD_SUBTITLE_EXTENSIONS +
        setOf("zip", "rar", "7z", "txt", "mkv", "mp4", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts")
    private val GENERIC_SUBTITLE_NAMES =
      setOf(
        "sub",
        "subs",
        "subtitle",
        "subtitles",
        "download",
        "file",
        "unknown",
        "und",
        "en",
        "eng",
        "english",
        "es",
        "spa",
        "spanish",
        "fr",
        "fre",
        "french",
        "de",
        "ger",
        "german",
        "it",
        "ita",
        "italian",
        "pt",
        "por",
        "portuguese",
      )
    private const val MAX_FILE_PART_LENGTH = 80
    private const val MAX_FILE_STEM_LENGTH = 180
  }
}
