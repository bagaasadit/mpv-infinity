/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import app.infinity.mpvz.ui.player.resolveSubtitleViewportDimension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SubtitleOpsAndMediaPathTest {

  @Test
  fun resolveLocalVideoPathHandlesFileUriAndRejectsStreams() {
    assertEquals(
      "/storage/emulated/0/Movies/My Movie.mkv",
      SubtitleOps.resolveLocalVideoPath("file:///storage/emulated/0/Movies/My%20Movie.mkv"),
    )
    assertEquals(
      "/storage/emulated/0/Movies/Ep1.mkv",
      SubtitleOps.resolveLocalVideoPath("/storage/emulated/0/Movies/Ep1.mkv"),
    )
    assertNull(SubtitleOps.resolveLocalVideoPath("https://cdn.example.com/stream/ep1.mkv"))
    assertNull(SubtitleOps.resolveLocalVideoPath("content://media/external/video/media/42"))
    assertNull(SubtitleOps.resolveLocalVideoPath("fd://19"))
  }

  @Test
  fun subtitleMatchesVideoBaseNameRequiresDelimiterBoundary() {
    assertTrue(SubtitleOps.subtitleMatchesVideoBaseName("Ep1.srt", "Ep1"))
    assertTrue(SubtitleOps.subtitleMatchesVideoBaseName("Ep1.en.srt", "Ep1"))
    assertTrue(SubtitleOps.subtitleMatchesVideoBaseName("Ep1.forced.ass", "Ep1"))
    assertTrue(SubtitleOps.subtitleMatchesVideoBaseName("Ep1_ja.vtt", "Ep1"))
    assertTrue(SubtitleOps.subtitleMatchesVideoBaseName("Ep1 [Fansub].srt", "Ep1"))

    assertFalse(SubtitleOps.subtitleMatchesVideoBaseName("Ep10.srt", "Ep1"))
    assertFalse(SubtitleOps.subtitleMatchesVideoBaseName("Ep10.en.srt", "Ep1"))
    assertFalse(SubtitleOps.subtitleMatchesVideoBaseName("Ep12.ass", "Ep1"))
    assertFalse(SubtitleOps.subtitleMatchesVideoBaseName("Movie 2.srt", "Movie"))
    assertFalse(SubtitleOps.subtitleMatchesVideoBaseName("any.srt", ""))
  }

  @Test
  fun isSubtitleFileRejectsNonSubtitleDocsAndUsesRootLocale() {
    val previousLocale = Locale.getDefault()
    try {
      Locale.setDefault(Locale("tr", "TR"))
      assertTrue(SubtitleOps.isSubtitleFile("episode.ITT"))
      assertTrue(SubtitleOps.isSubtitleFile("episode.ASS"))
      assertTrue(SubtitleOps.isSubtitleFile("episode.srt"))
      assertTrue(SubtitleOps.isSubtitleFile("episode.vtt"))

      assertFalse(SubtitleOps.isSubtitleFile("metadata.xml"))
      assertFalse(SubtitleOps.isSubtitleFile("episode.json"))
      assertFalse(SubtitleOps.isSubtitleFile("readme.txt"))
    } finally {
      Locale.setDefault(previousLocale)
    }
  }

  @Test
  fun fileExtensionInspectsLastPathSegmentOnlyAndUsesRootLocale() {
    val previousLocale = Locale.getDefault()
    try {
      Locale.setDefault(Locale("tr", "TR"))
      assertEquals("mkv", "video.mkv?quality=1080#t=10".fileExtension())
      assertEquals("mp4", "/dir.v1/movie.MP4".fileExtension())
      assertEquals("vtt", "track.VTT".fileExtension())
      assertEquals("", "https://example.com/v1.0/play?file=foo.mp4".fileExtension())
      assertEquals("", "/storage/emulated/0/Movies.v2/stream".fileExtension())
      assertEquals("", "content://media/123".fileExtension())
      assertEquals("", "noext#frag.mkv".fileExtension())
    } finally {
      Locale.setDefault(previousLocale)
    }
  }

  @Test
  fun subtitleViewportDimensionFallsBackWhenOsdIsZeroOrInvalid() {
    assertEquals(1080f, resolveSubtitleViewportDimension(null, 0, 1080), 0.001f)
    assertEquals(1920f, resolveSubtitleViewportDimension(0f, -10, 1920), 0.001f)
    assertEquals(720f, resolveSubtitleViewportDimension(Float.NaN, 720, 1080), 0.001f)
    assertEquals(1f, resolveSubtitleViewportDimension(null, 0, 0), 0.001f)
  }
}
