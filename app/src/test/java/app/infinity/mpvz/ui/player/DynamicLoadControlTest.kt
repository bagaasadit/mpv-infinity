/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class DynamicLoadControlTest {

  private fun newControl(targetDalvikMb: Int = 32): DynamicLoadControl =
    DynamicLoadControl(
      targetDalvikMb = targetDalvikMb,
      allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
      startBufferMs = 1_500,
    )

  @Test
  fun backBufferDurationMatchesTargetDalvikCeiling() {
    assertEquals(0L, newControl(targetDalvikMb = 32).getBackBufferDurationUs(PlayerId.UNSET))
    assertEquals(0L, newControl(targetDalvikMb = 48).getBackBufferDurationUs(PlayerId.UNSET))
    assertEquals(2_000_000L, newControl(targetDalvikMb = 64).getBackBufferDurationUs(PlayerId.UNSET))
  }

  @Test
  fun hysteresisTransitionsBetweenMinAndMaxBuffer() {
    val control = newControl(targetDalvikMb = 32)
    val maxHeap = 512L * 1024L * 1024L
    val healthyFree = 256L * 1024L * 1024L

    // Initial state has isLoading = false, so middle window does not spuriously load.
    assertFalse(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 10_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )

    // Dropping below 3s minimum triggers loading.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 2_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )

    // Stays true through middle window while filling toward 20s ceiling.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 8L * 1024L * 1024L,
        bufferedUs = 10_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )

    // Hitting 20s ceiling clears isLoading = false.
    assertFalse(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 8L * 1024L * 1024L,
        bufferedUs = 20_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )

    // Stays false while draining across the hysteresis band until < 3s.
    assertFalse(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 8L * 1024L * 1024L,
        bufferedUs = 10_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 8L * 1024L * 1024L,
        bufferedUs = 2_999_999L,
        playbackSpeed = 1.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )
  }

  @Test
  fun minBufferScalesWithPlaybackSpeedAndAllocatorCapApplies() {
    val control = newControl(targetDalvikMb = 32)
    val maxHeap = 512L * 1024L * 1024L
    val healthyFree = 256L * 1024L * 1024L

    // At 2x speed, minBufferUs scales from 3s to 6s, so 5s triggers starvation loading.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 5_000_000L,
        playbackSpeed = 2.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )

    // Hard Dalvik sample-queue ceiling overrides starvation guard.
    assertFalse(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 32L * 1024L * 1024L,
        bufferedUs = 500_000L,
        playbackSpeed = 2.0f,
        freeHeapBytes = healthyFree,
        maxHeapBytes = maxHeap,
      ),
    )
  }

  @Test
  fun proportionalHeapHeadroomAppliesOnLowHeapDevices() {
    val control = newControl(targetDalvikMb = 32)
    val lowMaxHeap = 192L * 1024L * 1024L // Quarter = 48MB (< 96MB cap)

    // Enter loading state first.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 2_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = 60L * 1024L * 1024L,
        maxHeapBytes = lowMaxHeap,
      ),
    )

    // 60MB free >= 48MB quarter headroom -> allows optional buffering.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 10_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = 60L * 1024L * 1024L,
        maxHeapBytes = lowMaxHeap,
      ),
    )

    // 40MB free < 48MB headroom -> pauses optional loading.
    assertFalse(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 10_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = 40L * 1024L * 1024L,
        maxHeapBytes = lowMaxHeap,
      ),
    )

    // Minimum starvation guard (< 3s) still holds even under low heap headroom.
    assertTrue(
      control.evaluateShouldContinueLoading(
        allocatedBytes = 4L * 1024L * 1024L,
        bufferedUs = 1_000_000L,
        playbackSpeed = 1.0f,
        freeHeapBytes = 40L * 1024L * 1024L,
        maxHeapBytes = lowMaxHeap,
      ),
    )
  }
}
