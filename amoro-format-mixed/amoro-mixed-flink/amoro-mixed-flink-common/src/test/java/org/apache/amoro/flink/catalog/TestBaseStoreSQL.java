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

package org.apache.amoro.flink.catalog;

import static org.apache.flink.table.api.config.TableConfigOptions.TABLE_DYNAMIC_TABLE_OPTIONS_ENABLED;
import static org.apache.iceberg.flink.FlinkCatalogFactory.ICEBERG_CATALOG_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.amoro.TableFormat;
import org.apache.amoro.data.ChangeAction;
import org.apache.amoro.flink.InternalCatalogBuilder;
import org.apache.amoro.flink.catalog.factories.CatalogFactoryOptions;
import org.apache.amoro.flink.table.descriptors.MixedFormatValidator;
import org.apache.amoro.io.MixedDataTestHelpers;
import org.apache.amoro.mixed.MixedFormatCatalog;
import org.apache.amoro.table.KeyedTable;
import org.apache.amoro.table.MixedTable;
import org.apache.amoro.table.TableIdentifier;
import org.apache.flink.configuration.CoreOptions;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.catalog.CatalogBaseTable;
import org.apache.flink.table.catalog.CatalogPartitionSpec;
import org.apache.flink.table.catalog.CatalogTable;
import org.apache.flink.table.catalog.ObjectPath;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.data.Record;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Timeout(120)
class TestBaseStoreSQL {

  private static final String BASE_CATALOG = "base_catalog";

  private static FlinkCatalogContext flinkCatalogContext = new FlinkCatalogContext();
  private static FlinkUnifiedCatalog realCatalog;
  private static TableEnvironment env;

  private String tableName;
  private String aliasSql;
  private MixedFormatCatalog mixedCatalog;
  private MixedTable mixedTable;
  private KeyedTable keyedTable;

  @BeforeAll
  static void setupCatalogAndEnvironment() throws Exception {
    flinkCatalogContext.initial();
    realCatalog = FlinkCatalogContext.initFlinkCatalog(TableFormat.MIXED_ICEBERG);
    env = TableEnvironment.create(EnvironmentSettings.newInstance().inBatchMode().build());
    env.registerCatalog(BASE_CATALOG, realCatalog);
    env.getConfig().getConfiguration().set(TABLE_DYNAMIC_TABLE_OPTIONS_ENABLED, true);
    env.getConfig().getConfiguration().set(CoreOptions.DEFAULT_PARALLELISM, 1);
  }

  @AfterAll
  static void tearDownCatalogAndEnvironment() throws Exception {
    if (realCatalog != null) {
      realCatalog.close();
    }
    flinkCatalogContext.close();
  }

  @BeforeEach
  void createBaseStoreTable(TestInfo testInfo) throws Exception {
    tableName = "base_store_sql_" + java.util.UUID.randomUUID().toString().replace("-", "");
    aliasSql = BASE_CATALOG + ".`default`.`" + tableName + ".base`";
    env.executeSql("DROP TABLE IF EXISTS " + BASE_CATALOG + ".`default`." + tableName);
    String options =
        String.format(
            "'%s' = '%s', '%s' = '%s'",
            MixedFormatValidator.TABLE_FORMAT.key(),
            TableFormat.MIXED_ICEBERG.name(),
            MixedFormatValidator.MIXED_FORMAT_READ_MODE,
            MixedFormatValidator.MIXED_FORMAT_READ_FILE);
    env.executeSql(
        String.format(
            "CREATE TABLE %s.`default`.%s (id INT NOT NULL, name STRING, PRIMARY KEY (id) NOT ENFORCED) WITH (%s)",
            BASE_CATALOG, tableName, options));

    mixedCatalog =
        InternalCatalogBuilder.builder()
            .amsUri(FlinkCatalogContext.TEST_AMS.getServerUrl() + "/mixed_iceberg")
            .build();
    mixedTable = mixedCatalog.loadTable(TableIdentifier.of("mixed_iceberg", "default", tableName));
    keyedTable = mixedTable.asKeyedTable();
  }

