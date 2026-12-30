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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.hadoop.conf.Configuration;
import org.apache.paimon.FileStore;
import org.apache.paimon.Snapshot;
import org.apache.paimon.catalog.Catalog;
import org.apache.paimon.catalog.Identifier;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.manifest.ManifestFileMeta;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.table.sink.BatchTableCommit;
import org.apache.paimon.table.sink.BatchTableWrite;
import org.apache.paimon.table.sink.BatchWriteBuilder;
import org.apache.paimon.types.DataTypes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

class TestPaimonFileStatistics {
  private static final Identifier ID = Identifier.create("db", "tbl");

  @TempDir Path warehouse;

  @ParameterizedTest
  @ValueSource(strings = {"base-list", "delta-list", "manifest"})
  void rejectsTruncatedMetadataAndRecoversAfterRepair(String target) throws Exception {
    // Use a separate reader so discovering the file to truncate cannot warm its manifest cache.
    try (Catalog writer = catalog(false);
        Catalog reader = catalog(true)) {
      FileStore<?> source = overwriteTable(writer).store();
      Snapshot snapshot = source.snapshotManager().latestSnapshot();
      String fileName;
      switch (target) {
        case "base-list":
          fileName = snapshot.baseManifestList();
          break;
        case "delta-list":
          fileName = snapshot.deltaManifestList();
          break;
        default:
          fileName =
              source.manifestListFactory().create().readDeltaManifests(snapshot).get(0).fileName();
      }
      FileStoreTable table = (FileStoreTable) reader.getTable(ID);
      Path file = warehouse.resolve("db.db/tbl/manifest").resolve(fileName);
      byte[] original = Files.readAllBytes(file);
      try {
        // A missing byte in the final Avro sync marker can look like normal EOF.
        Files.write(file, Arrays.copyOf(original, original.length - 1));
        IllegalStateException error =
            assertThrows(
                IllegalStateException.class,
                () -> PaimonFileStatistics.readDataFiles(table, snapshot));
        assertTrue(error.getMessage().contains(fileName));
      } finally {
        Files.write(file, original);
      }
      PaimonFileStatistics recovered = PaimonFileStatistics.readDataFiles(table, snapshot);
      assertTrue(table.store().manifestFileFactory().isCacheEnabled());
      assertEquals(1, recovered.fileCount);
      assertEquals(1, recovered.recordCount);
      assertEquals(source.newScan().plan().files().get(0).file().fileSize(), recovered.fileSize);
    }
  }

  @Test
  void checksBothEntryKindsEvenWhenTheNumberOfEntriesMatches() throws Exception {
    try (Catalog catalog = catalog(false)) {
      FileStoreTable table = overwriteTable(catalog);
      Snapshot snapshot = table.snapshotManager().latestSnapshot();
      List<ManifestFileMeta> delta =
          table.store().manifestListFactory().create().readDeltaManifests(snapshot);
      assertEquals(1, delta.size());
      ManifestFileMeta meta = Mockito.spy(delta.get(0));
      assertEquals(1, meta.numAddedFiles());
      assertEquals(1, meta.numDeletedFiles());
      // A delta can have zero net rows while the whole snapshot has one row.
      PaimonFileStatistics changes = PaimonFileStatistics.read(table, delta);
      assertEquals(0, changes.fileCount);
      assertEquals(0, changes.recordCount);
      assertEquals(1L, snapshot.totalRecordCount());
      Mockito.doReturn(2L).when(meta).numAddedFiles();
      Mockito.doReturn(0L).when(meta).numDeletedFiles();
      assertThrows(
          IllegalStateException.class, () -> PaimonFileStatistics.read(table, List.of(meta)));
    }
  }

  @Test
  void checksTheSnapshotTotalOnlyWhenPresent() throws Exception {
    try (Catalog catalog = catalog(false)) {
      FileStoreTable table = overwriteTable(catalog);
      Snapshot snapshot = Mockito.spy(table.snapshotManager().latestSnapshot());
      Mockito.doReturn(0L).when(snapshot).totalRecordCount();
      assertThrows(
          IllegalStateException.class, () -> PaimonFileStatistics.readDataFiles(table, snapshot));

      Mockito.doReturn(null).when(snapshot).totalRecordCount();
      Mockito.doReturn(null).when(snapshot).baseManifestListSize();
      Mockito.doReturn(null).when(snapshot).deltaManifestListSize();
      assertEquals(1, PaimonFileStatistics.readDataFiles(table, snapshot).recordCount);
    }
  }

  private Catalog catalog(boolean cache) {
    return PaimonCatalogFactory.paimonCatalog(
        Map.of("warehouse", warehouse.toString(), "cache-enabled", Boolean.toString(cache)),
        new Configuration());
  }

  private static FileStoreTable overwriteTable(Catalog catalog) throws Exception {
    catalog.createDatabase("db", false);
    catalog.createTable(
        ID,
        Schema.newBuilder().column("id", DataTypes.INT()).option("write-only", "true").build(),
        false);
    FileStoreTable table = (FileStoreTable) catalog.getTable(ID);
    write(table.newBatchWriteBuilder(), 1);
    write(table.newBatchWriteBuilder().withOverwrite(), 2);
    return table;
  }

  private static void write(BatchWriteBuilder builder, int value) throws Exception {
    try (BatchTableWrite write = builder.newWrite();
        BatchTableCommit commit = builder.newCommit()) {
      write.write(GenericRow.of(value));
      commit.commit(write.prepareCommit());
    }
  }
}
