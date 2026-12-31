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

package org.apache.amoro.formats.iceberg.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.amoro.config.DataExpirationConfig;
import org.apache.amoro.io.AuthenticatedFileIO;
import org.apache.amoro.maintainer.TableMaintainerContext;
import org.apache.amoro.table.TableIdentifier;
import org.apache.amoro.utils.IcebergThreadPools;
import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.ExpireSnapshots;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableProperties;
import org.apache.iceberg.data.GenericAppenderFactory;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.IcebergGenerics;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.deletes.PositionDelete;
import org.apache.iceberg.deletes.PositionDeleteWriter;
import org.apache.iceberg.encryption.EncryptedFiles;
import org.apache.iceberg.encryption.EncryptedOutputFile;
import org.apache.iceberg.encryption.EncryptionKeyMetadata;
import org.apache.iceberg.hadoop.HadoopTables;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.DataWriter;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

class TestIcebergTableMaintainer {

  private static final Schema SCHEMA =
      new Schema(
          Types.NestedField.required(1, "id", Types.IntegerType.get()),
          Types.NestedField.required(2, "ts", Types.LongType.get()));

  private static final Schema STRING_TIME_SCHEMA =
      new Schema(
          Types.NestedField.required(1, "id", Types.IntegerType.get()),
          Types.NestedField.required(2, "event_time", Types.StringType.get()));

  @TempDir private Path tempDir;

  @Test
  void testExpireSnapshotsUsesMaintenancePool() {
    IcebergThreadPools.initMaintenanceThreadPool(1);

    Table table = mock(Table.class);
    ExpireSnapshots expireSnapshots = mock(ExpireSnapshots.class);
    when(table.name()).thenReturn("test_table");
    when(table.io()).thenReturn(mock(AuthenticatedFileIO.class));
    when(table.expireSnapshots()).thenReturn(expireSnapshots);
    when(expireSnapshots.retainLast(1)).thenReturn(expireSnapshots);
    when(expireSnapshots.expireOlderThan(100L)).thenReturn(expireSnapshots);
    when(expireSnapshots.deleteWith(any())).thenReturn(expireSnapshots);
    when(expireSnapshots.planWith(any())).thenReturn(expireSnapshots);
    when(expireSnapshots.cleanExpiredFiles(true)).thenReturn(expireSnapshots);

    IcebergTableMaintainer tableMaintainer =
        new IcebergTableMaintainer(
            table,
            TableIdentifier.of("test_catalog", "test_database", "test_table"),
            mock(TableMaintainerContext.class));

    tableMaintainer.expireSnapshots(100L, 1);

    verify(expireSnapshots).planWith(IcebergThreadPools.getMaintenanceExecutor());
    verify(expireSnapshots).commit();
  }

  @Test
  void testFileLevelExpirationKeepsDeleteFileOfRetainedDataFile() throws IOException {
    Table table = createTable();
    DataFile retained = appendDataFile(table, record(1, 100L), record(2, 9000L));
    table.newRowDelta().addDeletes(writePositionDelete(table, retained, 1)).commit();
    appendDataFile(table, record(3, 200L));
    assertEquals(Arrays.asList(1, 3), readIds(table));

    expireFilesOlderThan(table, 1001L);

    assertEquals(Collections.singletonList(1), readIds(table));
  }

  @Test
  void testFileLevelExpirationKeepsDeleteFileWhenNoDataFileIsExpired() throws IOException {
    Table table = createTable();
    // Committed together, so the delete file has the same sequence number as the data file.
    DataFile retained = writeDataFile(table, record(1, 100L), record(2, 9000L));
    table
        .newRowDelta()
        .addRows(retained)
        .addDeletes(writePositionDelete(table, retained, 1))
        .commit();
    assertEquals(Collections.singletonList(1), readIds(table));

    expireFilesOlderThan(table, 1001L);

    assertEquals(Collections.singletonList(1), readIds(table));
  }

