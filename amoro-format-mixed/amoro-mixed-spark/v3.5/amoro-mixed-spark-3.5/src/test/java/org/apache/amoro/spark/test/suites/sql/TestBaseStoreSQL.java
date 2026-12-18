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

package org.apache.amoro.spark.test.suites.sql;

import org.apache.amoro.TableFormat;
import org.apache.amoro.data.ChangeAction;
import org.apache.amoro.shade.guava32.com.google.common.collect.ImmutableMap;
import org.apache.amoro.spark.test.MixedTableTestBase;
import org.apache.amoro.spark.test.SparkTestContext;
import org.apache.amoro.spark.test.utils.RecordGenerator;
import org.apache.amoro.spark.test.utils.TestTableUtil;
import org.apache.amoro.table.KeyedTable;
import org.apache.amoro.table.MixedTable;
import org.apache.amoro.table.PrimaryKeySpec;
import org.apache.amoro.table.UnkeyedTable;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.Schema;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.types.Types;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.connector.catalog.Identifier;
import org.apache.spark.sql.connector.catalog.SupportsRead;
import org.apache.spark.sql.connector.catalog.SupportsWrite;
import org.apache.spark.sql.connector.catalog.Table;
import org.apache.spark.sql.connector.catalog.TableCatalog;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class TestBaseStoreSQL extends MixedTableTestBase {

  private static final Schema SCHEMA =
      new Schema(
          Types.NestedField.required(1, "id", Types.IntegerType.get()),
          Types.NestedField.required(2, "data", Types.StringType.get()));

  private static final PrimaryKeySpec PK_SPEC =
      PrimaryKeySpec.builderFor(SCHEMA).addColumn("id").build();

  @Override
  protected Map<String, String> sparkSessionConfig() {
    return ImmutableMap.of(
        "spark.sql.catalog.spark_catalog",
        SparkTestContext.SESSION_CATALOG_IMPL,
        "spark.sql.catalog.spark_catalog.ams.uri",
        CONTEXT.amsCatalogUrl(TableFormat.MIXED_ICEBERG));
  }

  @ParameterizedTest
  @MethodSource("catalogModes")
  public void testSeparationAndReadOnly(String catalogMode) throws Exception {
    setCurrentCatalog(catalogMode);
    createTarget(
        SCHEMA, builder -> builder.withPrimaryKeySpec(PK_SPEC).withPartitionSpec(UNPARTITIONED));

    KeyedTable table = loadTable().asKeyedTable();

    Record baseRecord = RecordGenerator.newRecord(SCHEMA, 1, "base");
    List<DataFile> baseFiles = TestTableUtil.writeToBase(table, Arrays.asList(baseRecord));

    Record changeRecord = RecordGenerator.newRecord(SCHEMA, 2, "change");
    TestTableUtil.writeToChange(table, Arrays.asList(changeRecord), ChangeAction.INSERT);

    Dataset<Row> normalDs = sql("SELECT id, data FROM " + target() + " ORDER BY id");
    List<Row> normalActual = normalDs.collectAsList();
    List<Row> normalExpected =
        Arrays.asList(RowFactory.create(1, "base"), RowFactory.create(2, "change"));
    Assertions.assertEquals(normalExpected, normalActual, "MOR should contain both rows");

    Dataset<Row> changeDs = sql("SELECT id, data FROM " + target() + ".change ORDER BY id");
    List<Row> changeActual = changeDs.collectAsList();
    List<Row> changeExpected = Arrays.asList(RowFactory.create(2, "change"));
    Assertions.assertEquals(
        changeExpected, changeActual, "Change store should contain only change");

    Dataset<Row> baseDs = sql("SELECT id, data FROM " + target() + ".base ORDER BY id");
    List<Row> baseActual = baseDs.collectAsList();
    List<Row> baseExpected = Arrays.asList(RowFactory.create(1, "base"));
    Assertions.assertEquals(baseExpected, baseActual, "Base store should contain only base");

    Assertions.assertEquals(
        baseExpected,
        spark()
            .read()
            .table(target() + ".base")
            .select("id", "data")
            .orderBy("id")
            .collectAsList());

    Assertions.assertEquals(
        Arrays.asList(RowFactory.create(baseFiles.get(0).path().toString(), 0L)),
        rows("SELECT _file, _pos FROM " + target() + ".base"));

    TableCatalog catalog =
        (TableCatalog) spark().sessionState().catalogManager().catalog(currentCatalog);
    Identifier baseIdent = Identifier.of(new String[] {database(), table()}, "base");
    Table baseTable = catalog.loadTable(baseIdent);
    Assertions.assertTrue(baseTable instanceof SupportsRead, "Base table should support reads");
    Assertions.assertFalse(
        baseTable instanceof SupportsWrite, "Base table should not support writes");

    long parentSnapshotBefore = currentSnapshotId(loadTable());

    String[] mutations = {
      "INSERT INTO " + target() + ".base VALUES (3, 'x')",
      "INSERT OVERWRITE " + target() + ".base VALUES (3, 'x')",
      "DELETE FROM " + target() + ".base WHERE id = 1",
      "UPDATE " + target() + ".base SET data = 'y' WHERE id = 1",
      "MERGE INTO "
          + target()
          + ".base t USING (SELECT 3 AS id, 'x' AS data) s ON t.id = s.id WHEN MATCHED THEN UPDATE SET * WHEN NOT MATCHED THEN INSERT *",
      "ALTER TABLE " + target() + ".base ADD COLUMN new_col string",
      "DROP TABLE " + target() + ".base"
    };
    for (String mutation : mutations) {
      assertRejectedSQL(mutation);
      Assertions.assertEquals(
          normalExpected, rows("SELECT id, data FROM " + target() + " ORDER BY id"));
      Assertions.assertEquals(
          baseExpected, rows("SELECT id, data FROM " + target() + ".base ORDER BY id"));
      Assertions.assertEquals(parentSnapshotBefore, currentSnapshotId(loadTable()));
    }
    long parentSnapshotAfter = currentSnapshotId(loadTable());
    Assertions.assertEquals(
        parentSnapshotBefore, parentSnapshotAfter, "Parent table snapshot should not change");

    List<Row> parentRowsAfter = rows("SELECT id, data FROM " + target() + " ORDER BY id");
    List<Row> baseRowsAfter = rows("SELECT id, data FROM " + target() + ".base ORDER BY id");
    Assertions.assertEquals(normalExpected, parentRowsAfter, "Parent rows should remain unchanged");
    Assertions.assertEquals(baseExpected, baseRowsAfter, "Base rows should remain unchanged");
  }

  @ParameterizedTest
  @MethodSource("catalogModes")
  public void testSnapshotsAndTimestamp(String catalogMode) {
    setCurrentCatalog(catalogMode);
    createTarget(
        SCHEMA, builder -> builder.withPrimaryKeySpec(PK_SPEC).withPartitionSpec(UNPARTITIONED));

    KeyedTable table = loadTable().asKeyedTable();

    Record baseRecord1 = RecordGenerator.newRecord(SCHEMA, 1, "base");
    TestTableUtil.writeToBase(table, Arrays.asList(baseRecord1));

    TestTableUtil.writeToChange(
        table, Arrays.asList(RecordGenerator.newRecord(SCHEMA, 2, "change")), ChangeAction.INSERT);

    long firstSnapshotId = currentSnapshotId(loadTable());
    long firstTimestampMillis = table.baseTable().currentSnapshot().timestampMillis();

    long deadline = System.nanoTime() + 5_000_000_000L; // 5 seconds in nanos
    while (System.currentTimeMillis() <= firstTimestampMillis && System.nanoTime() < deadline) {
      Thread.yield();
    }
    Assertions.assertTrue(
        System.currentTimeMillis() > firstTimestampMillis,
        "System clock did not advance in 5 seconds");

    Record baseRecord2 = RecordGenerator.newRecord(SCHEMA, 3, "later");
    TestTableUtil.writeToBase(table, Arrays.asList(baseRecord2));

    List<Row> currentBaseRows = rows("SELECT id, data FROM " + target() + ".base ORDER BY id");
    List<Row> expectedCurrentBase =
        Arrays.asList(RowFactory.create(1, "base"), RowFactory.create(3, "later"));
    Assertions.assertEquals(expectedCurrentBase, currentBaseRows);

    List<Row> oldSnapshotRows =
        rows(
            "SELECT id, data FROM "
                + target()
                + ".base VERSION AS OF "
                + firstSnapshotId
                + " ORDER BY id");
    Assertions.assertEquals(Arrays.asList(RowFactory.create(1, "base")), oldSnapshotRows);

    String timestampLiteral = new java.sql.Timestamp(firstTimestampMillis).toString();
    List<Row> oldTimestampRows =
        rows(
            "SELECT id, data FROM "
                + target()
                + ".base TIMESTAMP AS OF '"
                + timestampLiteral
                + "' ORDER BY id");
    Assertions.assertEquals(Arrays.asList(RowFactory.create(1, "base")), oldTimestampRows);

    Assertions.assertNotEquals(oldSnapshotRows, currentBaseRows);
    Assertions.assertNotEquals(oldTimestampRows, currentBaseRows);

    List<Row> morRows = rows("SELECT id, data FROM " + target() + " ORDER BY id");
    Assertions.assertEquals(
        Arrays.asList(
            RowFactory.create(1, "base"),
            RowFactory.create(2, "change"),
            RowFactory.create(3, "later")),
        morRows);
    List<Row> changeRows = rows("SELECT id, data FROM " + target() + ".change ORDER BY id");
    Assertions.assertEquals(Arrays.asList(RowFactory.create(2, "change")), changeRows);

    assertRootCauseContainsSnapshot(
        "SELECT id, data FROM " + target() + ".base VERSION AS OF '-1'");
    assertRootCauseContainsSnapshot(
        "SELECT id, data FROM " + target() + ".base TIMESTAMP AS OF '1970-01-01 00:00:00'");
  }

  @ParameterizedTest
  @MethodSource("catalogModes")
  public void testHistoricalSchema(String catalogMode) {
    setCurrentCatalog(catalogMode);
    createTarget(
        SCHEMA,
        builder -> builder.withPrimaryKeySpec(NO_PRIMARY_KEY).withPartitionSpec(UNPARTITIONED));

    MixedTable table = loadTable();

    Record baseRecord1 = RecordGenerator.newRecord(SCHEMA, 1, "base");
    TestTableUtil.writeToBase(table, Arrays.asList(baseRecord1));

    long oldSnapshotId = currentSnapshotId(loadTable());

    table.updateSchema().addColumn("extra", Types.StringType.get()).commit();
    table = loadTable();
    Schema updatedSchema = table.schema();
    Assertions.assertEquals(3, updatedSchema.columns().size(), "Schema should have 3 columns");

    Record newRecord = RecordGenerator.newRecord(updatedSchema, 3, "later", "new");
    TestTableUtil.writeToBase(table, Arrays.asList(newRecord));

    List<Row> currentRows = rows("SELECT * FROM " + target() + ".base ORDER BY id");
    List<Row> expectedCurrent =
        Arrays.asList(RowFactory.create(1, "base", null), RowFactory.create(3, "later", "new"));
    Assertions.assertEquals(expectedCurrent, currentRows);

    List<Row> oldRows =
        rows("SELECT * FROM " + target() + ".base VERSION AS OF " + oldSnapshotId + " ORDER BY id");
    List<Row> expectedOld = Arrays.asList(RowFactory.create(1, "base"));
    Assertions.assertEquals(expectedOld, oldRows);
  }

  @ParameterizedTest
  @MethodSource("catalogModes")
  public void testUnkeyedReadOnly(String catalogMode) {
    setCurrentCatalog(catalogMode);
    createTarget(
        SCHEMA,
        builder -> builder.withPrimaryKeySpec(NO_PRIMARY_KEY).withPartitionSpec(UNPARTITIONED));

    MixedTable table = loadTable();

    List<Row> emptyBaseRows = rows("SELECT id, data FROM " + target() + ".base");
    Assertions.assertEquals(0, emptyBaseRows.size(), "Base store should be empty initially");

    Record baseRecord = RecordGenerator.newRecord(SCHEMA, 1, "base");
    TestTableUtil.writeToBase(table, Arrays.asList(baseRecord));

    List<Row> baseRows = rows("SELECT id, data FROM " + target() + ".base");
    List<Row> normalRows = rows("SELECT id, data FROM " + target() + "");
    List<Row> expectedRows = Arrays.asList(RowFactory.create(1, "base"));
    Assertions.assertEquals(expectedRows, baseRows);
    Assertions.assertEquals(expectedRows, normalRows);

    long parentSnapshotBefore = currentSnapshotId(loadTable());
    Assertions.assertThrows(
        Exception.class,
        () -> sql("INSERT INTO " + target() + ".base VALUES (2, 'x')"),
        "INSERT into base should be rejected for unkeyed table");
    long parentSnapshotAfter = currentSnapshotId(loadTable());
    Assertions.assertEquals(
        parentSnapshotBefore, parentSnapshotAfter, "Snapshot should not change on failed write");

    List<Row> parentRowsAfter = rows("SELECT id, data FROM " + target() + "");
    Assertions.assertEquals(expectedRows, parentRowsAfter, "Parent rows should remain unchanged");
  }

  public static java.util.stream.Stream<String> catalogModes() {
    return java.util.stream.Stream.of(
        "spark_catalog",
        "mixed_iceberg_catalog",
        "unified_mixed_iceberg",
        "mixed_hive_catalog",
        "unified_mixed_hive");
  }

  private long currentSnapshotId(MixedTable table) {
    UnkeyedTable base =
        table.isKeyedTable() ? table.asKeyedTable().baseTable() : table.asUnkeyedTable();
    base.refresh();
    return base.currentSnapshot().snapshotId();
  }

  private List<Row> rows(String sql) {
    return sql(sql).collectAsList();
  }

  private void assertRejectedSQL(String sql) {
    Assertions.assertThrows(
        Exception.class, () -> rows(sql), "Expected SQL to be rejected: " + sql);
  }

  private void assertRootCauseContainsSnapshot(String statement) {
    Throwable t =
        Assertions.assertThrows(
            Exception.class, () -> rows(statement), "Expected exception during query execution");
    Throwable current = t;
    boolean found = false;
    while (current != null) {
      if (current.getMessage() != null && current.getMessage().toLowerCase().contains("snapshot")) {
        found = true;
        break;
      }
      current = current.getCause();
    }
    Assertions.assertTrue(found, "Root cause chain should contain 'snapshot' but was: " + t);
  }
}
