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

package org.apache.amoro.formats.paimon;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.TableFormat;
import org.apache.amoro.table.TableSnapshotSummary;
import org.apache.amoro.table.TableSummaryProvider;
import org.apache.paimon.Snapshot;
import org.apache.paimon.fs.local.LocalFileIO;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.utils.SnapshotManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Collects live data file statistics for the current Paimon snapshot. */
public class PaimonTableSummaryProvider implements TableSummaryProvider {

  @Override
  public TableFormat format() {
    return TableFormat.PAIMON;
  }

  @Override
  public Optional<TableSnapshotSummary> collect(
      AmoroTable<?> table, TableSnapshotSummary previous) {
    if (!(table instanceof PaimonTable)) {
      return Optional.empty();
    }
    PaimonTable current = (PaimonTable) table;
    return current.doAs(
        () -> {
          if (!(current.originalTable() instanceof FileStoreTable)
              || !Boolean.parseBoolean(
                  current.properties().getOrDefault(TABLE_SUMMARY_ENABLED, "true"))) {
            return Optional.empty();
          }
          return Optional.of(collect((FileStoreTable) current.originalTable(), previous));
        });
  }

  private static TableSnapshotSummary collect(FileStoreTable table, TableSnapshotSummary previous)
      throws IOException {
    SnapshotManager snapshots = table.snapshotManager();
    Snapshot snapshot = snapshots.latestSnapshot();
    // Expiration can remove older snapshots without changing the latest one.
    long snapshotCount = snapshots.snapshotCount();
    if (snapshot == null) {
      if (snapshotCount != 0
          || (previous != null
              && previous.getSnapshotCount() > 0
              && table.fileIO().exists(snapshots.snapshotDirectory()))) {
        throw new IllegalStateException("Missing latest snapshot for " + table.location());
      }
      checkSnapshotDirectory(table, snapshots);
      return new TableSnapshotSummary("", 0, 0, 0, 0);
    }
    if (snapshotCount <= 0) {
      throw new IllegalStateException("Empty snapshot listing for snapshot " + snapshot.id());
    }

    // The path includes the table, branch and id. A rollback can reuse the id with new manifests.
    String key =
        snapshots.snapshotPath(snapshot.id())
            + ":"
            + snapshot.baseManifestList()
            + ":"
            + snapshot.deltaManifestList();
    if (previous != null && key.equals(previous.getSnapshotKey())) {
      return previous.withSnapshotCount(snapshotCount);
    }

    PaimonFileStatistics files = PaimonFileStatistics.readDataFiles(table, snapshot);
    return new TableSnapshotSummary(
        key, files.fileCount, files.fileSize, files.recordCount, snapshotCount);
  }

  // LocalFileIO returns an empty listing for a directory it cannot open, even on startup.
  private static void checkSnapshotDirectory(FileStoreTable table, SnapshotManager snapshots) {
    if (table.fileIO() instanceof LocalFileIO) {
      Path directory =
          ((LocalFileIO) table.fileIO()).toFile(snapshots.snapshotDirectory()).toPath();
      if (!Files.notExists(directory)
          && (!Files.isReadable(directory) || !Files.isExecutable(directory))) {
        throw new IllegalStateException("Cannot list snapshot directory " + directory);
      }
    }
  }
}