  @Test
  void testFileLevelExpirationWithStringValuesLongerThanTruncatedBounds() throws IOException {
    // Iceberg's default metrics mode truncate(16) shortens these 19 character values in the
    // upper bounds, so the bounds no longer match the pattern.
    Table table = createTable(STRING_TIME_SCHEMA);
    appendDataFile(
        table,
        STRING_TIME_SCHEMA,
        stringTimeRecord(1, "2022-01-02 09:00:00"),
        stringTimeRecord(2, "2022-01-02 10:00:00"));
    appendDataFile(
        table,
        STRING_TIME_SCHEMA,
        stringTimeRecord(3, "2022-01-02 10:00:00"),
        stringTimeRecord(4, "2022-01-02 11:30:00"));

    DataExpirationConfig config =
        new DataExpirationConfig()
            .setExpirationField("event_time")
            .setExpirationLevel(DataExpirationConfig.ExpireLevel.FILE)
            .setRetentionTime(0L)
            .setDateTimePattern("yyyy-MM-dd HH:mm:ss")
            .setNumberDateFormat("TIMESTAMP_MS");
    Instant boundary =
        LocalDateTime.of(2022, 1, 2, 11, 0).atZone(ZoneId.systemDefault()).toInstant();
    newMaintainer(table).expireDataFrom(config, boundary);
    table.refresh();

    // Only the file whose rows are all older than the boundary is removed.
    assertEquals(Arrays.asList(3, 4), readIds(table));
  }

  @ParameterizedTest
  @MethodSource("timestampExpirationCases")
  void testTimestampExpirationPreservesMicrosecondBoundary(
      long cutoffMillis,
      int upperBoundOffsetMicros,
      DataExpirationConfig.ExpireLevel level,
      boolean withZone)
      throws IOException {
    Schema schema =
        new Schema(
            Types.NestedField.required(1, "id", Types.IntegerType.get()),
            Types.NestedField.required(
                2,
                "ts",
                withZone ? Types.TimestampType.withZone() : Types.TimestampType.withoutZone()));
    Table table = createTable(schema);
    // The older row ensures the file overlaps the scan predicate even if its upper bound is newer.
    appendDataFile(
        table,
        timestampRecord(schema, 1, cutoffMillis * 1000 - 1000, withZone),
        timestampRecord(schema, 2, cutoffMillis * 1000 + upperBoundOffsetMicros, withZone));
    DataExpirationConfig config =
        new DataExpirationConfig()
            .setExpirationField("ts")
            .setExpirationLevel(level)
            .setRetentionTime(86400000L)
            .setDateTimePattern("yyyy-MM-dd");
    new IcebergTableMaintainer(
            table,
            TableIdentifier.of("test_catalog", "test_database", "test_table"),
            mock(TableMaintainerContext.class))
        .expireDataFrom(config, Instant.ofEpochMilli(cutoffMillis + config.getRetentionTime()));
    table.refresh();

    assertEquals(
        upperBoundOffsetMicros <= 0 ? Collections.emptyList() : Arrays.asList(1, 2),
        readIds(table));
  }

  private static Stream<Arguments> timestampExpirationCases() {
    List<Arguments> cases = new ArrayList<>();
    for (long cutoffMillis : new long[] {-1000L, 1641121200000L}) {
      for (int upperBoundOffsetMicros : new int[] {-1, 0, 1, 999, 1000}) {
        for (DataExpirationConfig.ExpireLevel level : DataExpirationConfig.ExpireLevel.values()) {
          for (boolean withZone : new boolean[] {false, true}) {
            cases.add(Arguments.of(cutoffMillis, upperBoundOffsetMicros, level, withZone));
          }
        }
      }
    }
    return cases.stream();
  }