  @AfterEach
  void dropBaseStoreTable() {
    env.executeSql("DROP TABLE IF EXISTS " + BASE_CATALOG + ".`default`." + tableName);
  }

  @Test
  void testBaseAliasReadsPhysicalBaseStoreAndHistory() throws Exception {
    List<Record> baseRecords =
        Arrays.asList(
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 1, "base-one"),
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 2, "base-two"));
    MixedDataTestHelpers.writeAndCommitBaseStore(mixedTable, 1L, baseRecords, false);
    Snapshot firstSnapshot = mixedTable.asKeyedTable().baseTable().currentSnapshot();

    MixedDataTestHelpers.writeAndCommitChangeStore(
        keyedTable, 2L, ChangeAction.DELETE, baseRecords.subList(0, 1), false);
    MixedDataTestHelpers.writeAndCommitChangeStore(
        keyedTable,
        2L,
        ChangeAction.INSERT,
        Arrays.asList(
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 1, "changed-one"),
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 3, "change-three")),
        false);

    List<Row> parentRows =
        collectRows(
            "SELECT * FROM "
                + BASE_CATALOG
                + ".`default`."
                + tableName
                + " /*+ OPTIONS('streaming'='false') */");
    assertUnorderedRows(parentRows, Arrays.asList("1:changed-one", "2:base-two", "3:change-three"));

    List<Row> aliasRows = collectRows("SELECT * FROM " + aliasSql);
    assertUnorderedRows(aliasRows, Arrays.asList("1:base-one", "2:base-two"));

    MixedDataTestHelpers.writeAndCommitBaseStore(
        mixedTable,
        3L,
        Arrays.asList(MixedDataTestHelpers.createRecord(mixedTable.schema(), 4, "base-four")),
        false);

    List<Row> latestRows = collectRows("SELECT * FROM " + aliasSql);
    assertUnorderedRows(latestRows, Arrays.asList("1:base-one", "2:base-two", "4:base-four"));

    String snapshotSql =
        "SELECT * FROM "
            + aliasSql
            + " /*+ OPTIONS('snapshot-id'='"
            + firstSnapshot.snapshotId()
            + "') */";
    List<Row> snapshotRows = collectRows(snapshotSql);
    assertUnorderedRows(snapshotRows, Arrays.asList("1:base-one", "2:base-two"));

    String asOfSql =
        "SELECT * FROM "
            + aliasSql
            + " /*+ OPTIONS('as-of-timestamp'='"
            + firstSnapshot.timestampMillis()
            + "') */";
    List<Row> asOfRows = collectRows(asOfSql);
    assertUnorderedRows(asOfRows, Arrays.asList("1:base-one", "2:base-two"));

    List<Row> projectionRows = collectRows("SELECT name FROM " + aliasSql + " WHERE id = 1");
    assertEquals(1, projectionRows.size());
    assertEquals("base-one", projectionRows.get(0).getField(0));

    assertThrowsContainingAll(
        () ->
            collectRows(
                "SELECT * FROM "
                    + aliasSql
                    + " /*+ OPTIONS('snapshot-id'='9223372036854775807') */"),
        "snapshot");

    assertThrowsContainingAll(
        () -> collectRows("SELECT * FROM " + aliasSql + " /*+ OPTIONS('as-of-timestamp'='0') */"),
        "snapshot");
  }

  @Test
  void testBaseAliasRejectsWritesAndMutations() throws Exception {
    List<Record> baseRecords =
        Arrays.asList(
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 5, "base-five"),
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 6, "base-six"));
    MixedDataTestHelpers.writeAndCommitBaseStore(mixedTable, 1L, baseRecords, false);
    Snapshot snapshot = mixedTable.asKeyedTable().baseTable().currentSnapshot();
    Schema schema = mixedTable.schema();
    List<String> originalRows = sortedRowStrings(collectRows("SELECT * FROM " + aliasSql));

    assertThrowsContainingAll(
        () -> env.executeSql("INSERT INTO " + aliasSql + " VALUES (9, 'blocked')").await(),
        "read-only",
        "base");

    assertThrowsContainingAll(
        () -> env.executeSql("DROP TABLE " + aliasSql).await(), "read-only", "base");

    assertThrowsContainingAll(
        () -> env.executeSql("ALTER TABLE " + aliasSql + " SET ('k'='v')").await(),
        "read-only",
        "base");

    ObjectPath parentPath = new ObjectPath("default", tableName);
    assertThrowsContainingAll(
        () -> realCatalog.renameTable(parentPath, tableName + ".base", false), "read-only", "base");

    keyedTable.baseTable().refresh();

    assertTrue(
        realCatalog.tableExists(parentPath),
        "Parent table should still exist after mutation attempts");
    assertEquals(
        snapshot.snapshotId(),
        mixedTable.asKeyedTable().baseTable().currentSnapshot().snapshotId(),
        "Base store snapshot should be unchanged");
    assertTrue(mixedTable.schema().sameSchema(schema), "Schema should be unchanged");
    assertUnorderedRows(
        collectRows(
            "SELECT * FROM "
                + BASE_CATALOG
                + ".`default`."
                + tableName
                + " /*+ OPTIONS('streaming'='false') */"),
        originalRows);
  }

  @Test
  void testBaseAliasRejectsStreamingPlannerMode() throws Exception {
    TableEnvironment streamEnv =
        TableEnvironment.create(EnvironmentSettings.newInstance().inStreamingMode().build());
    streamEnv.registerCatalog(BASE_CATALOG, realCatalog);
    streamEnv.getConfig().getConfiguration().set(TABLE_DYNAMIC_TABLE_OPTIONS_ENABLED, true);
    streamEnv.getConfig().getConfiguration().set(CoreOptions.DEFAULT_PARALLELISM, 1);
    assertThrowsContainingAll(
        () -> streamEnv.explainSql("SELECT * FROM " + aliasSql), "base", "batch");
  }

  @Test
  void testBaseAliasRejectsStreamingOptionInBatch() throws Exception {
    assertThrowsContainingAll(
        () -> env.explainSql("SELECT * FROM " + aliasSql + " /*+ OPTIONS('streaming'='true') */"),
        "base",
        "streaming");
  }

  @Test
  void testBaseAliasLikeCopyReadOnlyAndRejectsInsert() throws Exception {
    List<Record> baseRecords =
        Arrays.asList(
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 7, "base-seven"),
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 8, "base-eight"));
    MixedDataTestHelpers.writeAndCommitBaseStore(mixedTable, 1L, baseRecords, false);

    String tempTablePath = "default_catalog.default_database.base_copy";
    try {
      env.executeSql(
          String.format(
              "CREATE TEMPORARY TABLE %s LIKE %s (INCLUDING ALL)", tempTablePath, aliasSql));
      List<Row> copiedRows = collectRows("SELECT * FROM " + tempTablePath);
      assertUnorderedRows(copiedRows, Arrays.asList("7:base-seven", "8:base-eight"));

      assertThrowsContainingAll(
          () -> env.executeSql("INSERT INTO " + tempTablePath + " VALUES (9, 'blocked')").await(),
          "read-only",
          "base");
    } finally {
      env.executeSql("DROP TEMPORARY TABLE IF EXISTS " + tempTablePath);
    }
  }

  @Test
  void testPartitionedKeyedParentMergesBaseAndChangeAndAliasBaseOnly(TestInfo testInfo)
      throws Exception {
    String partitionedTableName =
        "base_store_sql_partitioned_" + testInfo.getTestMethod().get().getName();
    ObjectPath parentPath = new ObjectPath("default", partitionedTableName);
    ObjectPath aliasPath = new ObjectPath("default", partitionedTableName + ".base");
    String partitionParentSql = BASE_CATALOG + ".`default`.`" + partitionedTableName + "`";
    String partitionAliasSql = BASE_CATALOG + ".`default`.`" + partitionedTableName + ".base`";

    try {
      String options =
          String.format(
              "'%s' = '%s', '%s' = '%s'",
              MixedFormatValidator.TABLE_FORMAT.key(),
              TableFormat.MIXED_ICEBERG.name(),
              MixedFormatValidator.MIXED_FORMAT_READ_MODE,
              MixedFormatValidator.MIXED_FORMAT_READ_FILE);
      env.executeSql(
          String.format(
              "CREATE TABLE %s.`default`.%s (id INT NOT NULL, name STRING, part STRING, "
                  + "PRIMARY KEY (id, part) NOT ENFORCED) PARTITIONED BY (part) WITH (%s)",
              BASE_CATALOG, partitionedTableName, options));

      MixedFormatCatalog partMixedCatalog =
          InternalCatalogBuilder.builder()
              .amsUri(FlinkCatalogContext.TEST_AMS.getServerUrl() + "/mixed_iceberg")
              .build();
      MixedTable partMixedTable =
          partMixedCatalog.loadTable(
              TableIdentifier.of("mixed_iceberg", "default", partitionedTableName));
      KeyedTable partKeyedTable = partMixedTable.asKeyedTable();
      Schema schema = partMixedTable.schema();

      Record baseOnly = MixedDataTestHelpers.createRecord(schema, 11, "base-only", "base-only");
      MixedDataTestHelpers.writeAndCommitBaseStore(
          partMixedTable, 1L, Arrays.asList(baseOnly), false);

      Record changeOnly =
          MixedDataTestHelpers.createRecord(schema, 12, "change-only", "change-only");
      MixedDataTestHelpers.writeAndCommitChangeStore(
          partKeyedTable, 2L, ChangeAction.INSERT, Arrays.asList(changeOnly), false);

      List<Row> parentRows =
          collectRows(
              "SELECT * FROM " + partitionParentSql + " /*+ OPTIONS('streaming'='false') */");
      assertUnorderedRowsWithPart(
          parentRows, Arrays.asList("11:base-only:base-only", "12:change-only:change-only"));

      List<Row> aliasRows = collectRows("SELECT * FROM " + partitionAliasSql);
      assertUnorderedRowsWithPart(aliasRows, Arrays.asList("11:base-only:base-only"));

      List<Row> filteredRows =
          collectRows("SELECT * FROM " + partitionAliasSql + " WHERE part = 'base-only'");
      assertUnorderedRowsWithPart(filteredRows, Arrays.asList("11:base-only:base-only"));

      var basePartitions = realCatalog.listPartitions(aliasPath);
      assertEquals(1, basePartitions.size());
      assertEquals("base-only", basePartitions.get(0).getPartitionSpec().get("part"));

      var partialBasePartitions =
          realCatalog.listPartitions(
              aliasPath, new CatalogPartitionSpec(Collections.singletonMap("part", "base-only")));
      assertEquals(1, partialBasePartitions.size());
      assertEquals("base-only", partialBasePartitions.get(0).getPartitionSpec().get("part"));

      var filteredCatalogPartitions =
          realCatalog.listPartitionsByFilter(aliasPath, new ArrayList<>());
      assertEquals(1, filteredCatalogPartitions.size());
      assertEquals("base-only", filteredCatalogPartitions.get(0).getPartitionSpec().get("part"));

      MixedCatalog legacyCatalog =
          new MixedCatalog(
              "legacy",
              "default",
              InternalCatalogBuilder.builder()
                  .amsUri(FlinkCatalogContext.TEST_AMS.getServerUrl() + "/mixed_iceberg"));
      legacyCatalog.open();
      try {
        assertEquals(basePartitions, legacyCatalog.listPartitions(aliasPath));
        var parentPartitions = legacyCatalog.listPartitions(parentPath);
        assertEquals(2, parentPartitions.size());
        assertTrue(
            parentPartitions.stream()
                .anyMatch(p -> "base-only".equals(p.getPartitionSpec().get("part"))),
            "Parent partitions should contain base-only");
        assertTrue(
            parentPartitions.stream()
                .anyMatch(p -> "change-only".equals(p.getPartitionSpec().get("part"))),
            "Parent partitions should contain change-only");
      } finally {
        legacyCatalog.close();
      }
    } finally {
      env.executeSql("DROP TABLE IF EXISTS " + BASE_CATALOG + ".`default`." + partitionedTableName);
    }
  }

  @Test
  void testUnkeyedMixedIcebergBaseAliasReadsLatestSnapshotAndRejectsSink(TestInfo testInfo)
      throws Exception {
    String unkeyedTableName = "base_store_sql_unkeyed_" + testInfo.getTestMethod().get().getName();
    String unkeyedAliasSql = BASE_CATALOG + ".`default`.`" + unkeyedTableName + ".base`";

    try {
      String options =
          String.format(
              "'%s' = '%s', '%s' = '%s'",
              MixedFormatValidator.TABLE_FORMAT.key(),
              TableFormat.MIXED_ICEBERG.name(),
              MixedFormatValidator.MIXED_FORMAT_READ_MODE,
              MixedFormatValidator.MIXED_FORMAT_READ_FILE);
      env.executeSql(
          String.format(
              "CREATE TABLE %s.`default`.%s (id INT, name STRING) WITH (%s)",
              BASE_CATALOG, unkeyedTableName, options));

      MixedFormatCatalog unkeyedMixedCatalog =
          InternalCatalogBuilder.builder()
              .amsUri(FlinkCatalogContext.TEST_AMS.getServerUrl() + "/mixed_iceberg")
              .build();
      MixedTable unkeyedMixedTable =
          unkeyedMixedCatalog.loadTable(
              TableIdentifier.of("mixed_iceberg", "default", unkeyedTableName));
      List<Record> baseRecords =
          Arrays.asList(
              MixedDataTestHelpers.createRecord(unkeyedMixedTable.schema(), 21, "unkeyed-one"),
              MixedDataTestHelpers.createRecord(unkeyedMixedTable.schema(), 22, "unkeyed-two"));
      MixedDataTestHelpers.writeAndCommitBaseStore(unkeyedMixedTable, 1L, baseRecords, false);
      Snapshot firstSnapshot = unkeyedMixedTable.asUnkeyedTable().currentSnapshot();

      List<Row> latestRows = collectRows("SELECT * FROM " + unkeyedAliasSql);
      assertUnorderedRows(latestRows, Arrays.asList("21:unkeyed-one", "22:unkeyed-two"));

      unkeyedMixedTable
          .asUnkeyedTable()
          .updateSchema()
          .addColumn("note", org.apache.iceberg.types.Types.StringType.get())
          .commit();
      MixedDataTestHelpers.writeAndCommitBaseStore(
          unkeyedMixedTable,
          2L,
          Arrays.asList(
              MixedDataTestHelpers.createRecord(
                  unkeyedMixedTable.schema(), 23, "unkeyed-three", "new")),
          false);
      List<Row> evolvedRows = collectRows("SELECT * FROM " + unkeyedAliasSql);
      assertUnorderedRows(
          evolvedRows, Arrays.asList("21:unkeyed-one", "22:unkeyed-two", "23:unkeyed-three"));
      assertEquals(
          "new",
          evolvedRows.stream()
              .filter(row -> Integer.valueOf(23).equals(row.getField(0)))
              .findFirst()
              .get()
              .getField(2));

      String snapshotSql =
          "SELECT * FROM "
              + unkeyedAliasSql
              + " /*+ OPTIONS('snapshot-id'='"
              + firstSnapshot.snapshotId()
              + "') */";
      List<Row> snapshotRows = collectRows(snapshotSql);
      assertUnorderedRows(snapshotRows, Arrays.asList("21:unkeyed-one", "22:unkeyed-two"));
      assertTrue(
          snapshotRows.stream().allMatch(row -> row.getArity() == 3 && row.getField(2) == null));

      String asOfSql =
          "SELECT * FROM "
              + unkeyedAliasSql
              + " /*+ OPTIONS('as-of-timestamp'='"
              + firstSnapshot.timestampMillis()
              + "') */";
      List<Row> asOfRows = collectRows(asOfSql);
      assertUnorderedRows(asOfRows, Arrays.asList("21:unkeyed-one", "22:unkeyed-two"));

      assertThrowsContainingAll(
          () ->
              env.executeSql("INSERT INTO " + unkeyedAliasSql + " VALUES (29, 'blocked')").await(),
          "read-only",
          "base");
    } finally {
      env.executeSql("DROP TABLE IF EXISTS " + BASE_CATALOG + ".`default`." + unkeyedTableName);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void testMixedHiveBaseStoreLatestReadsKeyedAndUnkeyed(boolean keyed, TestInfo testInfo)
      throws Exception {
    String hiveTableName =
        "base_store_sql_hive_"
            + (keyed ? "keyed" : "unkeyed")
            + "_"
            + testInfo.getTestMethod().get().getName();
    String hiveCatalogName =
        "mixed_hive_"
            + (keyed ? "keyed" : "unkeyed")
            + "_"
            + testInfo.getTestMethod().get().getName();
    FlinkUnifiedCatalog hiveCatalog = FlinkCatalogContext.initFlinkCatalog(TableFormat.MIXED_HIVE);
    env.registerCatalog(hiveCatalogName, hiveCatalog);
    String hiveAliasSql = hiveCatalogName + ".`default`.`" + hiveTableName + ".base`";

    String options =
        String.format(
            "'%s' = '%s', '%s' = '%s'",
            MixedFormatValidator.TABLE_FORMAT.key(),
            TableFormat.MIXED_HIVE.name(),
            MixedFormatValidator.MIXED_FORMAT_READ_MODE,
            MixedFormatValidator.MIXED_FORMAT_READ_FILE);

    try {
      if (keyed) {
        env.executeSql(
            String.format(
                "CREATE TABLE %s.`default`.%s (id INT NOT NULL, name STRING, PRIMARY KEY (id) NOT ENFORCED) WITH (%s)",
                hiveCatalogName, hiveTableName, options));
      } else {
        env.executeSql(
            String.format(
                "CREATE TABLE %s.`default`.%s (id INT, name STRING) WITH (%s)",
                hiveCatalogName, hiveTableName, options));
      }

      MixedFormatCatalog hiveMixedCatalog =
          InternalCatalogBuilder.builder()
              .amsUri(FlinkCatalogContext.TEST_AMS.getServerUrl() + "/mixed_hive")
              .build();
      MixedTable hiveMixedTable =
          hiveMixedCatalog.loadTable(TableIdentifier.of("mixed_hive", "default", hiveTableName));
      List<Record> baseRecords =
          Arrays.asList(
              MixedDataTestHelpers.createRecord(hiveMixedTable.schema(), 31, "hive-base-one"),
              MixedDataTestHelpers.createRecord(hiveMixedTable.schema(), 32, "hive-base-two"));
      MixedDataTestHelpers.writeAndCommitBaseStore(hiveMixedTable, 1L, baseRecords, false);

      if (keyed) {
        KeyedTable hiveKeyedTable = hiveMixedTable.asKeyedTable();
        MixedDataTestHelpers.writeAndCommitChangeStore(
            hiveKeyedTable,
            2L,
            ChangeAction.INSERT,
            Arrays.asList(
                MixedDataTestHelpers.createRecord(
                    hiveMixedTable.schema(), 33, "hive-change-three")),
            false);
      }

      List<Row> aliasRows = collectRows("SELECT * FROM " + hiveAliasSql);
      assertUnorderedRows(aliasRows, Arrays.asList("31:hive-base-one", "32:hive-base-two"));

      assertThrowsContainingAll(
          () -> env.executeSql("INSERT INTO " + hiveAliasSql + " VALUES (39, 'blocked')").await(),
          "read-only",
          "base");
    } finally {
      env.executeSql("DROP TABLE IF EXISTS " + hiveCatalogName + ".`default`." + hiveTableName);
      env.executeSql("DROP CATALOG " + hiveCatalogName);
    }
  }

  @Test
  void testBaseAliasRejectsDynamicOptionRedirectToParent() throws Exception {
    List<Record> baseRecords =
        Arrays.asList(
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 41, "base-forty-one"),
            MixedDataTestHelpers.createRecord(mixedTable.schema(), 42, "base-forty-two"));
    MixedDataTestHelpers.writeAndCommitBaseStore(mixedTable, 1L, baseRecords, false);

    String redirectOption =
        "'" + MixedFormatValidator.MIXED_FORMAT_TABLE.key() + "'='" + tableName + "'";

    assertThrowsContainingAll(
        () ->
            env.explainSql("SELECT * FROM " + aliasSql + " /*+ OPTIONS(" + redirectOption + ") */"),
        "base",
        "redirect");

    assertThrowsContainingAll(
        () ->
            env.explainSql(
                "INSERT INTO "
                    + aliasSql
                    + " /*+ OPTIONS("
                    + redirectOption
                    + ") */ VALUES (99, 'blocked')"),
        "base",
        "read-only");
  }

  @Test
  void testStandaloneHadoopMixedIcebergAliasOptionsAndLikeCopy(@TempDir Path tempDir)
      throws Exception {
    String catalogName =
        "standalone_mixed_iceberg_" + java.util.UUID.randomUUID().toString().replace("-", "");
    String databaseName = "standalone";
    String standaloneTableName = "standalone_table";
    String catalogTableAlias =
        catalogName + ".`" + databaseName + "`.`" + standaloneTableName + ".base`";
    ObjectPath aliasPath = new ObjectPath(databaseName, standaloneTableName + ".base");

    Map<String, String> catalogProperties = new HashMap<>();
    catalogProperties.put(ICEBERG_CATALOG_TYPE, "hadoop");
    catalogProperties.put("warehouse", tempDir.toUri().toString());

    InternalCatalogBuilder builder =
        InternalCatalogBuilder.builder().catalogName(catalogName).properties(catalogProperties);
    MixedFormatCatalog standaloneMixedFormatCatalog = builder.build();
    MixedCatalog standaloneMixedCatalog = new MixedCatalog(catalogName, "default", builder);
    standaloneMixedCatalog.open();

    try {
      env.registerCatalog(catalogName, standaloneMixedCatalog);
      env.executeSql("CREATE DATABASE IF NOT EXISTS " + catalogName + ".`" + databaseName + "`");

      String options =
          String.format(
              "'%s' = '%s', '%s' = '%s'",
              MixedFormatValidator.TABLE_FORMAT.key(),
              TableFormat.MIXED_ICEBERG.name(),
              MixedFormatValidator.MIXED_FORMAT_READ_MODE,
              MixedFormatValidator.MIXED_FORMAT_READ_FILE);
      env.executeSql(
          String.format(
              "CREATE TABLE %s.`%s`.`%s` (id INT, name STRING) WITH (%s)",
              catalogName, databaseName, standaloneTableName, options));

      MixedTable standaloneMixedTable =
          standaloneMixedFormatCatalog.loadTable(
              TableIdentifier.of(catalogName, databaseName, standaloneTableName));
      List<Record> records =
          Arrays.asList(
              MixedDataTestHelpers.createRecord(
                  standaloneMixedTable.schema(), 101, "standalone-one"),
              MixedDataTestHelpers.createRecord(
                  standaloneMixedTable.schema(), 102, "standalone-two"));
      MixedDataTestHelpers.writeAndCommitBaseStore(standaloneMixedTable, 1L, records, false);

      List<Row> aliasRows = collectRows("SELECT * FROM " + catalogTableAlias);
      assertUnorderedRows(aliasRows, Arrays.asList("101:standalone-one", "102:standalone-two"));

      String copyTablePath = "default_catalog.default_database.standalone_copy";
      try {
        env.executeSql(
            String.format(
                "CREATE TEMPORARY TABLE %s LIKE %s (INCLUDING ALL)",
                copyTablePath, catalogTableAlias));
        List<Row> copyRows = collectRows("SELECT * FROM " + copyTablePath);
        assertUnorderedRows(copyRows, Arrays.asList("101:standalone-one", "102:standalone-two"));

        assertThrowsContainingAll(
            () ->
                env.executeSql("INSERT INTO " + copyTablePath + " VALUES (109, 'blocked')").await(),
            "read-only",
            "base");
      } finally {
        env.executeSql("DROP TEMPORARY TABLE IF EXISTS " + copyTablePath);
      }

      CatalogBaseTable aliasCatalogTable = standaloneMixedCatalog.getTable(aliasPath);
      assertTrue(aliasCatalogTable instanceof CatalogTable, "Alias table should be a CatalogTable");
      Map<String, String> aliasOptions = ((CatalogTable) aliasCatalogTable).getOptions();
      assertFalse(
          aliasOptions.containsKey(CatalogFactoryOptions.AMS_URI.key()),
          "Alias options should not contain AMS_URI");
      assertEquals("hadoop", aliasOptions.get(ICEBERG_CATALOG_TYPE));
      assertEquals(tempDir.toUri().toString(), aliasOptions.get("warehouse"));
      for (String value : aliasOptions.values()) {
        assertNotNull(value, "Alias option values must not be null");
      }
      assertEquals(
          standaloneTableName + ".base",
          aliasOptions.get(MixedFormatValidator.MIXED_FORMAT_TABLE.key()));
    } finally {
      env.executeSql(
          "DROP TABLE IF EXISTS "
              + catalogName
              + ".`"
              + databaseName
              + "`.`"
              + standaloneTableName
              + "`");
      env.executeSql("DROP DATABASE IF EXISTS " + catalogName + ".`" + databaseName + "`");
      env.executeSql("DROP CATALOG " + catalogName);
    }
  }

  private static List<Row> collectRows(String sql) throws Exception {
    try (CloseableIterator<Row> iterator = env.executeSql(sql).collect()) {
      List<Row> rows = new ArrayList<>();
      while (iterator.hasNext()) {
        rows.add(iterator.next());
      }
      return rows;
    }
  }

  private static String rowString(Row row) {
    return row.getField(0) + ":" + row.getField(1);
  }

  private static List<String> sortedRowStrings(List<Row> rows) {
    return rows.stream()
        .map(TestBaseStoreSQL::rowString)
        .sorted(Comparator.comparingInt(r -> Integer.parseInt(r.substring(0, r.indexOf(':')))))
        .collect(Collectors.toList());
  }

  private static void assertUnorderedRows(List<Row> actual, List<String> expected) {
    assertEquals(expected.size(), actual.size(), () -> "row count mismatch: " + actual);
    assertEquals(expected, sortedRowStrings(actual), "row contents mismatch");
  }

  private static String rowStringWithPart(Row row) {
    return row.getField(0) + ":" + row.getField(1) + ":" + row.getField(2);
  }

  private static void assertUnorderedRowsWithPart(List<Row> actual, List<String> expected) {
    List<String> actualStrings =
        actual.stream()
            .map(TestBaseStoreSQL::rowStringWithPart)
            .sorted(Comparator.comparingInt(r -> Integer.parseInt(r.substring(0, r.indexOf(':')))))
            .collect(Collectors.toList());
    List<String> expectedStrings =
        expected.stream()
            .sorted(Comparator.comparingInt(r -> Integer.parseInt(r.substring(0, r.indexOf(':')))))
            .collect(Collectors.toList());
    assertEquals(expectedStrings, actualStrings, "row contents mismatch");
  }

  private static void assertThrowsContainingAll(Executable executable, String... expectedParts) {
    Throwable thrown = assertThrows(Exception.class, executable);
    for (String expected : expectedParts) {
      assertTrue(
          containsInCauseChain(thrown, expected),
          () -> "Expected cause chain to contain '" + expected + "' but was: " + thrown);
    }
  }

  private static boolean containsInCauseChain(Throwable throwable, String expected) {
    Throwable current = throwable;
    while (current != null) {
      if (current.getMessage() != null
          && current.getMessage().toLowerCase().contains(expected.toLowerCase())) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }
}
