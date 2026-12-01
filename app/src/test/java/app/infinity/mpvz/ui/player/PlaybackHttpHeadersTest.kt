/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackHttpHeadersTest {

  @Test
  fun toMpvHeaderFieldsFramesCommasAndPercentPrefixesWithByteLength() {
    val headers =
      linkedMapOf(
        "User-Agent" to "CustomAgent/1.0",
        "Referer" to "https://example.com/watch",
        "Accept" to "video/webm,video/*;q=0.9,*/*;q=0.8",
        "Cookie" to "a=1, b=2",
        "X-Percent" to "%foo",
      )

    val serialized = PlaybackHttpHeaders.toMpvHeaderFields(headers)
    assertFalse("User-Agent must be excluded from http-header-fields", serialized.contains("User-Agent"))

    val expectedReferer = "Referer: https://example.com/watch"
    val acceptEntry = "Accept: video/webm,video/*;q=0.9,*/*;q=0.8"
    val cookieEntry = "Cookie: a=1, b=2"
    val percentEntry = "X-Percent: %foo"
    assertEquals(
      listOf(
        expectedReferer,
        "%${acceptEntry.toByteArray().size}%$acceptEntry",
        "%${cookieEntry.toByteArray().size}%$cookieEntry",
        percentEntry,
      ).joinToString(","),
      serialized,
    )

    val startsWithPercent = PlaybackHttpHeaders.toMpvHeaderFields(mapOf("%weird" to "ok"))
    val percentHeaderEntry = "%weird: ok"
    assertEquals("%${percentHeaderEntry.toByteArray().size}%$percentHeaderEntry", startsWithPercent)
  }

  @Test
  fun fromFlatPairsRejectsCrlfAndNonAsciiHeaderValues() {
    val parsed =
      PlaybackHttpHeaders.fromFlatPairs(
        arrayOf(
          "Authorization", "Bearer valid-token",
          "X-Injected", "ok\r\nEvil: true",
          "X-NonAscii", "val\u00e9",
          "X-NullByte", "abc\u0000def",
          "Invalid:Name", "value",
          "X-TabAllowed", "part1\tpart2",
        ),
      )

    assertEquals(
      mapOf(
        "Authorization" to "Bearer valid-token",
        "X-TabAllowed" to "part1\tpart2",
      ),
      parsed,
    )
  }
}
