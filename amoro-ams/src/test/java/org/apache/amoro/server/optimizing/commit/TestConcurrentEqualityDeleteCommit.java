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

package org.apache.amoro.server.optimizing.commit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.config.OptimizingConfig;
import org.apache.amoro.exception.OptimizingCommitException;
import org.apache.amoro.formats.iceberg.IcebergV3TestTables;
import org.apache.amoro.optimizing.IcebergRewriteExecutor;
import org.apache.amoro.optimizing.RewriteFilesOutput;
import org.apache.amoro.optimizing.RewriteStageTask;
import org.apache.amoro.optimizing.plan.IcebergOptimizingPlanner;
import org.apache.amoro.server.optimizing.TaskRuntime;
import org.apache.amoro.server.optimizing.UnKeyedTableCommit;
import org.apache.amoro.table.BasicTableSnapshot;
import org.apache.amoro.table.UnkeyedTable;
import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DataOperations;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableOperations;
import org.apache.iceberg.data.FileHelpers;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.IcebergGenerics;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.exceptions.ValidationException;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.hadoop.HadoopTables;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.OutputFile;
import org.apache.iceberg.io.OutputFileFactory;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** Equality deletes committed while optimizing is running must still apply after its commit. */
class TestConcurrentEqualityDeleteCommit {
  private static final Schema SCHEMA =
      new Schema(Types.NestedField.required(1, "id", Types.IntegerType.get()));

  @TempDir private Path temp;
  private UnkeyedTable table;
  private long plannedSnapshotId;
  private List<TaskRuntime<RewriteStageTask>> finishedTasks;
  private int nextFileId = 1;

  @BeforeEach
  void createTable() throws Exception {
    table =
        IcebergV3TestTables.wrap(
            new HadoopTables(new Configuration())
                .create(
                    SCHEMA,
                    PartitionSpec.unpartitioned(),
                    Collections.singletonMap("format-version", "2"),
                    temp.resolve("table").toString()));
    table.newAppend().appendFile(dataFile(1)).appendFile(dataFile(2)).commit();
    rewriteAllDataFiles(2);
  }

  @Test
  void testDeleteThenAppend() throws Exception {
    commitEqualityDelete(1);
    table.newAppend().appendFile(dataFile(9)).commit();

    assertRejectedWithRows(2, 9);

    // Planning again from the latest snapshot applies the delete.
    rewriteAllDataFiles(3);
    assertCommittedWithRows(2, 9);
  }

