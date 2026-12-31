/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.amoro.config;

import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Stream;

public class TestOptimizingConfig {

  private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
  private static final ZoneId ZONE = ZoneId.systemDefault();
  private static final long HOUR_MS = 60 * 60 * 1000L;

  @Test
  public void maxFragmentSizeDividesTargetSizeByRatio() {
    OptimizingConfig config = new OptimizingConfig().setTargetSize(128 << 20).setFragmentRatio(8);
    Assertions.assertEquals(16 << 20, config.maxFragmentSize());
  }

  @Test
  public void nonPositiveFragmentRatioIsClampedToOne() {
    OptimizingConfig zero = new OptimizingConfig().setTargetSize(128 << 20).setFragmentRatio(0);
    Assertions.assertEquals(1, zero.getFragmentRatio());
    Assertions.assertEquals(128 << 20, zero.maxFragmentSize());

    OptimizingConfig negative =
        new OptimizingConfig()
            .setTargetSize(128 << 20)
            .setFragmentRatio(-2)
            .setMajorDuplicateRatio(0.5);
    Assertions.assertEquals(1, negative.getFragmentRatio());
    Assertions.assertEquals(128 << 20, negative.maxFragmentSize());
    Assertions.assertEquals(64 << 20, negative.maxDuplicateSize());
  }

  @Test
  public void useRoaringBitmapInPlanningDefaultsToFalse() {
    Assertions.assertFalse(new OptimizingConfig().isUseRoaringBitmapInPlanning());
  }

  @Test
  public void setUseRoaringBitmapInPlanningUpdatesValue() {
    OptimizingConfig config = new OptimizingConfig().setUseRoaringBitmapInPlanning(true);
    Assertions.assertTrue(config.isUseRoaringBitmapInPlanning());
  }

  @Test
  public void equalsAndHashCodeRespectUseRoaringBitmapInPlanning() {
    OptimizingConfig enabled = new OptimizingConfig().setUseRoaringBitmapInPlanning(true);
    OptimizingConfig enabledCopy = new OptimizingConfig().setUseRoaringBitmapInPlanning(true);
    OptimizingConfig disabled = new OptimizingConfig().setUseRoaringBitmapInPlanning(false);

    Assertions.assertEquals(enabled, enabledCopy);
    Assertions.assertEquals(enabled.hashCode(), enabledCopy.hashCode());
    Assertions.assertNotEquals(enabled, disabled);
  }

  @Test
  public void toStringContainsUseRoaringBitmapInPlanning() {
    OptimizingConfig config = new OptimizingConfig().setUseRoaringBitmapInPlanning(true);
    Assertions.assertTrue(config.toString().contains("useRoaringBitmapInPlanning=true"));
  }

  
  /** Checks that a disabled time window only matches the times it covers. */
  @ParameterizedTest
  @MethodSource("disabledTimeWindowMatchingCases")
  public void disabledTimeWindowMatchesOnlyCoveredTimes(
      String window, long time, boolean expected) {
    Assertions.assertEquals(
        expected,
        new OptimizingConfig().setDisabledTimeWindow(window).isInDisabledTimeWindow(time));
  }

  static Stream<Arguments> disabledTimeWindowMatchingCases() {
    long now = System.currentTimeMillis();
    String currentWindow = windowAround(now, 10, 10);
    return Stream.of(
        // An absent property never matches
        Arguments.of(null, now, false),
        // The current time is inside the window
        Arguments.of(currentWindow, now, true),
        // The current time is outside a window two hours later
        Arguments.of(windowAround(now + 2 * HOUR_MS, 10, 10), now, false),
        // Any matching window of a multi-window value matches
        Arguments.of(windowAround(now + 4 * HOUR_MS, 10, 10) + "," + currentWindow, now, true),
        // Both boundaries are inclusive
        Arguments.of("10:00-11:00", millisAt(LocalTime.of(10, 0)), true),
        Arguments.of("10:00-11:00", millisAt(LocalTime.of(11, 0)), true),
        Arguments.of("10:00-11:00", millisAt(LocalTime.of(11, 1)), false),
        // Windows crossing midnight match on both sides of midnight
        Arguments.of("23:00-02:00", millisAt(LocalTime.of(23, 30)), true),
        Arguments.of("23:00-02:00", millisAt(LocalTime.of(2, 0)), true),
        Arguments.of("23:00-02:00", millisAt(LocalTime.of(12, 0)), false));
  }

