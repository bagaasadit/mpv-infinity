/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player.controls.components

import org.junit.Assert.assertEquals
import org.junit.Test

class VerticalSlidersPercentageTest {

  @Test
  fun floatPercentageHandlesZeroSpanInvertedRangeAndNonFiniteValues() {
    assertEquals(0f, percentage(5f, 5f..5f), 0.0001f)
    assertEquals(0f, percentage(5f, 10f..5f), 0.0001f)
    assertEquals(0f, percentage(Float.NaN, 0f..10f), 0.0001f)
    assertEquals(0f, percentage(Float.POSITIVE_INFINITY, 0f..10f), 0.0001f)
    assertEquals(0.5f, percentage(5f, 0f..10f), 0.0001f)
    assertEquals(1f, percentage(20f, 0f..10f), 0.0001f)
  }

  @Test
  fun intPercentageHandlesZeroSpanAndLargeBoundsWithoutOverflow() {
    assertEquals(0f, percentage(0, 0..0), 0.0001f)
    assertEquals(0f, percentage(5, 10..5), 0.0001f)

    val largeRange = -1_500_000_000..1_500_000_000
    assertEquals(0f, percentage(-1_500_000_000, largeRange), 0.0001f)
    assertEquals(0.5f, percentage(0, largeRange), 0.0001f)
    assertEquals(1f, percentage(1_500_000_000, largeRange), 0.0001f)
  }
}