  @Test
  void testDeleteThenAppendBeforeCommitRetry() throws Exception {
    UnkeyedTable loaded =
        IcebergV3TestTables.wrap(new HadoopTables(new Configuration()).load(table.location()));
    TableOperations operations = spy(((HasTableOperations) loaded).operations());
    AtomicInteger attempts = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (attempts.incrementAndGet() == 1) {
                // Takes the next metadata version, so that this attempt fails and is retried.
                commitEqualityDelete(1);
                table.newAppend().appendFile(dataFile(9)).commit();
              }
              return invocation.callRealMethod();
            })
        .when(operations)
        .commit(any(TableMetadata.class), any(TableMetadata.class));

    assertThrows(
        OptimizingCommitException.class,
        () -> commitOptimizing(IcebergV3TestTables.wrap(new BaseTable(operations, loaded.name()))));

    assertEquals(1, attempts.get(), "The retry must be rejected before the storage commit");
    assertEquals(Arrays.asList(2, 9), readIds());
  }

  @Test
  void testDeleteThenAppendWhenOptimizingAddsDeletes() throws Exception {
    // Deletes without rewritten deletes are committed in a second snapshot.
    RewriteFilesOutput output = finishedTasks.get(0).getTaskDescriptor().getOutput();
    DeleteFile added = equalityDelete(100);
    when(finishedTasks.get(0).getTaskDescriptor().getOutput())
        .thenReturn(new RewriteFilesOutput(output.getDataFiles(), new DeleteFile[] {added}, null));
    commitEqualityDelete(1);
    table.newAppend().appendFile(dataFile(9)).commit();

    assertRejectedWithRows(2, 9);
  }

  @Test
  void testDeleteOnly() throws Exception {
    commitEqualityDelete(1);

    assertCommittedWithRows(2);
  }

  @Test
  void testAppendOnly() throws Exception {
    table.newAppend().appendFile(dataFile(9)).commit();

    assertCommittedWithRows(1, 2, 9);
  }

  @Test
  void testDeleteAndAppendInOneCommit() throws Exception {
    table.newRowDelta().addRows(dataFile(9)).addDeletes(equalityDelete(1)).commit();

    assertCommittedWithRows(2, 9);
  }

  private void assertCommittedWithRows(Integer... ids) throws Exception {
    assertEquals(Arrays.asList(ids), readIds(), "Invalid fixture");

    commitOptimizing(table);

    assertEquals(Arrays.asList(ids), readIds());
    assertEquals(DataOperations.REPLACE, table.currentSnapshot().operation());
  }

  private void assertRejectedWithRows(Integer... ids) throws Exception {
    assertEquals(Arrays.asList(ids), readIds(), "Invalid fixture");
    long snapshotId = table.currentSnapshot().snapshotId();

    OptimizingCommitException failure =
        assertThrows(OptimizingCommitException.class, () -> commitOptimizing(table));

    assertInstanceOf(ValidationException.class, failure.getCause());
    assertEquals(Arrays.asList(ids), readIds());
    assertEquals(snapshotId, table.currentSnapshot().snapshotId());
  }

  private void commitOptimizing(UnkeyedTable target) throws OptimizingCommitException {
    new UnKeyedTableCommit(plannedSnapshotId, target, finishedTasks).commit();
  }

  /** Rewrites every data file of the latest snapshot without committing the result. */
  private void rewriteAllDataFiles(int expectedFiles) {
    table.refresh();
    plannedSnapshotId = table.currentSnapshot().snapshotId();
    finishedTasks = planTasks().stream().map(this::execute).collect(Collectors.toList());
    int rewrittenFiles =
        finishedTasks.stream()
            .mapToInt(t -> t.getTaskDescriptor().getInput().rewrittenDataFiles().length)
            .sum();
    assertEquals(expectedFiles, rewrittenFiles, "Invalid fixture");
  }

  private List<RewriteStageTask> planTasks() {
    OptimizingConfig config =
        new OptimizingConfig()
            .setEnabled(true)
            .setTargetSize(128L << 20)
            .setMaxTaskSize(128L << 20)
            .setOpenFileCost(4L << 20)
            .setFragmentRatio(8)
            .setMinTargetSizeRatio(0.75)
            .setMinorLeastFileCount(2)
            .setMinorLeastInterval(3600000)
            .setMajorDuplicateRatio(0.1)
            .setFullTriggerInterval(-1);
    return new IcebergOptimizingPlanner(
            ServerTableIdentifier.of(1L, "catalog", "db", "table", TableFormat.ICEBERG),
            config,
            table,
            new BasicTableSnapshot(plannedSnapshotId),
            Expressions.alwaysTrue(),
            1L,
            1,
            512L << 20,
            System.currentTimeMillis(),
            0,
            0)
        .planTasks();
  }

  @SuppressWarnings("unchecked")
  private TaskRuntime<RewriteStageTask> execute(RewriteStageTask planned) {
    RewriteFilesOutput output =
        new IcebergRewriteExecutor(planned.getInput(), table, Collections.emptyMap()).execute();
    RewriteStageTask task = mock(RewriteStageTask.class);
    when(task.getInput()).thenReturn(planned.getInput());
    when(task.getOutput()).thenReturn(output);
    TaskRuntime<RewriteStageTask> runtime = mock(TaskRuntime.class);
    when(runtime.getTaskDescriptor()).thenReturn(task);
    when(runtime.getStatus()).thenReturn(TaskRuntime.Status.SUCCESS);
    when(runtime.getProperties()).thenReturn(Collections.emptyMap());
    return runtime;
  }

  private void commitEqualityDelete(int id) throws Exception {
    table.newRowDelta().addDeletes(equalityDelete(id)).commit();
  }

  private DataFile dataFile(int id) throws Exception {
    return FileHelpers.writeDataFile(table, newFile(), Collections.singletonList(row(id)));
  }

  private DeleteFile equalityDelete(int id) throws Exception {
    return FileHelpers.writeDeleteFile(
        table, newFile(), Collections.singletonList(row(id)), SCHEMA);
  }

  private OutputFile newFile() {
    return OutputFileFactory.builderFor(table, nextFileId++, 1)
        .format(FileFormat.PARQUET)
        .build()
        .newOutputFile()
        .encryptingOutputFile();
  }

  private static Record row(int id) {
    return GenericRecord.create(SCHEMA).copy("id", id);
  }

  private List<Integer> readIds() throws Exception {
    table.refresh();
    List<Integer> ids = new ArrayList<>();
    try (CloseableIterable<Record> records = IcebergGenerics.read(table).build()) {
      records.forEach(record -> ids.add((Integer) record.getField("id")));
    }
    Collections.sort(ids);
    return ids;
  }
}
