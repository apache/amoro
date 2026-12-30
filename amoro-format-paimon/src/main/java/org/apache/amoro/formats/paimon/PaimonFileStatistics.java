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

import org.apache.paimon.Snapshot;
import org.apache.paimon.manifest.FileKind;
import org.apache.paimon.manifest.ManifestEntry;
import org.apache.paimon.manifest.ManifestFile;
import org.apache.paimon.manifest.ManifestFileMeta;
import org.apache.paimon.manifest.ManifestList;
import org.apache.paimon.table.FileStoreTable;

import java.util.List;

/** Net counts and bytes for the files referenced by a set of Paimon manifests. */
final class PaimonFileStatistics {
  final int fileCount;
  final long fileSize;
  final long recordCount;

  private PaimonFileStatistics(int fileCount, long fileSize, long recordCount) {
    this.fileCount = fileCount;
    this.fileSize = fileSize;
    this.recordCount = recordCount;
  }

  static PaimonFileStatistics readDataFiles(FileStoreTable table, Snapshot snapshot) {
    ManifestList lists = table.store().manifestListFactory().create();
    // Avro can treat a truncated block as EOF. Check only the two lists before caching their
    // contents. Individual manifests carry their own entry counts, so they need no extra stat.
    checkListSize(lists, snapshot.baseManifestList(), snapshot.baseManifestListSize());
    checkListSize(lists, snapshot.deltaManifestList(), snapshot.deltaManifestListSize());
    PaimonFileStatistics files = read(table, lists.readDataManifests(snapshot));
    Long expected = snapshot.totalRecordCount();
    if (files.fileCount < 0 || files.fileSize < 0 || files.recordCount < 0) {
      throw new IllegalStateException("Negative file statistics for snapshot " + snapshot.id());
    }
    if (expected != null && expected != files.recordCount) {
      throw new IllegalStateException("Inconsistent record count for snapshot " + snapshot.id());
    }
    return files;
  }

  private static void checkListSize(ManifestList reader, String name, Long expected) {
    if (expected != null && reader.fileSize(name) != expected) {
      throw new IllegalStateException("Unexpected length of manifest list " + name);
    }
  }

  static PaimonFileStatistics read(FileStoreTable table, List<ManifestFileMeta> manifests) {
    ManifestFile.Factory factory = table.store().manifestFileFactory();
    ManifestFile reader = factory.create();
    long count = 0;
    long bytes = 0;
    long records = 0;
    for (ManifestFileMeta manifest : manifests) {
      List<ManifestEntry> entries = reader.read(manifest.fileName(), manifest.fileSize());
      if (factory.isCacheEnabled()
          && entries.size() != manifest.numAddedFiles() + manifest.numDeletedFiles()) {
        // A short read can remain in the catalog cache after repair. Retry only this manifest
        // without changing the cache shared with other table operations.
        FileStoreTable copy = table.copy(table.schema());
        copy.setManifestCache(null);
        ManifestFile uncached = copy.store().manifestFileFactory().create();
        entries = uncached.read(manifest.fileName(), manifest.fileSize());
      }
      long added = 0;
      long deleted = 0;
      for (ManifestEntry entry : entries) {
        boolean add = entry.kind() == FileKind.ADD;
        if (add) {
          added++;
        } else {
          deleted++;
        }
        int sign = add ? 1 : -1;
        bytes += sign * entry.file().fileSize();
        records += sign * entry.file().rowCount();
      }
      if (added != manifest.numAddedFiles() || deleted != manifest.numDeletedFiles()) {
        throw new IllegalStateException(
            "Inconsistent entry counts in manifest " + manifest.fileName());
      }
      count += added - deleted;
    }
    return new PaimonFileStatistics(Math.toIntExact(count), bytes, records);
  }
}
