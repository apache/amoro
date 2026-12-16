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

package org.apache.amoro.server.optimizing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.config.OptimizingConfig;
import org.apache.amoro.formats.iceberg.IcebergV3TestTables;
import org.apache.amoro.optimizing.IcebergRewriteExecutor;
import org.apache.amoro.optimizing.RewriteFilesOutput;
import org.apache.amoro.optimizing.RewriteStageTask;
import org.apache.amoro.optimizing.plan.IcebergOptimizingPlanner;
import org.apache.amoro.table.BasicTableSnapshot;
import org.apache.amoro.table.UnkeyedTable;
import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.StructLike;
import org.apache.iceberg.data.FileHelpers;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.IcebergGenerics;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.hadoop.HadoopTables;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.OutputFile;
import org.apache.iceberg.io.OutputFileFactory;
import org.apache.iceberg.types.Types;
import org.apache.iceberg.util.Pair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Delete files shared with data files outside the optimizing plan must survive the commit. */
class TestIcebergSharedDeleteOptimizing {
  private static final Schema SCHEMA =
      new Schema(
          Types.NestedField.required(1, "id", Types.IntegerType.get()),
          Types.NestedField.required(2, "p", Types.IntegerType.get()));
  private static final StructLike UNPARTITIONED = GenericRecord.create(new Schema());
  private static final int MINOR_TRIGGER_FILE_COUNT = 12;
  private static final int DELETED_ID = 7;

  @TempDir private Path temp;
  private UnkeyedTable table;
  private int nextFileId = 1;
  private long targetSize = 128L << 20;
  private long maxInputSize = 512L << 20;

  @BeforeEach
  void createTable() {
    table =
        IcebergV3TestTables.wrap(
            new HadoopTables(new Configuration())
                .create(
                    SCHEMA,
                    PartitionSpec.unpartitioned(),
                    Collections.singletonMap("format-version", "2"),
                    temp.resolve("table").toString()));
  }

  @Test
  void testEqualityDeleteSharedWithFilteredOutFile() throws Exception {
    appendPlannedFiles(UNPARTITIONED, 200);
    append(UNPARTITIONED, row(DELETED_ID, 5), row(8, 5));
    commitDelete(writeEqualityDelete(UNPARTITIONED));

    optimizeAndAssertRowsUnchanged("p > 100", Expressions.alwaysTrue());
  }

  @Test
  void testPositionDeleteSharedWithFilteredOutFile() throws Exception {
    DataFile planned = appendPlannedFiles(UNPARTITIONED, 200);
    DataFile filteredOut = append(UNPARTITIONED, row(DELETED_ID, 5), row(8, 5));
    commitDelete(writePositionDelete(planned, filteredOut));

    optimizeAndAssertRowsUnchanged("p > 100", Expressions.alwaysTrue());
  }

  @ParameterizedTest(name = "pending partitions known: {0}")
  @ValueSource(booleans = {true, false})
  void testGlobalEqualityDeleteSharedWithUnplannedPartition(boolean pendingPartitionsKnown)
      throws Exception {
    partitionByP();
    appendPlannedFiles(partition(1), 1);
    append(partition(2), row(DELETED_ID, 2), row(8, 2));
    commitDelete(writeEqualityDelete(partition(1)));
    dropPartitioning();
    DeleteFile globalDelete = writeEqualityDelete(UNPARTITIONED);
    commitDelete(globalDelete);

    // AMS limits the planner to the pending partitions when they are known.
    optimizeAndAssertRowsUnchanged(
        null, pendingPartitionsKnown ? Expressions.equal("p", 1) : Expressions.alwaysTrue());
    // The delete that only applies to the planned partition is still removed.
    assertEquals(Collections.singleton(globalDelete.path().toString()), liveDeleteFiles());
  }

  @Test
  void testSegmentFileWithOnlySharedDeletesIsNotPlanned() throws Exception {
    appendSegmentFile(UNPARTITIONED, 200, DELETED_ID);
    // A single small file without deletes must not keep the task alive either.
    append(UNPARTITIONED, row(1, 200));
    append(UNPARTITIONED, row(DELETED_ID, 5), row(8, 5));
    commitSharedEqualityDeletes();

    assertEquals(Collections.emptyList(), plan("p > 100", Expressions.alwaysTrue()));
  }

  @Test
  void testSegmentFileIsNotPlannedAgainAfterRemovingItsOwnDelete() throws Exception {
    appendSegmentFile(UNPARTITIONED, 200, DELETED_ID, 9);
    append(UNPARTITIONED, row(DELETED_ID, 5), row(8, 5));
    commitSharedEqualityDeletes();
    DeleteFile ownDelete = writeEqualityDelete(UNPARTITIONED, 9);
    commitDelete(ownDelete);

    assertOptimizedOnlyOnce("p > 100", Expressions.alwaysTrue(), ownDelete);
  }

