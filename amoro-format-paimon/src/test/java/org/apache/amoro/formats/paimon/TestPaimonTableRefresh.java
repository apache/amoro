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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.TableFormat;
import org.apache.amoro.table.TableIdentifier;
import org.apache.amoro.table.TableSnapshotSummary;
import org.apache.amoro.table.TableSummaryProvider;
import org.apache.amoro.table.descriptor.TableSummary;
import org.apache.amoro.utils.CommonUtil;
import org.apache.hadoop.conf.Configuration;
import org.apache.paimon.Snapshot;
import org.apache.paimon.catalog.CachingCatalog;
import org.apache.paimon.catalog.Catalog;
import org.apache.paimon.catalog.Identifier;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.options.Options;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.schema.SchemaChange;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.sink.BatchTableCommit;
import org.apache.paimon.table.sink.BatchTableWrite;
import org.apache.paimon.table.sink.BatchWriteBuilder;
import org.apache.paimon.types.DataTypes;
import org.apache.paimon.utils.SnapshotManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ServiceLoader;

class TestPaimonTableRefresh {
  @TempDir Path warehouse;

  @Test
  void summaryUsesCurrentTableOptionsEvenWhenTheCatalogCachesTables() throws Exception {
    TableSummaryProvider provider =
        ServiceLoader.load(TableSummaryProvider.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(p -> p.format() == TableFormat.PAIMON)
            .findFirst()
            .orElseThrow();
    try (Catalog original =
            PaimonCatalogFactory.paimonCatalog(
                Collections.singletonMap("warehouse", warehouse.toString()), new Configuration());
        Catalog cached = Mockito.spy(new CachingCatalog(original, new Options()))) {
      original.createDatabase("db", false);
      Identifier id = Identifier.create("db", "tbl");
      original.createTable(
          id,
          Schema.newBuilder()
              .column("id", DataTypes.INT())
              .option("write-only", "false")
              .option("amoro.expire-snapshots.enabled", "false")
              .build(),
          false);
      PaimonCatalog catalog = new PaimonCatalog(cached, "catalog");
      AmoroTable<?> table = catalog.loadFreshTable("db", "tbl");
      String enabled = TableSummaryProvider.TABLE_SUMMARY_ENABLED;
      assertNull(table.properties().get(enabled));
      TableSnapshotSummary empty = provider.collect(table, null).orElseThrow();
      assertEquals(0, empty.getFileCount());
      assertEquals(0, empty.getFileSize());
      assertEquals(0, empty.getRecordCount());
      assertEquals(0, empty.getSnapshotCount());

      Mockito.verify(cached).getTable(id);
      original.alterTable(id, SchemaChange.setOption(enabled, "false"), false);
      assertNull(catalog.loadTable("db", "tbl").properties().get(enabled));
      Mockito.clearInvocations(cached);
      assertTrue(provider.collect(catalog.loadFreshTable("db", "tbl"), empty).isEmpty());
      Mockito.verify(cached).getTable(id);

      original.alterTable(id, SchemaChange.removeOption(enabled), false);
      assertEquals("false", catalog.loadTable("db", "tbl").properties().get(enabled));
      Mockito.clearInvocations(cached);
      assertTrue(provider.collect(catalog.loadFreshTable("db", "tbl"), empty).isPresent());
      Mockito.verify(cached).getTable(id);
    }
  }

  @Test
  void summaryTracksReplacedFilesAndRefreshesRetentionWithoutReadingManifests() throws Exception {
    try (Catalog catalog =
        PaimonCatalogFactory.paimonCatalog(
            Collections.singletonMap("warehouse", warehouse.toString()), new Configuration())) {
      catalog.createDatabase("db", false);
      Identifier id = Identifier.create("db", "tbl");
      catalog.createTable(
          id,
          Schema.newBuilder()
              .column("id", DataTypes.INT())
              .option("write-only", "true")
              .option("snapshot.num-retained.min", "1")
              .option("snapshot.num-retained.max", "1")
              .build(),
          false);
      FileStoreTable nativeTable = (FileStoreTable) catalog.getTable(id);
      AmoroTable<?> table = new PaimonCatalog(catalog, "catalog").loadTable("db", "tbl");
      TableSummaryProvider provider = new PaimonTableSummaryProvider();
      write(nativeTable.newBatchWriteBuilder(), 1);
      write(nativeTable.newBatchWriteBuilder(), 2);
      long previousId = nativeTable.snapshotManager().latestSnapshot().id();
      TableSnapshotSummary before = provider.collect(table, null).orElseThrow();
      assertEquals(2, before.getFileCount());
      assertEquals(2, before.getRecordCount());

      write(nativeTable.newBatchWriteBuilder().withOverwrite(), 3);
      TableSnapshotSummary after = provider.collect(table, before).orElseThrow();
      assertNotEquals(before.getSnapshotKey(), after.getSnapshotKey());
      assertEquals(1, after.getFileCount());
      assertEquals(1, after.getRecordCount());
      assertEquals(3, after.getSnapshotCount());
      assertEquals(
          nativeTable.store().newScan().plan().files().get(0).file().fileSize(),
          after.getFileSize());
      TableSummary detail = new PaimonTableDescriptor().getTableDetail(table).getTableSummary();
      assertEquals(after.getFileCount(), detail.getFile());
      assertEquals(CommonUtil.byteToXB(after.getFileSize()), detail.getSize());
      assertEquals(after.getRecordCount(), detail.getRecords());

      nativeTable
          .newExpireSnapshots()
          .config(nativeTable.store().options().expireConfig())
          .expire();
      FileStoreTable cached =
          Mockito.mock(FileStoreTable.class, AdditionalAnswers.delegatesTo(nativeTable));
      PaimonTable detached = new PaimonTable(table.id(), cached);
      TableSnapshotSummary retained = provider.collect(detached, after).orElseThrow();
      assertEquals(after.getSnapshotKey(), retained.getSnapshotKey());
      assertEquals(1, retained.getSnapshotCount());
      assertEquals(after.getFileSize(), retained.getFileSize());
      Mockito.verify(cached, Mockito.never()).store();

      // Simulate a rollback that reuses an id with different manifests and no record count.
      SnapshotManager snapshots = Mockito.spy(nativeTable.snapshotManager());
      Snapshot legacy = Mockito.spy(snapshots.latestSnapshot());
      Mockito.doReturn(previousId).when(legacy).id();
      Mockito.doReturn(null).when(legacy).totalRecordCount();
      Mockito.doReturn(legacy).when(snapshots).latestSnapshot();
      Mockito.doReturn(snapshots).when(cached).snapshotManager();
      TableSnapshotSummary replaced = provider.collect(detached, before).orElseThrow();
      assertNotEquals(before.getSnapshotKey(), replaced.getSnapshotKey());
      assertEquals(1, replaced.getRecordCount());
    }
  }

  @Test
  void summaryRejectsIncompleteSnapshotListingsAndRetries() throws Exception {
    try (Catalog catalog =
        PaimonCatalogFactory.paimonCatalog(
            Collections.singletonMap("warehouse", warehouse.toString()), new Configuration())) {
      catalog.createDatabase("db", false);
      Identifier id = Identifier.create("db", "tbl");
      catalog.createTable(id, Schema.newBuilder().column("id", DataTypes.INT()).build(), false);
      FileStoreTable nativeTable = (FileStoreTable) catalog.getTable(id);
      write(nativeTable.newBatchWriteBuilder(), 1);
      FileStoreTable table =
          Mockito.mock(FileStoreTable.class, AdditionalAnswers.delegatesTo(nativeTable));
      SnapshotManager snapshots = Mockito.spy(nativeTable.snapshotManager());
      Mockito.doReturn(snapshots).when(table).snapshotManager();
      PaimonTable current = new PaimonTable(TableIdentifier.of("catalog", "db", "tbl"), table);
      TableSummaryProvider provider = new PaimonTableSummaryProvider();
      TableSnapshotSummary previous = provider.collect(current, null).orElseThrow();

      // A listing can silently return no entries, even when the latest hint is readable.
      Mockito.doReturn(0L).when(snapshots).snapshotCount();
      assertThrows(IllegalStateException.class, () -> provider.collect(current, previous));
      Mockito.doReturn(null).when(snapshots).latestSnapshot();
      assertThrows(IllegalStateException.class, () -> provider.collect(current, previous));
      Mockito.doCallRealMethod().when(snapshots).snapshotCount();
      assertThrows(IllegalStateException.class, () -> provider.collect(current, null));

      Mockito.doCallRealMethod().when(snapshots).latestSnapshot();
      assertSame(previous, provider.collect(current, previous).orElseThrow());

      // The same catalog name can also point to a genuinely new table with no commits.
      catalog.dropTable(id, false);
      catalog.createTable(id, Schema.newBuilder().column("id", DataTypes.INT()).build(), false);
      PaimonTable recreated = new PaimonCatalog(catalog, "catalog").loadFreshTable("db", "tbl");
      TableSnapshotSummary empty = provider.collect(recreated, previous).orElseThrow();
      assertEquals(0, empty.getSnapshotCount());
      assertEquals(0, empty.getFileCount());
    }
  }

  private static void write(BatchWriteBuilder builder, int value) throws Exception {
    try (BatchTableWrite write = builder.newWrite();
        BatchTableCommit commit = builder.newCommit()) {
      write.write(GenericRow.of(value));
      commit.commit(write.prepareCommit());
    }
  }

  @Test
  void refreshUsesExistingLoadTableOverride() throws Exception {
    Catalog delegate = Mockito.mock(Catalog.class);
    Mockito.when(delegate.getTable(Identifier.create("db", "tbl")))
        .thenReturn(Mockito.mock(Table.class));
    List<AmoroTable<?>> loads = new ArrayList<>();
    PaimonCatalog catalog =
        new PaimonCatalog(delegate, "catalog") {
          @Override
          public AmoroTable<?> loadTable(String database, String table) {
            AmoroTable<?> loaded = super.loadTable(database, table);
            loads.add(loaded);
            return loaded;
          }
        };

    PaimonTable first = (PaimonTable) catalog.loadTable("db", "tbl");
    PaimonTable refreshed = first.refresh();
    assertEquals(List.of(first, refreshed), loads);
  }

  @Test
  void refreshInvalidatesCachedTableWithoutClosingCatalog() throws Exception {
    try (Catalog original =
            PaimonCatalogFactory.paimonCatalog(
                Collections.singletonMap("warehouse", warehouse.toString()), new Configuration());
        Catalog cached = new CachingCatalog(original, new Options())) {
      original.createDatabase("db", false);
      Identifier id = Identifier.create("db", "tbl");
      original.createTable(id, Schema.newBuilder().column("id", DataTypes.INT()).build(), false);
      PaimonCatalog catalog = new PaimonCatalog(cached, "catalog");
      PaimonTable before = (PaimonTable) catalog.loadTable("db", "tbl");
      original.alterTable(
          id, SchemaChange.setOption("amoro.expire-snapshots.enabled", "true"), false);
      assertNull(before.properties().get("amoro.expire-snapshots.enabled"));
      assertSame(before.originalTable(), catalog.loadTable("db", "tbl").originalTable());
      PaimonTable fresh = before.refresh();
      assertEquals("true", fresh.properties().get("amoro.expire-snapshots.enabled"));
      original.alterTable(id, SchemaChange.setOption("snapshot.num-retained.min", "2"), false);
      assertEquals("2", fresh.refresh().properties().get("snapshot.num-retained.min"));
      assertTrue(catalog.tableExists("db", "tbl"));
      assertThrows(
          IllegalStateException.class,
          () -> new PaimonTable(before.id(), before.originalTable()).refresh());
    }
  }
}
