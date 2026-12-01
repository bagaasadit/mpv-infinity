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
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalMonitorTest {

  @Test
  fun clampAmbientSampleBudgetFollowsRemainingHeadroomThresholds() {
    val baseline = 24
    assertEquals(24, ThermalMonitor.clampAmbientSampleBudget(baseline, 1.0f))
    assertEquals(24, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.30f))
    assertEquals(24, ThermalMonitor.clampAmbientSampleBudget(baseline, Float.NaN))
    assertEquals(24, ThermalMonitor.clampAmbientSampleBudget(baseline, Float.POSITIVE_INFINITY))

    assertEquals(12, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.25f))
    assertEquals(12, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.20f))

    assertEquals(8, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.15f))
    assertEquals(8, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.10f))

    assertEquals(4, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.09f))
    assertEquals(4, ThermalMonitor.clampAmbientSampleBudget(baseline, 0.0f))

    assertEquals(6, ThermalMonitor.clampAmbientSampleBudget(baselineBudget = 6, headroom = 0.25f))
  }

  @Test
  fun shouldThrottleAnime4KTriggersOnlyOnSevereRemainingHeadroom() {
    assertFalse(ThermalMonitor.shouldThrottleAnime4K(1.0f))
    assertFalse(ThermalMonitor.shouldThrottleAnime4K(0.30f))
    assertFalse(ThermalMonitor.shouldThrottleAnime4K(0.10f))
    assertFalse(ThermalMonitor.shouldThrottleAnime4K(Float.NaN))

    assertTrue(ThermalMonitor.shouldThrottleAnime4K(0.09f))
    assertTrue(ThermalMonitor.shouldThrottleAnime4K(0.0f))
  }
}
