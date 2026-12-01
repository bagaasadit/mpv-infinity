/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCookieJarTest {

  @Test
  fun responseCookiesStayBoundedUnderHeavyTraffic() {
    val jar = AndroidCookieJar(manager = null)
    val url = "https://stream.example.com/playlist.m3u8".toHttpUrl()
    val futureExpires = System.currentTimeMillis() + 600_000L

    val batch =
      (1..(AndroidCookieJar.MAX_RESPONSE_COOKIES + 150)).map { idx ->
        Cookie
          .Builder()
          .domain("example.com")
          .path("/")
          .name("k_$idx")
          .value("v_$idx")
          .expiresAt(futureExpires)
          .build()
      }

    jar.saveFromResponse(url, batch)
    assertEquals(AndroidCookieJar.MAX_RESPONSE_COOKIES, jar.cachedResponseCookieCount())
  }

  @Test
  fun mergeRequestCookiesPreventsWebViewNameDuplicatesAndKeepsRichAttributes() {
    val jar = AndroidCookieJar(manager = null)
    val primaryUrl = "https://cdn.sub.example.com/hls/master.m3u8".toHttpUrl()
    val futureExpires = System.currentTimeMillis() + 600_000L

    val okHttpRootCookie =
      Cookie
        .Builder()
        .domain("example.com")
        .path("/")
        .name("sid")
        .value("rich-token")
        .httpOnly()
        .secure()
        .expiresAt(futureExpires)
        .build()

    val okHttpScopedCookie =
      Cookie
        .Builder()
        .domain("example.com")
        .path("/hls")
        .name("sid")
        .value("scoped-token")
        .build()

    val duplicateWebViewSid = Cookie.parse(primaryUrl, "sid=webview-fallback")!!
    val extraWebViewTheme = Cookie.parse(primaryUrl, "theme=dark")!!

    val merged =
      jar.mergeRequestCookies(
        matchingResponseCookies = listOf(okHttpRootCookie, okHttpScopedCookie),
        webViewCookies = listOf(duplicateWebViewSid, extraWebViewTheme),
      )

    assertEquals(3, merged.size)
    assertEquals(2, merged.count { it.name == "sid" })
    assertEquals(1, merged.count { it.name == "theme" })
    assertTrue(merged.first { it.name == "sid" }.httpOnly)
  }

  @Test
  fun toNetscapeLineFormatsSubdomainDotPrefixAndSanitizesControlChars() {
    val jar = AndroidCookieJar(manager = null)
    val futureExpires = System.currentTimeMillis() + 600_000L

    val domainCookie =
      Cookie
        .Builder()
        .domain("example.com")
        .path("/")
        .name("session")
        .value("abc\tdef\r\n#injected.evil\tTRUE")
        .httpOnly()
        .secure()
        .expiresAt(futureExpires)
        .build()

    val domainLine = with(jar) { domainCookie.toNetscapeLineOrNull() }
    assertNotNull(domainLine)
    assertTrue("Expected #HttpOnly_.example.com prefix, got $domainLine", domainLine!!.startsWith("#HttpOnly_.example.com\tTRUE\t/\tTRUE\t"))
    assertFalse("Sanitized Netscape line must not contain newline", domainLine.contains('\n') || domainLine.contains('\r'))
    assertEquals(7, domainLine.split('\t').size)

    val hostOnlyCookie =
      Cookie
        .Builder()
        .hostOnlyDomain("media.example.com")
        .path("/watch")
        .name("edge")
        .value("1")
        .build()

    val hostLine = with(jar) { hostOnlyCookie.toNetscapeLineOrNull() }
    assertNotNull(hostLine)
    assertTrue("Host-only cookie must not gain leading dot", hostLine!!.startsWith("media.example.com\tFALSE\t/watch\tFALSE\t"))
    assertEquals(7, hostLine.split('\t').size)
  }
}
