/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.util.Log

class AudioEqualizerManager {
  private var equalizer: Equalizer? = null
  private var loudnessEnhancer: LoudnessEnhancer? = null
  private var isInitialized = false
  private var attachedSessionId: Int = 0

  @Synchronized
  fun initSession(sessionId: Int = 0) {
    if (sessionId <= 0) {
      Log.d("AudioEqualizerManager", "Skipping hardware AudioFx attach for invalid sessionId=$sessionId")
      return
    }
    if (isInitialized && attachedSessionId == sessionId) {
      return
    }
    release()
    try {
      val eq = Equalizer(0, sessionId)
      equalizer = eq
      Log.d("AudioEqualizerManager", "Hardware Equalizer attached to audio session $sessionId")
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to attach hardware Equalizer: ${e.message}")
    }

    try {
      val enhancer = LoudnessEnhancer(sessionId)
      loudnessEnhancer = enhancer
      Log.d("AudioEqualizerManager", "Hardware LoudnessEnhancer attached to audio session $sessionId")
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to attach LoudnessEnhancer: ${e.message}")
    }

    if (equalizer != null || loudnessEnhancer != null) {
      isInitialized = true
      attachedSessionId = sessionId
    }
  }

  @Synchronized
  fun disableIfInitialized() {
    if (!isInitialized) return
    try {
      equalizer?.enabled = false
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to disable equalizer: ${e.message}")
    }
    try {
      loudnessEnhancer?.enabled = false
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to disable LoudnessEnhancer: ${e.message}")
    }
  }

  @Synchronized
  fun updateState(
    enabled: Boolean,
    bandGains: List<Int>,
    volumeBoostDb: Int,
  ) {
    if (!isInitialized) {
      return
    }

    try {
      equalizer?.let { eq ->
        eq.enabled = enabled
        if (enabled) {
          val numBands = eq.numberOfBands.toInt()
          val range = eq.bandLevelRange
          val minMB = range[0].toInt()
          val maxMB = range[1].toInt()
          bandGains.forEachIndexed { index, db ->
            if (index < numBands) {
              val targetMB = (db * 100).coerceIn(minMB, maxMB).toShort()
              eq.setBandLevel(index.toShort(), targetMB)
            }
          }
        }
      }
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to set equalizer levels: ${e.message}")
    }

    try {
      loudnessEnhancer?.let { enhancer ->
        if (enabled && volumeBoostDb > 0) {
          enhancer.setTargetGain(volumeBoostDb * 100)
          enhancer.enabled = true
        } else {
          enhancer.enabled = false
        }
      }
    } catch (e: Exception) {
      Log.e("AudioEqualizerManager", "Failed to set LoudnessEnhancer gain: ${e.message}")
    }
  }

  @Synchronized
  fun release() {
    runCatching { equalizer?.release() }
    runCatching { loudnessEnhancer?.release() }
    equalizer = null
    loudnessEnhancer = null
    isInitialized = false
    attachedSessionId = 0
  }
}
