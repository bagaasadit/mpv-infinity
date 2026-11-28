/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player.controls.components.panels

import app.infinity.mpvz.preferences.SubtitleJustification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleSettingsStateResolutionTest {

  @Test
  fun resolveSubtitleJustificationMatchesKnownValues() {
    assertEquals(SubtitleJustification.Left, resolveSubtitleJustification("left"))
    assertEquals(SubtitleJustification.Center, resolveSubtitleJustification("center"))
    assertEquals(SubtitleJustification.Right, resolveSubtitleJustification("right"))
    assertEquals(SubtitleJustification.Auto, resolveSubtitleJustification("auto"))
  }

  @Test
  fun resolveSubtitleJustificationFallsBackOnNullEmptyOrUnknown() {
    assertEquals(SubtitleJustification.Auto, resolveSubtitleJustification(null))
    assertEquals(SubtitleJustification.Auto, resolveSubtitleJustification(""))
    assertEquals(SubtitleJustification.Auto, resolveSubtitleJustification("unknown"))
    assertEquals(
      SubtitleJustification.Left,
      resolveSubtitleJustification(null, fallback = SubtitleJustification.Left),
    )
    assertEquals(
      SubtitleJustification.Center,
      resolveSubtitleJustification("invalid", fallback = SubtitleJustification.Center),
    )
  }

  @Test
  fun resolveSubtitleBorderStyleMatchesKnownValues() {
    assertEquals(
      SubtitlesBorderStyle.OutlineAndShadow,
      resolveSubtitleBorderStyle("outline-and-shadow"),
    )
    assertEquals(SubtitlesBorderStyle.OpaqueBox, resolveSubtitleBorderStyle("opaque-box"))
    assertEquals(SubtitlesBorderStyle.BackgroundBox, resolveSubtitleBorderStyle("background-box"))
  }

  @Test
  fun resolveSubtitleBorderStyleFallsBackOnNullEmptyOrUnknown() {
    assertEquals(SubtitlesBorderStyle.OutlineAndShadow, resolveSubtitleBorderStyle(null))
    assertEquals(SubtitlesBorderStyle.OutlineAndShadow, resolveSubtitleBorderStyle(""))
    assertEquals(SubtitlesBorderStyle.OutlineAndShadow, resolveSubtitleBorderStyle("custom"))
    assertEquals(
      SubtitlesBorderStyle.OpaqueBox,
      resolveSubtitleBorderStyle(null, fallback = SubtitlesBorderStyle.OpaqueBox),
    )
    assertEquals(
      SubtitlesBorderStyle.BackgroundBox,
      resolveSubtitleBorderStyle("unknown", fallback = SubtitlesBorderStyle.BackgroundBox),
    )
  }

  @Test
  fun parseSubtitleHexColorParsesValidSixAndEightDigitHex() {
    assertEquals(0xFFFF0000.toInt(), parseSubtitleHexColor("#FF0000"))
    assertEquals(0xFF00FF88.toInt(), parseSubtitleHexColor("#00ff88"))
    assertEquals(0x80112233.toInt(), parseSubtitleHexColor("  #80112233  "))
    assertEquals(0x00000000, parseSubtitleHexColor("#00000000"))
  }

  @Test
  fun parseSubtitleHexColorRejectsMalformedInputsWithoutThrowing() {
    assertNull(parseSubtitleHexColor(null))
    assertNull(parseSubtitleHexColor(""))
    assertNull(parseSubtitleHexColor("invalid"))
    assertNull(parseSubtitleHexColor("#123"))
    assertNull(parseSubtitleHexColor("#GGGGGG"))
    assertNull(parseSubtitleHexColor("1.0/1.0/1.0/1.0"))
  }

  @Test
  fun resolveCurrentSubtitleColorUsesParsedColorOrFallback() {
    val fallback = 0xFF123456.toInt()
    assertEquals(0xFFABCDEF.toInt(), resolveCurrentSubtitleColor("#ABCDEF", fallback))
    assertEquals(0x40ABCDEF, resolveCurrentSubtitleColor("#40abcdef", fallback))
    assertEquals(fallback, resolveCurrentSubtitleColor(null, fallback))
    assertEquals(fallback, resolveCurrentSubtitleColor("", fallback))
    assertEquals(fallback, resolveCurrentSubtitleColor("1.0/1.0/1.0/1.0", fallback))
    assertEquals(fallback, resolveCurrentSubtitleColor("#123", fallback))
  }
}