  /** Checks that whitespace and time shorthand are normalized into canonical form. */
  @ParameterizedTest
  @MethodSource("disabledTimeWindowNormalizationCases")
  public void disabledTimeWindowIsNormalized(String raw, String expected) {
    Assertions.assertEquals(
        expected, new OptimizingConfig().setDisabledTimeWindow(raw).getDisabledTimeWindow());
  }

  static Stream<Arguments> disabledTimeWindowNormalizationCases() {
    return Stream.of(
        // Absent or blank values are treated as unset
        Arguments.of(null, null),
        Arguments.of("", null),
        Arguments.of("   ", null),
        Arguments.of("\u2003", null),
        // Whitespace is removed
        Arguments.of(" 02:00 - 04:30 , 23:00 - 02:00 ", "02:00-04:30,23:00-02:00"),
        // Single-digit hour is padded
        Arguments.of("2:00-4:30", "02:00-04:30"),
        // Omitted minutes default to zero
        Arguments.of("2-3", "02:00-03:00"),
        Arguments.of("2:3-3", "02:03-03:00"),
        Arguments.of("2:03-3", "02:03-03:00"));
  }

  /** Checks that invalid window values fail during parsing. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "02:00",
        "02:00-02:00",
        "02:00-04:30,13:00",
        "02:00-04:30,",
        "+2:00-04:30",
        "25:00-26:00",
        "24:00-02:00",
        "00:00-24:00",
        "02:00:30-04:30:30"
      })
  public void invalidDisabledTimeWindowFailsFast(String window) {
    Assertions.assertThrows(
        IllegalArgumentException.class, () -> new OptimizingConfig().setDisabledTimeWindow(window));
  }

  /** Checks that the window value affects config equality. */
  @Test
  public void disabledTimeWindowAffectsEquality() {
    // Equivalent notations and blank values normalize to the same config
    Assertions.assertEquals(
        new OptimizingConfig().setDisabledTimeWindow("02:00-04:30"),
        new OptimizingConfig().setDisabledTimeWindow("2:00-4:30"));
    Assertions.assertEquals(
        new OptimizingConfig().setDisabledTimeWindow(""),
        new OptimizingConfig().setDisabledTimeWindow("   "));
    // Different windows produce different configs
    OptimizingConfig first = new OptimizingConfig().setDisabledTimeWindow("02:00-04:30");
    OptimizingConfig second = new OptimizingConfig().setDisabledTimeWindow("03:00-05:30");
    Assertions.assertNotEquals(first, second);
    Assertions.assertNotEquals(first.hashCode(), second.hashCode());
  }

  /** Checks that the window value is restored from the persisted table configuration. */
  @Test
  public void disabledTimeWindowSurvivesJsonRoundTrip() throws Exception {
    OptimizingConfig original =
        new OptimizingConfig().setFragmentRatio(8).setDisabledTimeWindow("2:00-4:30,23:00-02:00");
    ObjectMapper mapper = new ObjectMapper();
    OptimizingConfig restored =
        mapper.readValue(mapper.writeValueAsString(original), OptimizingConfig.class);
    Assertions.assertEquals(original, restored);
    Assertions.assertEquals("02:00-04:30,23:00-02:00", restored.getDisabledTimeWindow());
    Assertions.assertTrue(restored.isInDisabledTimeWindow(millisAt(LocalTime.of(3, 0))));
  }

  /** Builds a window string around the given time. */
  private static String windowAround(long epochMillis, long beforeMinutes, long afterMinutes) {
    LocalTime local = Instant.ofEpochMilli(epochMillis).atZone(ZONE).toLocalTime();
    return local.minusMinutes(beforeMinutes).format(HH_MM)
        + "-"
        + local.plusMinutes(afterMinutes).format(HH_MM);
  }

  /** Converts a time of the current day to epoch millis. */
  private static long millisAt(LocalTime time) {
    return LocalDate.now(ZONE).atTime(time).atZone(ZONE).toInstant().toEpochMilli();
  }
}
