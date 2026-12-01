/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Utility object that wraps Android's [PowerManager.getThermalHeadroom] API
 * (available from Android 11 / API 30 onward) to give the player pipeline a
 * proactive view of the device's thermal margin.
 *
 * Callers sample headroom at a low frequency (e.g. every 10 seconds) and use
 * the result to scale down GPU-intensive workloads — ambient shader sample
 * budgets, Anime4K quality tiers, frame-interpolation complexity — *before*
 * the OS is forced to hard-throttle CPU/GPU clocks.  Preventing thermal
 * throttling also prevents the visible frame-rate hitching and battery drain
 * that follow sustained SoC heat buildup.
 */
object ThermalMonitor {
  private const val TAG = "ThermalMonitor"

  /**
   * Seconds of thermal forecast requested from [PowerManager.getThermalHeadroom].
   * 10 s is a reasonable balance between responsiveness and API cost.
   */
  private const val FORECAST_SECONDS = 10

  /**
   * Returns the device's current thermal headroom as a value in **[0f, 1f]**.
   *
   * - **1.0** – device is cool; full quality is safe.
   * - **0.0** – device is at its thermal limit; quality should be at minimum.
   *
   * Falls back to **1.0f** (no restriction) on devices below API 30, or when
   * the API call fails for any reason (e.g. no thermal sensor support).
   */
  fun getHeadroom(context: Context): Float {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1.0f
    return try {
      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      // PowerManager.getThermalHeadroom() returns 0.0 when cool, ~0.85 when light throttling
      // begins, >=1.0 at severe/critical thermal limits, and NaN when unsupported/rate-limited.
      // Convert to remaining thermal headroom in [0f, 1f] (1.0 = cool, 0.0 = severe limit).
      val raw = pm.getThermalHeadroom(FORECAST_SECONDS)
      if (!raw.isFinite() || raw <= 0f) return 1.0f
      (1.0f - raw).coerceIn(0f, 1f)
    } catch (e: Exception) {
      Log.w(TAG, "Thermal headroom unavailable: ${e.message}")
      1.0f
    }
  }

  /**
   * Maps remaining thermal [headroom] (`1.0f` = cool, `0.0f` = severe limit) to a capped
   * ambient-shader sample budget.
   *
   * | Remaining | Raw API  | Severity | Max budget |
   * |-----------|----------|----------|------------|
   * | >= 0.30   | <= 0.70  | Cool     | uncapped   |
   * | 0.20–0.30 | 0.70–0.80| Mild     | 12         |
   * | 0.10–0.20 | 0.80–0.90| Moderate | 8          |
   * | < 0.10    | >= 0.90  | Severe   | 4 (Eco)    |
   */
  fun clampAmbientSampleBudget(
    baselineBudget: Int,
    headroom: Float,
  ): Int =
    if (!headroom.isFinite()) {
      baselineBudget
    } else {
      when {
        headroom < 0.10f -> baselineBudget.coerceAtMost(4)
        headroom < 0.20f -> baselineBudget.coerceAtMost(8)
        headroom < 0.30f -> baselineBudget.coerceAtMost(12)
        else -> baselineBudget
      }
    }

  /**
   * Returns **true** when the device's remaining thermal headroom is severe enough (`< 0.10f`,
   * i.e. Android `getThermalHeadroom >= 0.90f`) that Anime4K should be reduced or disabled.
   */
  fun shouldThrottleAnime4K(headroom: Float): Boolean = headroom.isFinite() && headroom < 0.10f
}
