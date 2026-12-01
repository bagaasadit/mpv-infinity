/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.utils.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sign
import kotlin.random.Random

class MediaInfoParserCompareTest {

  private fun cmp(
    a: Pair<String, Int?>,
    b: Pair<String, Int?>,
  ): Int = MediaInfoParser.compareMediaFiles(a.first, a.second, b.first, b.second)

  @Test
  fun comparatorIsTransitiveAntisymmetricAndTimSortSafe() {
    val items =
      listOf(
        "Show.S01E01.mkv" to 0,
        "Show.S01E02.mkv" to 1,
        "Show.S01E10.mkv" to 2,
        "Show.S02E01.mkv" to 3,
        "Show.Episode.03.mkv" to 4,
        "Anime - 04.mkv" to 5,
        "Anime - 12.mkv" to 6,
        "Show.S01.Special.mkv" to 7,
        "Alpha Movie.mkv" to 8,
        "Middle Film.mkv" to 9,
        "Trailer.mp4" to 10,
        "Zeta Cut.mkv" to 11,
        "Special Feature 2.mkv" to 12,
        "Special Feature 10.mkv" to 13,
        "Clip (2024).mkv" to 14,
        "Bonus.mkv" to null,
        "Duplicate.mkv" to 2,
        "Duplicate.mkv" to 5,
        "Season 01 Pack.mkv" to 15,
        "Episode 9.mkv" to 16,
      )

    for (i in items.indices) {
      assertEquals("Reflexivity failed for ${items[i]}", 0, cmp(items[i], items[i]))
      for (j in items.indices) {
        val ab = cmp(items[i], items[j])
        val ba = cmp(items[j], items[i])
        assertEquals("Antisymmetry failed for ${items[i]} vs ${items[j]}", ab.sign, -ba.sign)
        for (k in items.indices) {
          val bc = cmp(items[j], items[k])
          val ac = cmp(items[i], items[k])
          if (ab > 0 && bc > 0) {
            assertTrue("Transitivity (>0) failed for ${items[i]}, ${items[j]}, ${items[k]}", ac > 0)
          }
          if (ab == 0 && bc == 0) {
            assertEquals("Equivalence transitivity failed", 0, ac)
          }
        }
      }
    }

    val comparator = Comparator<Pair<String, Int?>> { a, b -> cmp(a, b) }
    val baseline = items.sortedWith(comparator)
    val rng = Random(42)
    repeat(20) {
      val sorted = items.shuffled(rng).sortedWith(comparator)
      assertEquals(baseline, sorted)
    }
  }
}
