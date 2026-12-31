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

package org.apache.amoro.table;

import java.util.Objects;

/** Live data file statistics for one snapshot, plus the independently refreshed snapshot count. */
public final class TableSnapshotSummary {
  private final String snapshotKey;
  private final int fileCount;
  private final long fileSize;
  private final long recordCount;
  private final long snapshotCount;

  public TableSnapshotSummary(
      String snapshotKey, int fileCount, long fileSize, long recordCount, long snapshotCount) {
    this.snapshotKey = Objects.requireNonNull(snapshotKey);
    this.fileCount = fileCount;
    this.fileSize = fileSize;
    this.recordCount = recordCount;
    this.snapshotCount = snapshotCount;
  }

  /** Format-specific identity of the snapshot's data, scoped to one table runtime. */
  public String getSnapshotKey() {
    return snapshotKey;
  }

  public int getFileCount() {
    return fileCount;
  }

  public long getFileSize() {
    return fileSize;
  }

  public long getRecordCount() {
    return recordCount;
  }

  public long getSnapshotCount() {
    return snapshotCount;
  }

  public TableSnapshotSummary withSnapshotCount(long count) {
    return count == snapshotCount
        ? this
        : new TableSnapshotSummary(snapshotKey, fileCount, fileSize, recordCount, count);
  }
}
