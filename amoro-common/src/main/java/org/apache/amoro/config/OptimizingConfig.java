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

import org.apache.amoro.shade.guava32.com.google.common.base.MoreObjects;
import org.apache.amoro.shade.guava32.com.google.common.base.Objects;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.apache.commons.lang3.StringUtils;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Configuration for optimizing process scheduling and executing. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class OptimizingConfig {

  /** Delimiter between multiple disabled time windows. */
  private static final String WINDOW_DELIMITER = ",";
  /** Delimiter between the start time and end time of one window. */
  private static final String TIME_DELIMITER = "-";

  private static final Pattern TIME_WINDOW_PATTERN =
      Pattern.compile("(\\d{1,2})(?::(\\d{1,2}))?-(\\d{1,2})(?::(\\d{1,2}))?");

  // self-optimizing.enabled
  private boolean enabled;

  // table-summary.enabled
  private boolean tableSummaryEnabled;

  private boolean allowPartialCommit;

  // self-optimizing.quota
  private double targetQuota;

  // self-optimizing.group
  private String optimizerGroup;

  // self-optimizing.disabled-time-window
  private String disabledTimeWindow;

  // Parsed form of disabledTimeWindow; rebuilt by the setter after JSON deserialization.
  private transient List<LocalTime[]> disabledTimeWindows = Collections.emptyList();

  // self-optimizing.execute.num-retries
  private int maxExecuteRetryCount;

  // self-optimizing.commit.num-retries
  private int maxCommitRetryCount;

  // self-optimizing.target-size
  private long targetSize;

  // self-optimizing.max-task-size-bytes
  private long maxTaskSize;

  // self-optimizing.max-file-count
  private int maxFileCount;

  // read.split.open-file-cost
  private long openFileCost;

  // self-optimizing.fragment-ratio
  private int fragmentRatio;

  // self-optimizing.min-target-size-ratio
  private double minTargetSizeRatio;

  // self-optimizing.minor.trigger.file-count
  private int minorLeastFileCount;

  // self-optimizing.minor.trigger.interval
  private int minorLeastInterval;

  // self-optimizing.major.trigger.duplicate-ratio
  private double majorDuplicateRatio;

  // self-optimizing.full.trigger.interval
  private int fullTriggerInterval;

  // self-optimizing.full.rewrite-all-files
  private boolean fullRewriteAllFiles;

  // self-optimizing.filter
  private String filter;

  // base.file-index.hash-bucket
  private int baseHashBucket;

  // base.refresh-interval
  private long baseRefreshInterval;

  // base.hive.refresh-interval
  private long hiveRefreshInterval;

  // self-optimizing.min-plan-interval
  private long minPlanInterval;

  // self-optimizing.evaluation.file-size.mse-tolerance
  private long evaluationMseTolerance;

  // self-optimizing.evaluation.fallback-interval
  private long evaluationFallbackInterval;

  // self-optimizing.refresh-table.adaptive.max-interval-ms
  private long refreshTableAdaptiveMaxIntervalMs;

  // self-optimizing.refresh-table.adaptive.increase-step-ms
  private long refreshTableAdaptiveIncreaseStepMs;

  // self-optimizing.roaring-bitmap-in-planning.enabled
  private boolean useRoaringBitmapInPlanning;

  public OptimizingConfig() {}

  public boolean isEnabled() {
    return enabled;
  }

  public OptimizingConfig setEnabled(boolean enabled) {
    this.enabled = enabled;
    return this;
  }

  public boolean isTableSummaryEnabled() {
    return tableSummaryEnabled;
  }

  public OptimizingConfig setTableSummaryEnabled(boolean tableSummaryEnabled) {
    this.tableSummaryEnabled = tableSummaryEnabled;
    return this;
  }

  public boolean isAllowPartialCommit() {
    return allowPartialCommit;
  }

  public OptimizingConfig setAllowPartialCommit(boolean allowPartialCommit) {
    this.allowPartialCommit = allowPartialCommit;
    return this;
  }

  public double getTargetQuota() {
    return targetQuota;
  }

  public OptimizingConfig setTargetQuota(double targetQuota) {
    this.targetQuota = targetQuota;
    return this;
  }

  public long getMinPlanInterval() {
    return minPlanInterval;
  }

  public OptimizingConfig setMinPlanInterval(long minPlanInterval) {
    this.minPlanInterval = minPlanInterval;
    return this;
  }

  public String getOptimizerGroup() {
    return optimizerGroup;
  }

  public OptimizingConfig setOptimizerGroup(String optimizerGroup) {
    this.optimizerGroup = optimizerGroup;
    return this;
  }

  public String getDisabledTimeWindow() {
    return disabledTimeWindow;
  }

  /**
   * Parses comma-separated disabled windows in {@code H[:mm]-H[:mm]} form and stores their
   * canonical {@code HH:mm-HH:mm} representation. Blank values clear the setting.
   */
  public OptimizingConfig setDisabledTimeWindow(String disabledTimeWindow) {
    if (StringUtils.isBlank(disabledTimeWindow)) {
      this.disabledTimeWindow = null;
      this.disabledTimeWindows = Collections.emptyList();
      return this;
    }

    String compactTimeWindow = disabledTimeWindow.replaceAll("\\s+", "");
    List<LocalTime[]> windows = parseDisabledTimeWindows(compactTimeWindow);
    this.disabledTimeWindows = windows;
    this.disabledTimeWindow =
        windows.stream()
            .map(window -> window[0] + TIME_DELIMITER + window[1])
            .collect(Collectors.joining(WINDOW_DELIMITER));
    return this;
  }

  private static List<LocalTime[]> parseDisabledTimeWindows(String compactTimeWindow) {
    List<LocalTime[]> windows = new ArrayList<>();
    try {
      for (String segment : compactTimeWindow.split(WINDOW_DELIMITER, -1)) {
        Matcher matcher = TIME_WINDOW_PATTERN.matcher(segment);
        if (!matcher.matches()) {
          throw timeWindowParseException(
              compactTimeWindow,
              "each time window must look like '9:00-18:00' or '22:00-06:00', "
                  + "minutes are optional, e.g. '9-18' equals '09:00-18:00'");
        }

        LocalTime start = parseWindowTime(matcher, 1);
        LocalTime end = parseWindowTime(matcher, 3);
        if (start.equals(end)) {
          throw timeWindowParseException(
              compactTimeWindow, "start and end of a time window must differ");
        }

        windows.add(new LocalTime[] {start, end});
      }
    } catch (DateTimeException e) {
      throw timeWindowParseException(
          compactTimeWindow, "hours must be between 0 and 23, minutes between 0 and 59");
    }
    return windows;
  }

  private static LocalTime parseWindowTime(Matcher matcher, int hourGroup) {
    String minute = matcher.group(hourGroup + 1);
    return LocalTime.of(
        Integer.parseInt(matcher.group(hourGroup)), minute == null ? 0 : Integer.parseInt(minute));
  }

  /**
   * Returns whether the given time is inside any disabled time window. Window bounds are inclusive
   * and a window whose start is after its end spans midnight.
   */
  public boolean isInDisabledTimeWindow(long currentTimeMillis) {
    if (disabledTimeWindows.isEmpty()) {
      return false;
    }

    LocalTime now =
        Instant.ofEpochMilli(currentTimeMillis).atZone(ZoneId.systemDefault()).toLocalTime();
    return disabledTimeWindows.stream().anyMatch(window -> containsTime(window, now));
  }

  private static boolean containsTime(LocalTime[] window, LocalTime time) {
    LocalTime start = window[0];
    LocalTime end = window[1];
    // time >= start
    boolean atOrAfterStart = time.compareTo(start) >= 0;
    // time <= end
    boolean atOrBeforeEnd = time.compareTo(end) <= 0;
    if (start.isAfter(end)) {
      // Overnight window, e.g. 22:00-06:00: it covers both sides of midnight.
      return atOrAfterStart || atOrBeforeEnd;
    }

    // Same-day window, e.g. 02:00-06:00: inclusive bounds.
    return atOrAfterStart && atOrBeforeEnd;
  }

  private static IllegalArgumentException timeWindowParseException(String input, String reason) {
    return new IllegalArgumentException(
        String.format("Invalid disabled time window: '%s', %s", input, reason));
  }

  public int getMaxExecuteRetryCount() {
    return maxExecuteRetryCount;
  }

  public OptimizingConfig setMaxExecuteRetryCount(int maxExecuteRetryCount) {
    this.maxExecuteRetryCount = maxExecuteRetryCount;
    return this;
  }

  public long getTargetSize() {
    return targetSize;
  }

  public OptimizingConfig setTargetSize(long targetSize) {
    this.targetSize = targetSize;
    return this;
  }

  public long getMaxTaskSize() {
    return maxTaskSize;
  }

  public OptimizingConfig setMaxTaskSize(long maxTaskSize) {
    this.maxTaskSize = maxTaskSize;
    return this;
  }

  public int getMaxFileCount() {
    return maxFileCount;
  }

  public OptimizingConfig setMaxFileCount(int maxFileCount) {
    this.maxFileCount = maxFileCount;
    return this;
  }

  public long getOpenFileCost() {
    return openFileCost;
  }

  public OptimizingConfig setOpenFileCost(long openFileCost) {
    this.openFileCost = openFileCost;
    return this;
  }

  public int getFragmentRatio() {
    return fragmentRatio;
  }

  public OptimizingConfig setFragmentRatio(int fragmentRatio) {
    this.fragmentRatio = Math.max(1, fragmentRatio);
    return this;
  }

  public double getMinTargetSizeRatio() {
    return minTargetSizeRatio;
  }

  public OptimizingConfig setMinTargetSizeRatio(double minTargetSizeRatio) {
    this.minTargetSizeRatio = minTargetSizeRatio;
    return this;
  }

  public long maxFragmentSize() {
    return targetSize / fragmentRatio;
  }

  public long maxDuplicateSize() {
    return (long) (maxFragmentSize() * majorDuplicateRatio);
  }

  public int getMinorLeastFileCount() {
    return minorLeastFileCount;
  }

  public OptimizingConfig setMinorLeastFileCount(int minorLeastFileCount) {
    this.minorLeastFileCount = minorLeastFileCount;
    return this;
  }

  public int getMinorLeastInterval() {
    return minorLeastInterval;
  }

  public OptimizingConfig setMinorLeastInterval(int minorLeastInterval) {
    this.minorLeastInterval = minorLeastInterval;
    return this;
  }

  public double getMajorDuplicateRatio() {
    return majorDuplicateRatio;
  }

  public OptimizingConfig setMajorDuplicateRatio(double majorDuplicateRatio) {
    this.majorDuplicateRatio = majorDuplicateRatio;
    return this;
  }

  public int getFullTriggerInterval() {
    return fullTriggerInterval;
  }

  public OptimizingConfig setFullTriggerInterval(int fullTriggerInterval) {
    this.fullTriggerInterval = fullTriggerInterval;
    return this;
  }

  public boolean isFullRewriteAllFiles() {
    return fullRewriteAllFiles;
  }

  public OptimizingConfig setFullRewriteAllFiles(boolean fullRewriteAllFiles) {
    this.fullRewriteAllFiles = fullRewriteAllFiles;
    return this;
  }

  public OptimizingConfig setFilter(String filter) {
    this.filter = filter;
    return this;
  }

  public String getFilter() {
    return filter;
  }

  public int getBaseHashBucket() {
    return baseHashBucket;
  }

  public OptimizingConfig setBaseHashBucket(int baseHashBucket) {
    this.baseHashBucket = baseHashBucket;
    return this;
  }

  public long getBaseRefreshInterval() {
    return baseRefreshInterval;
  }

  public OptimizingConfig setBaseRefreshInterval(long baseRefreshInterval) {
    this.baseRefreshInterval = baseRefreshInterval;
    return this;
  }

  public long getHiveRefreshInterval() {
    return hiveRefreshInterval;
  }

  public OptimizingConfig setHiveRefreshInterval(long hiveRefreshInterval) {
    this.hiveRefreshInterval = hiveRefreshInterval;
    return this;
  }

  public long getEvaluationFallbackInterval() {
    return evaluationFallbackInterval;
  }

  public OptimizingConfig setEvaluationFallbackInterval(long evaluationFallbackInterval) {
    this.evaluationFallbackInterval = evaluationFallbackInterval;
    return this;
  }

  public boolean isMetadataBasedTriggerEnabled() {
    return evaluationFallbackInterval >= 0;
  }

  public long getEvaluationMseTolerance() {
    return evaluationMseTolerance;
  }

  public OptimizingConfig setEvaluationMseTolerance(long evaluationMseTolerance) {
    this.evaluationMseTolerance = evaluationMseTolerance;
    return this;
  }

  /**
   * Adaptive refresh is enabled only when max interval is valid and greater than min interval.
   *
   * @param minInterval the minimum interval
   * @return true if the adaptive refresh is enabled
   */
  public boolean isRefreshTableAdaptiveEnabled(long minInterval) {
    return refreshTableAdaptiveMaxIntervalMs > 0 && refreshTableAdaptiveMaxIntervalMs > minInterval;
  }

  public long getRefreshTableAdaptiveMaxIntervalMs() {
    return refreshTableAdaptiveMaxIntervalMs;
  }

  public OptimizingConfig setRefreshTableAdaptiveMaxIntervalMs(
      long refreshTableAdaptiveMaxIntervalMs) {
    this.refreshTableAdaptiveMaxIntervalMs = refreshTableAdaptiveMaxIntervalMs;
    return this;
  }

  public long getRefreshTableAdaptiveIncreaseStepMs() {
    return refreshTableAdaptiveIncreaseStepMs;
  }

  public OptimizingConfig setRefreshTableAdaptiveIncreaseStepMs(
      long refreshTableAdaptiveIncreaseStepMs) {
    this.refreshTableAdaptiveIncreaseStepMs = refreshTableAdaptiveIncreaseStepMs;
    return this;
  }

  /**
   * Whether to use RoaringBitmap to index delete files during optimizing planning to reduce memory
   * usage for tables with many delete files.
   *
   * @return true if RoaringBitmap-based planning is enabled
   */
  public boolean isUseRoaringBitmapInPlanning() {
    return useRoaringBitmapInPlanning;
  }

  public OptimizingConfig setUseRoaringBitmapInPlanning(boolean useRoaringBitmapInPlanning) {
    this.useRoaringBitmapInPlanning = useRoaringBitmapInPlanning;
    return this;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    OptimizingConfig that = (OptimizingConfig) o;
    return enabled == that.enabled
        && tableSummaryEnabled == that.tableSummaryEnabled
        && allowPartialCommit == that.allowPartialCommit
        && Double.compare(that.targetQuota, targetQuota) == 0
        && maxExecuteRetryCount == that.maxExecuteRetryCount
        && maxCommitRetryCount == that.maxCommitRetryCount
        && targetSize == that.targetSize
        && maxTaskSize == that.maxTaskSize
        && maxFileCount == that.maxFileCount
        && openFileCost == that.openFileCost
        && fragmentRatio == that.fragmentRatio
        && Double.compare(minTargetSizeRatio, that.minTargetSizeRatio) == 0
        && minorLeastFileCount == that.minorLeastFileCount
        && minorLeastInterval == that.minorLeastInterval
        && Double.compare(that.majorDuplicateRatio, majorDuplicateRatio) == 0
        && fullTriggerInterval == that.fullTriggerInterval
        && fullRewriteAllFiles == that.fullRewriteAllFiles
        && Objects.equal(filter, that.filter)
        && baseHashBucket == that.baseHashBucket
        && baseRefreshInterval == that.baseRefreshInterval
        && hiveRefreshInterval == that.hiveRefreshInterval
        && Objects.equal(optimizerGroup, that.optimizerGroup)
        && Objects.equal(disabledTimeWindow, that.disabledTimeWindow)
        && Objects.equal(minPlanInterval, that.minPlanInterval)
        && Objects.equal(evaluationMseTolerance, that.evaluationMseTolerance)
        && Objects.equal(evaluationFallbackInterval, that.evaluationFallbackInterval)
        && Objects.equal(refreshTableAdaptiveMaxIntervalMs, that.refreshTableAdaptiveMaxIntervalMs)
        && Objects.equal(
            refreshTableAdaptiveIncreaseStepMs, that.refreshTableAdaptiveIncreaseStepMs)
        && useRoaringBitmapInPlanning == that.useRoaringBitmapInPlanning;
  }

  @Override
  public int hashCode() {
    return Objects.hashCode(
        enabled,
        tableSummaryEnabled,
        allowPartialCommit,
        targetQuota,
        optimizerGroup,
        disabledTimeWindow,
        maxExecuteRetryCount,
        maxCommitRetryCount,
        targetSize,
        maxTaskSize,
        maxFileCount,
        openFileCost,
        fragmentRatio,
        minTargetSizeRatio,
        minorLeastFileCount,
        minorLeastInterval,
        majorDuplicateRatio,
        fullTriggerInterval,
        fullRewriteAllFiles,
        filter,
        baseHashBucket,
        baseRefreshInterval,
        hiveRefreshInterval,
        minPlanInterval,
        evaluationMseTolerance,
        evaluationFallbackInterval,
        refreshTableAdaptiveMaxIntervalMs,
        refreshTableAdaptiveIncreaseStepMs,
        useRoaringBitmapInPlanning);
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("enabled", enabled)
        .add("tableSummaryEnabled", tableSummaryEnabled)
        .add("commitOnPartialSuccess", allowPartialCommit)
        .add("targetQuota", targetQuota)
        .add("optimizerGroup", optimizerGroup)
        .add("disabledTimeWindow", disabledTimeWindow)
        .add("maxExecuteRetryCount", maxExecuteRetryCount)
        .add("maxCommitRetryCount", maxCommitRetryCount)
        .add("targetSize", targetSize)
        .add("maxTaskSize", maxTaskSize)
        .add("maxFileCount", maxFileCount)
        .add("openFileCost", openFileCost)
        .add("fragmentRatio", fragmentRatio)
        .add("minorLeastFileCount", minorLeastFileCount)
        .add("minorLeastInterval", minorLeastInterval)
        .add("majorDuplicateRatio", majorDuplicateRatio)
        .add("fullTriggerInterval", fullTriggerInterval)
        .add("fullRewriteAllFiles", fullRewriteAllFiles)
        .add("filter", filter)
        .add("baseHashBucket", baseHashBucket)
        .add("baseRefreshInterval", baseRefreshInterval)
        .add("hiveRefreshInterval", hiveRefreshInterval)
        .add("evaluationMseTolerance", evaluationMseTolerance)
        .add("evaluationFallbackInterval", evaluationFallbackInterval)
        .add("refreshTableAdaptiveMaxIntervalMs", refreshTableAdaptiveMaxIntervalMs)
        .add("refreshTableAdaptiveIncreaseStepMs", refreshTableAdaptiveIncreaseStepMs)
        .add("useRoaringBitmapInPlanning", useRoaringBitmapInPlanning)
        .toString();
  }
}