  @Test
  void testDeletesOfSkippedSegmentFileAreRetained() throws Exception {
    partitionByP();
    appendSegmentFile(partition(1), 1, DELETED_ID, 9);
    for (int i = 0; i < 3; i++) {
      appendSegmentFile(partition(1), 1);
    }
    append(partition(2), row(DELETED_ID, 2), row(8, 2));
    DeleteFile ownDelete = writeEqualityDelete(partition(1), 9);
    commitDelete(ownDelete);
    dropPartitioning();
    commitSharedEqualityDeletes();
    // Avro position deletes have no column bounds. The one written by optimizing for the first file
    // is matched to the other files in its partition too, but must not be removed with them.
    table.updateProperties().set("write.delete.format.default", "avro").commit();

    assertOptimizedOnlyOnce(null, Expressions.equal("p", 1), ownDelete);
  }

  @Test
  void testPartitionsSharingDeletesArePlannedTogether() throws Exception {
    partitionByP();
    appendSegmentFile(partition(1), 1, DELETED_ID);
    appendSegmentFile(partition(2), 2, DELETED_ID);
    dropPartitioning();
    commitSharedEqualityDeletes();
    Set<String> sharedDeletes = liveDeleteFiles();
    List<String> before = readRows();

    // Only one partition fits into the input size, which is not enough to remove the deletes.
    maxInputSize = 1;
    optimize(plan(null, Expressions.alwaysTrue()));

    assertEquals(before, readRows());
    assertTrue(Collections.disjoint(sharedDeletes, liveDeleteFiles()));
  }

  @Test
  void testEqualityDeletePrunedByFilterIsApplied() throws Exception {
    // The filter matches the first file, but not the bounds of the delete that applies to it.
    append(UNPARTITIONED, row(DELETED_ID, 5), row(8, 200));
    for (int i = 1; i < MINOR_TRIGGER_FILE_COUNT; i++) {
      append(UNPARTITIONED, row(100 + i, 200));
    }
    commitDelete(
        FileHelpers.writeDeleteFile(
            table,
            newFile(UNPARTITIONED),
            UNPARTITIONED,
            Collections.singletonList(row(DELETED_ID, 5)),
            SCHEMA));

    optimizeAndAssertRowsUnchanged("p > 100", Expressions.alwaysTrue());
  }

  private void assertOptimizedOnlyOnce(
      String filter, Expression partitionFilter, DeleteFile ownDelete) throws Exception {
    Set<String> sharedDeletes = liveDeleteFiles();
    assertTrue(sharedDeletes.remove(ownDelete.path().toString()));
    List<String> before = readRows();

    optimize(plan(filter, partitionFilter));

    assertEquals(before, readRows());
    assertTrue(liveDeleteFiles().containsAll(sharedDeletes));
    assertFalse(liveDeleteFiles().contains(ownDelete.path().toString()));
    assertEquals(Collections.emptyList(), plan(filter, partitionFilter));
  }

  private void optimizeAndAssertRowsUnchanged(String filter, Expression partitionFilter)
      throws Exception {
    table.refresh();
    List<String> before = readRows();
    assertFalse(before.stream().anyMatch(r -> r.startsWith(DELETED_ID + ":")), "Invalid fixture");

    List<RewriteStageTask> tasks = plan(filter, partitionFilter);
    assertEquals(
        MINOR_TRIGGER_FILE_COUNT,
        tasks.stream().mapToInt(t -> t.getInput().rewrittenDataFiles().length).sum());

    optimize(tasks);
    assertEquals(before, readRows(), "Optimizing changed the table contents");
  }

  private void optimize(List<RewriteStageTask> tasks) throws Exception {
    List<TaskRuntime<RewriteStageTask>> runtimes = new ArrayList<>();
    for (RewriteStageTask task : tasks) {
      runtimes.add(execute(task));
    }
    new UnKeyedTableCommit(table.currentSnapshot().snapshotId(), table, runtimes).commit();
    table.refresh();
  }

