/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class HttpUtilsYouTubeTest {

  @Test
  fun isYouTubeUrlAcceptsRealHostsAndRejectsLookalikesOrQueryLeaks() {
    assertTrue(HttpUtils.isYouTubeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
    assertTrue(HttpUtils.isYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"))
    assertTrue(HttpUtils.isYouTubeUrl("https://m.youtube.com/shorts/abc123"))
    assertTrue(HttpUtils.isYouTubeUrl("https://www.youtube-nocookie.com/embed/abc123"))

    assertFalse(HttpUtils.isYouTubeUrl("https://evil.com/?next=https://www.youtube.com/watch?v=secret"))
    assertFalse(HttpUtils.isYouTubeUrl("https://not-youtube.com/video.mp4"))
    assertFalse(HttpUtils.isYouTubeUrl("https://youtube.com.evil.com/watch?v=123"))
    assertFalse(HttpUtils.isYouTubeUrl("ftp://youtube.com/video.mkv"))
    assertFalse(HttpUtils.isYouTubeUrl("javascript:youtube.com"))
    assertFalse(HttpUtils.isYouTubeUrl(null as String?))
  }

  @Test
  fun parseContentDispositionSanitizesPathTraversalAndDecodesUtf8() {
    assertEquals(
      "Movie 2024.mkv",
      HttpUtils.parseContentDisposition("""attachment; filename="Movie 2024.mkv""""),
    )
    assertEquals(
      "My Anime.mkv",
      HttpUtils.parseContentDisposition("""attachment; filename*=UTF-8''My%20Anime.mkv"""),
    )
    assertEquals(
      "secret.mkv",
      HttpUtils.parseContentDisposition("""attachment; filename="../../etc/secret.mkv""""),
    )
    assertNull(HttpUtils.parseContentDisposition("""attachment; filename="..""""))
  }

  @Test
  fun getFilenameFromHttpHeadersFallsBackToRangeGetWhenHeadIsRejected() {
    ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
      val serverThread =
        thread {
          repeat(2) {
            server.accept().use { socket ->
              val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
              val requestLine = reader.readLine().orEmpty()
              val headers = mutableListOf<String>()
              while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                headers.add(line)
              }
              val out = socket.getOutputStream()
              if (requestLine.startsWith("HEAD ")) {
                val response =
                  "HTTP/1.1 405 Method Not Allowed\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(response.toByteArray())
              } else {
                val hasRange = headers.any { it.equals("Range: bytes=0-0", ignoreCase = true) }
                val status = if (hasRange) "206 Partial Content" else "200 OK"
                val response =
                  "HTTP/1.1 $status\r\n" +
                    "Content-Disposition: attachment; filename=\"episode01.mkv\"\r\n" +
                    "Content-Length: 1\r\n" +
                    "Connection: close\r\n\r\nX"
                out.write(response.toByteArray())
              }
              out.flush()
            }
          }
        }

      val resolved =
        HttpUtils.getFilenameFromHttpHeaders(
          url = "http://127.0.0.1:${server.localPort}/download?id=1",
          client = OkHttpClient(),
        )
      serverThread.join(5_000)

      assertEquals("episode01.mkv", resolved)
    }
  }
}