  private static Record timestampRecord(Schema schema, int id, long micros, boolean withZone) {
    Instant instant =
        Instant.ofEpochSecond(
            Math.floorDiv(micros, 1000000), Math.floorMod(micros, 1000000) * 1000);
    Record record = GenericRecord.create(schema);
    record.setField("id", id);
    record.setField(
        "ts",
        withZone
            ? instant.atOffset(ZoneOffset.UTC)
            : LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    return record;
  }

  private Table createTable() {
    return createTable(SCHEMA);
  }

  private Table createTable(Schema schema) {
    return new HadoopTables(new Configuration())
        .create(
            schema,
            PartitionSpec.unpartitioned(),
            Collections.singletonMap(TableProperties.FORMAT_VERSION, "2"),
            tempDir.resolve("table").toString());
  }

  private static Record record(int id, long ts) {
    Record record = GenericRecord.create(SCHEMA);
    record.setField("id", id);
    record.setField("ts", ts);
    return record;
  }

  private static Record stringTimeRecord(int id, String eventTime) {
    Record record = GenericRecord.create(STRING_TIME_SCHEMA);
    record.setField("id", id);
    record.setField("event_time", eventTime);
    return record;
  }

  private static EncryptedOutputFile newOutputFile(Table table) {
    return EncryptedFiles.encryptedOutput(
        table
            .io()
            .newOutputFile(
                table.locationProvider().newDataLocation(UUID.randomUUID() + ".parquet")),
        EncryptionKeyMetadata.EMPTY);
  }

  private static DataFile appendDataFile(Table table, Record... records) throws IOException {
    return appendDataFile(table, SCHEMA, records);
  }

  private static DataFile appendDataFile(Table table, Schema schema, Record... records)
      throws IOException {
    DataFile dataFile = writeDataFile(table, schema, records);
    table.newAppend().appendFile(dataFile).commit();
    return dataFile;
  }

  private static DataFile writeDataFile(Table table, Record... records) throws IOException {
    return writeDataFile(table, SCHEMA, records);
  }

  private static DataFile writeDataFile(Table table, Schema schema, Record... records)
      throws IOException {
    DataWriter<Record> writer =
        new GenericAppenderFactory(table.schema())
            .newDataWriter(newOutputFile(table), FileFormat.PARQUET, null);
    try (DataWriter<Record> closeable = writer) {
      closeable.write(Arrays.asList(records));
    }
    return writer.toDataFile();
  }

  private static DeleteFile writePositionDelete(Table table, DataFile dataFile, long position)
      throws IOException {
    PositionDeleteWriter<Record> writer =
        new GenericAppenderFactory(SCHEMA)
            .newPosDeleteWriter(newOutputFile(table), FileFormat.PARQUET, null);
    try (PositionDeleteWriter<Record> closeable = writer) {
      closeable.write(PositionDelete.<Record>create().set(dataFile.path(), position, null));
    }
    return writer.toDeleteFile();
  }

  private static void expireFilesOlderThan(Table table, long timestampMillis) {
    DataExpirationConfig config =
        new DataExpirationConfig()
            .setExpirationField("ts")
            .setExpirationLevel(DataExpirationConfig.ExpireLevel.FILE)
            .setRetentionTime(0L)
            .setDateTimePattern("yyyy-MM-dd")
            .setNumberDateFormat("TIMESTAMP_MS");
    newMaintainer(table).expireDataFrom(config, Instant.ofEpochMilli(timestampMillis));
    table.refresh();
  }

  private static IcebergTableMaintainer newMaintainer(Table table) {
    return new IcebergTableMaintainer(
        table,
        TableIdentifier.of("test_catalog", "test_database", "test_table"),
        mock(TableMaintainerContext.class));
  }

  private static List<Integer> readIds(Table table) throws IOException {
    List<Integer> ids = new ArrayList<>();
    try (CloseableIterable<Record> records = IcebergGenerics.read(table).build()) {
      records.forEach(record -> ids.add((Integer) record.getField("id")));
    }
    Collections.sort(ids);
    return ids;
  }
}
