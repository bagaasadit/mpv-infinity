/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import app.infinity.mpvz.ui.player.M3uPlaybackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M3UParserAndPolicyTest {

  @Test
  fun remoteM3uRejectsLocalAndContentEntriesAndResolvesRelativeHttpUrls() {
    val playlist =
      """
      #EXTM3U
      #EXTINF:-1,Local File Exploit
      file:///etc/passwd
      #EXTINF:-1,Content URI Exploit
      content://media/external/video/media/1
      #EXTINF:-1,Absolute Storage Path
      /storage/emulated/0/Movies/secret.mp4
      #EXTINF:-1,Valid HTTPS Channel
      https://cdn.example/live/ch1.ts
      #EXTINF:-1,Valid Relative Channel
      channels/ch2.ts
      """.trimIndent()

    val result =
      M3UParser.parseContent(
        content = playlist,
        sourceUrl = "https://iptv.example/lists/main.m3u",
        overridePlaylistName = "Remote IPTV",
      )

    assertTrue("Expected Success result, got $result", result is M3UParseResult.Success)
    val items = (result as M3UParseResult.Success).items
    assertEquals(
      listOf(
        "https://cdn.example/live/ch1.ts",
        "https://iptv.example/lists/channels/ch2.ts",
      ),
      items.map { it.url },
    )
  }

  @Test
  fun localM3uStillAllowsLocalPathsAndOverlongLineIsRejected() {
    val localPlaylist =
      """
      #EXTM3U
      #EXTINF:-1,Movie 1
      /storage/emulated/0/Movies/movie1.mp4
      #EXTINF:-1,Movie 2
      file:///sdcard/Videos/movie2.mkv
      """.trimIndent()

    val localResult = M3UParser.parseContent(localPlaylist, sourceUrl = null)
    assertTrue(localResult is M3UParseResult.Success)
    assertEquals(2, (localResult as M3UParseResult.Success).items.size)

    val hugeLine = "#EXTM3U\nhttps://cdn.example/" + "a".repeat(20_000) + ".ts\n"
    val limitResult = M3UParser.parseContent(hugeLine, sourceUrl = "https://iptv.example/huge.m3u")
    assertTrue("Overlong single line must return Error, got $limitResult", limitResult is M3UParseResult.Error)
  }

  @Test
  fun policySkipsRemoteHlsAndTokenCollisionsWhileExpandingIptvAndLocalM3u() {
    assertFalse(
      M3uPlaybackPolicy.shouldExpandInApp(
        playableUri = "https://cdn.example/stream/master.m3u8",
        originalUri = null,
        fileName = "master.m3u8",
        mimeType = null,
        hasExistingPlaylist = false,
        hasPlaylistId = false,
      ),
    )
    assertFalse(
      M3uPlaybackPolicy.shouldExpandInApp(
        playableUri = "https://cdn.example/play?format=m3u8&id=1",
        originalUri = null,
        fileName = "play",
        mimeType = "application/vnd.apple.mpegurl",
        hasExistingPlaylist = false,
        hasPlaylistId = false,
      ),
    )
    assertFalse(
      M3uPlaybackPolicy.shouldExpandInApp(
        playableUri = "https://cdn.example/video.mp4?token=m3u12345",
        originalUri = null,
        fileName = "video.mp4",
        mimeType = "video/mp4",
        hasExistingPlaylist = false,
        hasPlaylistId = false,
      ),
    )
    assertTrue(
      M3uPlaybackPolicy.shouldExpandInApp(
        playableUri = "https://iptv.example/channels.m3u",
        originalUri = null,
        fileName = "channels.m3u",
        mimeType = null,
        hasExistingPlaylist = false,
        hasPlaylistId = false,
      ),
    )
    assertTrue(
      M3uPlaybackPolicy.shouldExpandInApp(
        playableUri = "file:///storage/emulated/0/channels.m3u",
        originalUri = null,
        fileName = "channels.m3u",
        mimeType = null,
        hasExistingPlaylist = false,
        hasPlaylistId = false,
      ),
    )
  }
}
