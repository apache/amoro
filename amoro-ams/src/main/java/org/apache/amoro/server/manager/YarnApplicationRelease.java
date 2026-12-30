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

package org.apache.amoro.server.manager;

import org.apache.amoro.shade.guava32.com.google.common.base.Preconditions;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Confirms release of one dedicated application against the ResourceManager's report. */
final class YarnApplicationRelease {
  private static final Pattern YARN_REPORT_FIELD =
      Pattern.compile("(Application-Id|Application-Name|State|Diagnostics)\\s*:\\s*(.*)");
  private static final int YARN_REPORT_HEADER_BYTES = 64 * 1024;

  private final List<String> exports;
  private final String applicationId;
  private final String expectedName;
  private long deadlineNanos;

  YarnApplicationRelease(
      List<String> exports,
      String applicationId,
      @Nullable String expectedName,
      long timeoutSeconds) {
    Preconditions.checkArgument(
        applicationId != null && applicationId.matches("application_[0-9]+_[0-9]+"),
        "Missing or invalid YARN application ID");
    this.exports = exports;
    this.applicationId = applicationId;
    this.expectedName = expectedName;
    this.deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
  }

  long deadlineNanos() {
    return deadlineNanos;
  }

  void excludeDriverShutdownTime(long startNanos) {
    deadlineNanos += System.nanoTime() - startNanos;
  }

  private ProcessBuilder command(String action) {
    return ExecUtil.shellCommand(
        exports,
        "YARN_BIN_HOME=${HADOOP_YARN_HOME:-${HADOOP_HOME:-}} && "
            + "exec \"${YARN_BIN_HOME:+$YARN_BIN_HOME/bin/}yarn\" \"$@\"",
        "application",
        action,
        applicationId);
  }

  void killAndAwaitTermination() throws IOException, InterruptedException {
    try {
      ExecUtil.exec(command("-kill"), deadlineNanos, "Kill YARN application " + applicationId);
    } catch (IOException | IllegalStateException failure) {
      // The driver may have terminated the application since the initial status check.
      try {
        if (isTerminal()) {
          return;
        }
      } catch (IOException | IllegalStateException statusFailure) {
        failure.addSuppressed(statusFailure);
      }
      throw failure;
    }
    awaitTermination();
  }

  void awaitTermination() throws IOException, InterruptedException {
    while (deadlineNanos - System.nanoTime() > 0) {
      if (isTerminal()) {
        return;
      }
      TimeUnit.NANOSECONDS.sleep(
          Math.min(TimeUnit.SECONDS.toNanos(1), deadlineNanos - System.nanoTime()));
    }
    throw new IllegalStateException("Timed out waiting for YARN application " + applicationId);
  }

  boolean isTerminal() throws IOException, InterruptedException {
    Path report = Files.createTempFile("amoro-yarn-application-", ".report");
    String header;
    try {
      ExecUtil.exec(
          command("-status").redirectOutput(report.toFile()),
          deadlineNanos,
          "Read YARN application " + applicationId);
      try (InputStream stdout = Files.newInputStream(report)) {
        header = new String(stdout.readNBytes(YARN_REPORT_HEADER_BYTES), StandardCharsets.UTF_8);
      }
    } finally {
      Files.deleteIfExists(report);
    }
    Map<String, String> fields = new HashMap<>();
    // Bound the read even for large diagnostics, and do not trust a partial last line.
    for (String line : header.substring(0, header.lastIndexOf('\n') + 1).split("\n")) {
      Matcher field = YARN_REPORT_FIELD.matcher(line.trim());
      if (!field.matches()) {
        continue;
      }
      if ("Diagnostics".equals(field.group(1))) {
        // Multiline diagnostics are free text and may look like the report fields.
        break;
      }
      Preconditions.checkState(
          fields.putIfAbsent(field.group(1), field.group(2)) == null,
          "Ambiguous YARN report for %s",
          applicationId);
    }
    Preconditions.checkState(
        deadlineNanos - System.nanoTime() > 0,
        "Reading YARN report for %s timed out",
        applicationId);
    if (!applicationId.equals(fields.get("Application-Id"))
        || (expectedName != null && !expectedName.equals(fields.get("Application-Name")))) {
      throw new IllegalStateException(
          "YARN report does not identify the optimizer application " + applicationId);
    }
    String state = fields.get("State");
    if (state == null) {
      throw new IllegalStateException("Missing YARN state for " + applicationId);
    }
    try {
      switch (YarnApplicationState.valueOf(state)) {
        case FINISHED:
        case FAILED:
        case KILLED:
          return true;
        default:
          return false;
      }
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("Invalid YARN state for " + applicationId);
    }
  }
}