  private List<RewriteStageTask> plan(String filter, Expression partitionFilter) {
    table.refresh();
    OptimizingConfig config =
        new OptimizingConfig()
            .setEnabled(true)
            .setFilter(filter)
            .setTargetSize(targetSize)
            .setMaxTaskSize(128L << 20)
            .setOpenFileCost(4L << 20)
            .setFragmentRatio(8)
            .setMinTargetSizeRatio(0.75)
            .setMinorLeastFileCount(MINOR_TRIGGER_FILE_COUNT)
            .setMinorLeastInterval(3600000)
            .setMajorDuplicateRatio(0.1)
            .setFullTriggerInterval(-1);
    return new IcebergOptimizingPlanner(
            ServerTableIdentifier.of(1L, "catalog", "db", "table", TableFormat.ICEBERG),
            config,
            table,
            new BasicTableSnapshot(table.currentSnapshot().snapshotId()),
            partitionFilter,
            1L,
            1,
            maxInputSize,
            // The minor interval has not been reached, only the file count can trigger a plan.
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

  private void partitionByP() {
    table.updateSpec().addField("p").commit();
    table.refresh();
  }

  private StructLike partition(int p) {
    return GenericRecord.create(SCHEMA.select("p")).copy("p", p);
  }

  /** Equality deletes written afterwards are global, they apply to every existing partition. */
  private void dropPartitioning() {
    table.updateSpec().removeField("p").commit();
    table.refresh();
  }

  /** Appends enough files to trigger minor optimizing and returns the one with the deleted id. */
  private DataFile appendPlannedFiles(StructLike partition, int p) throws Exception {
    DataFile first = append(partition, row(DELETED_ID, p));
    for (int i = 1; i < MINOR_TRIGGER_FILE_COUNT; i++) {
      append(partition, row(100 + i, p));
    }
    return first;
  }

  /** Appends a file that already has the target size, so it is not rewritten for its size. */
  private void appendSegmentFile(StructLike partition, int p, int... ids) throws Exception {
    List<Record> rows = new ArrayList<>();
    for (int id : ids) {
      rows.add(row(id, p));
    }
    for (int i = 0; i < 20000; i++) {
      rows.add(row(1000 + i, p));
    }
    DataFile file = append(partition, rows.toArray(new Record[0]));
    targetSize = Math.min(targetSize, file.fileSizeInBytes());
  }

  private DataFile append(StructLike partition, Record... rows) throws Exception {
    DataFile file =
        FileHelpers.writeDataFile(table, newFile(partition), partition, Arrays.asList(rows));
    table.newAppend().appendFile(file).commit();
    return file;
  }

  private void commitSharedEqualityDeletes() throws Exception {
    for (int i = 0; i < MINOR_TRIGGER_FILE_COUNT; i++) {
      commitDelete(writeEqualityDelete(UNPARTITIONED));
    }
  }

  private DeleteFile writeEqualityDelete(StructLike partition) throws Exception {
    return writeEqualityDelete(partition, DELETED_ID);
  }

  private DeleteFile writeEqualityDelete(StructLike partition, int id) throws Exception {
    Schema idSchema = SCHEMA.select("id");
    return FileHelpers.writeDeleteFile(
        table,
        newFile(partition),
        partition,
        Collections.singletonList(GenericRecord.create(idSchema).copy("id", id)),
        idSchema);
  }

  private DeleteFile writePositionDelete(DataFile... files) throws Exception {
    List<Pair<CharSequence, Long>> positions = new ArrayList<>();
    for (DataFile file : files) {
      positions.add(Pair.of(file.path(), 0L));
    }
    positions.sort(Comparator.comparing(position -> position.first().toString()));
    return FileHelpers.writeDeleteFile(table, newFile(UNPARTITIONED), UNPARTITIONED, positions)
        .first();
  }

  private void commitDelete(DeleteFile file) {
    table.newRowDelta().addDeletes(file).commit();
  }

  private OutputFile newFile(StructLike partition) {
    return OutputFileFactory.builderFor(table, nextFileId++, 1)
        .format(FileFormat.PARQUET)
        .build()
        .newOutputFile(partition)
        .encryptingOutputFile();
  }

  private Record row(int id, int p) {
    GenericRecord record = GenericRecord.create(SCHEMA);
    record.setField("id", id);
    record.setField("p", p);
    return record;
  }

  private Set<String> liveDeleteFiles() throws Exception {
    table.refresh();
    Set<String> paths = new HashSet<>();
    try (CloseableIterable<FileScanTask> tasks = table.newScan().planFiles()) {
      for (FileScanTask task : tasks) {
        task.deletes().forEach(delete -> paths.add(delete.path().toString()));
      }
    }
    assertEquals(
        String.valueOf(paths.size()),
        table.currentSnapshot().summary().get("total-delete-files"),
        "Found dangling delete files");
    return paths;
  }

  private List<String> readRows() throws Exception {
    List<String> rows = new ArrayList<>();
    try (CloseableIterable<Record> records = IcebergGenerics.read(table).build()) {
      for (Record record : records) {
        rows.add(record.getField("id") + ":" + record.getField("p"));
      }
    }
    Collections.sort(rows);
    return rows;
  }
}
