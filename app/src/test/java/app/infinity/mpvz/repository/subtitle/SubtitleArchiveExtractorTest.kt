/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.repository.subtitle

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleArchiveExtractorTest {

  private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      for ((name, data) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(data)
        zip.closeEntry()
      }
    }
    return out.toByteArray()
  }

  @Test
  fun extractsPreferredEpisodeSubtitleFromZip() {
    val ep1 = "1\n00:00:01,000 --> 00:00:02,000\nEpisode 1\n".toByteArray()
    val ep2 = "[Script Info]\nTitle: Episode 2\n".toByteArray()
    val zipBytes =
      buildZip(
        "Show.S01E01.srt" to ep1,
        "Show.S01E02.ass" to ep2,
      )

    val extracted =
      SubtitleArchiveExtractor.extractBest(
        bytes = zipBytes,
        preferredName = "Show.S01E02.mkv",
        preferredEpisode = 2,
      )

    assertNotNull(extracted)
    assertEquals("Show.S01E02.ass", extracted!!.fileName)
    assertEquals("ass", extracted.extension)
    assertEquals(ep2.size, extracted.bytes.size)
  }

  @Test
  fun skipsSingleEntryOver16MbLimitWithoutOom() {
    val oversized = ByteArray(17 * 1024 * 1024) { 'a'.code.toByte() }
    val validSrt = "1\n00:00:01,000 --> 00:00:02,000\nValid\n".toByteArray()

    val onlyOversized = buildZip("huge.ass" to oversized)
    assertNull(SubtitleArchiveExtractor.extractBest(onlyOversized))

    val mixed =
      buildZip(
        "huge.ass" to oversized,
        "valid.srt" to validSrt,
      )
    val extracted = SubtitleArchiveExtractor.extractBest(mixed)
    assertNotNull(extracted)
    assertEquals("valid.srt", extracted!!.fileName)
  }

  @Test
  fun enforcesMaxArchiveEntriesAndTotalUncompressedBudget() {
    val tooManyEntries =
      ArrayList<Pair<String, ByteArray>>(258).apply {
        repeat(256) { index ->
          add("junk_$index.txt" to byteArrayOf('x'.code.toByte()))
        }
        add("late.srt" to "1\n00:00:01,000 --> 00:00:02,000\nToo late\n".toByteArray())
      }.toTypedArray()

    assertNull(SubtitleArchiveExtractor.extractBest(buildZip(*tooManyEntries)))

    val chunk15Mb = ByteArray(15 * 1024 * 1024) { 's'.code.toByte() }
    val chunk5Mb = ByteArray(5 * 1024 * 1024) { 'b'.code.toByte() }
    val zipExceeding64MbTotal =
      buildZip(
        "Show.S01E91.srt" to chunk15Mb,
        "Show.S01E92.srt" to chunk15Mb,
        "Show.S01E93.srt" to chunk15Mb,
        "Show.S01E94.srt" to chunk15Mb,
        // Reading fifth entry exceeds the remaining 4 MB budget out of 64 MB total.
        "Show.S01E02.ass" to chunk5Mb,
        "Show.S01E02.srt" to "1\n00:00:01,000 --> 00:00:02,000\nEp 2\n".toByteArray(),
      )

    assertNull(
      SubtitleArchiveExtractor.extractBest(
        bytes = zipExceeding64MbTotal,
        preferredEpisode = 2,
      ),
    )
    assertNotNull(SubtitleArchiveExtractor.extractBest(zipExceeding64MbTotal))
  }
}
