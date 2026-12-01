/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.repository.subtitle

import java.nio.charset.Charset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineSubtitleFileStoreEncodingTest {

  @Test
  fun stripsUtf8BomAndConvertsUtf16BomsToUtf8() {
    val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "1\nHello".toByteArray(Charsets.UTF_8)
    assertEquals("1\nHello", OnlineSubtitleFileStore.normalizeSubtitleEncoding(utf8Bom, "srt").toString(Charsets.UTF_8))

    val text = "1\n00:00:01,000 --> 00:00:02,000\nCafé\n"
    val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
    assertEquals(text, OnlineSubtitleFileStore.normalizeSubtitleEncoding(utf16Le, "srt").toString(Charsets.UTF_8))

    val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
    assertEquals(text, OnlineSubtitleFileStore.normalizeSubtitleEncoding(utf16Be, "srt").toString(Charsets.UTF_8))
  }

  @Test
  fun convertsRussianArabicJapaneseToUtf8WithoutMojibake() {
    val ruText = "1\n00:00:01,000 --> 00:00:02,000\nПривет мир\n"
    val ruBytes = ruText.toByteArray(Charset.forName("windows-1251"))
    assertEquals(
      ruText,
      OnlineSubtitleFileStore.normalizeSubtitleEncoding(ruBytes, "srt", language = "ru").toString(Charsets.UTF_8),
    )

    val arText = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا بالعالم\n"
    val arBytes = arText.toByteArray(Charset.forName("windows-1256"))
    assertEquals(
      arText,
      OnlineSubtitleFileStore.normalizeSubtitleEncoding(arBytes, "srt", language = "ar").toString(Charsets.UTF_8),
    )

    val jaText = "1\n00:00:01,000 --> 00:00:02,000\nこんにちは世界\n"
    val jaBytes = jaText.toByteArray(Charset.forName("Shift_JIS"))
    assertEquals(
      jaText,
      OnlineSubtitleFileStore.normalizeSubtitleEncoding(jaBytes, "srt", language = "ja").toString(Charsets.UTF_8),
    )
  }

  @Test
  fun preservesUnknownNonUtf8BytesWithoutWindows1252Corruption() {
    val rawCp1251 = "Привет".toByteArray(Charset.forName("windows-1251"))
    val out = OnlineSubtitleFileStore.normalizeSubtitleEncoding(rawCp1251, "srt", declaredEncoding = null, language = null)
    assertArrayEquals(rawCp1251, out)
  }
}
