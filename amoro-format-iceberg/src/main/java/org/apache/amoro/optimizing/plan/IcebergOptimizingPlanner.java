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

package org.apache.amoro.optimizing.plan;

import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.config.OptimizingConfig;
import org.apache.amoro.optimizing.RewriteFilesInput;
import org.apache.amoro.optimizing.RewriteStageTask;
import org.apache.amoro.optimizing.scan.IcebergTableFileScanHelper;
import org.apache.amoro.optimizing.scan.TableFileScanHelper;
import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;
import org.apache.amoro.shade.guava32.com.google.common.collect.Sets;
import org.apache.amoro.table.MixedTable;
import org.apache.amoro.table.TableSnapshot;
import org.apache.iceberg.ContentFile;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.SnapshotSummary;
import org.apache.iceberg.StructLike;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.util.Pair;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class IcebergOptimizingPlanner extends AbstractOptimizingPlanner {
  private final Expression partitionFilter;
  private Map<String, List<ContentFile<?>>> deletesByDataFile;

  public IcebergOptimizingPlanner(
      ServerTableIdentifier identifier,
      OptimizingConfig config,
      MixedTable table,
      TableSnapshot snapshot,
      Expression partitionFilter,
      long processId,
      double availableCore,
      long maxInputSizePerThread,
      long lastMinorOptimizingTime,
      long lastFullOptimizingTime,
      long lastMajorOptimizingTime) {
    super(
        identifier,
        config,
        table,
        snapshot,
        partitionFilter,
        processId,
        availableCore,
        maxInputSizePerThread,
        lastMinorOptimizingTime,
        lastFullOptimizingTime,
        lastMajorOptimizingTime);
    this.partitionFilter = partitionFilter;
  }

  @Override
  protected PartitionEvaluator buildEvaluator(Pair<Integer, StructLike> partition) {
    return new IcebergPartitionPlan(
        identifier,
        config,
        mixedTable,
        partition,
        planTime,
        lastMinorOptimizingTime,
        lastFullOptimizingTime,
        lastMajorOptimizingTime);
  }

  @Override
  protected List<RewriteStageTask> retainSharedDeleteFiles(List<RewriteStageTask> plannedTasks) {
    // Do not rely on the deletes of the planned tasks to skip this. The scan filter also prunes
    // delete files, so a planned data file can have deletes that its task does not know about.
    if (plannedTasks.isEmpty() || !mayShareDeleteFilesOutsidePlan() || !hasDeleteFiles()) {
      return plannedTasks;
    }

    Map<String, List<ContentFile<?>>> deletesByDataFile = deletesByDataFile();
    Set<String> plannedDataFiles =
        plannedTasks.stream()
            .flatMap(task -> Arrays.stream(task.getInput().dataFiles()))
            .map(file -> file.path().toString())
            .collect(Collectors.toSet());
    Set<String> retainedDeletes = Sets.newHashSet();
    deletesByDataFile.forEach(
        (dataFile, deletes) -> {
          if (!plannedDataFiles.contains(dataFile)) {
            deletes.forEach(delete -> retainedDeletes.add(delete.path().toString()));
          }
        });

    Set<String> skippedDataFiles = findFilesWithOnlyRetainedDeletes(plannedTasks, retainedDeletes);
    return plannedTasks.stream()
        .map(task -> rebuildTask(task, skippedDataFiles, retainedDeletes))
        .filter(Objects::nonNull)
        .collect(Collectors.toList());
  }

  /**
   * Converting deletes to position deletes does not rewrite the data file, so retained deletes
   * still apply to it afterwards. Skip the files that have no other deletes to convert, otherwise
   * they would be planned again and again. The deletes of a skipped file must be retained as well.
   */
  private Set<String> findFilesWithOnlyRetainedDeletes(
      List<RewriteStageTask> plannedTasks, Set<String> retainedDeletes) {
    Set<String> skippedDataFiles = Sets.newHashSet();
    boolean changed;
    do {
      changed = false;
      for (RewriteStageTask task : plannedTasks) {
        CommonPartitionEvaluator evaluator =
            ((AbstractPartitionPlan) partitionPlanMap.get(task.getPartition())).evaluator();
        for (DataFile file : task.getInput().rePosDeletedDataFiles()) {
          String path = file.path().toString();
          List<ContentFile<?>> deletes = deletesOf(path);
          List<ContentFile<?>> convertible =
              deletes.stream()
                  .filter(delete -> !retainedDeletes.contains(delete.path().toString()))
                  .collect(Collectors.toList());
          if (!skippedDataFiles.contains(path)
              && !evaluator.segmentShouldRewritePos(file, convertible)) {
            skippedDataFiles.add(path);
            deletes.forEach(delete -> retainedDeletes.add(delete.path().toString()));
            changed = true;
          }
        }
      }
    } while (changed);
    return skippedDataFiles;
  }

  /**
   * Partition plans only track the delete files of the data files they scanned. That is enough when
   * every planned partition is scanned completely and delete files never cross partitions. It is
   * not when self-optimizing.filter prunes files inside a partition, or when the table has several
   * specs: equality deletes written with an unpartitioned spec apply to all partitions, and the
   * filter built from pending partitions can prune files written with another spec.
   */
  private boolean mayShareDeleteFilesOutsidePlan() {
    boolean scannedWithConfigFilter =
        Expressions.alwaysTrue().equals(partitionFilter)
            && !Expressions.alwaysTrue().equals(getPartitionFilter());
    return scannedWithConfigFilter || mixedTable.asUnkeyedTable().specs().size() > 1;
  }

  private boolean hasDeleteFiles() {
    Map<String, String> summary =
        mixedTable.asUnkeyedTable().snapshot(currentSnapshot.snapshotId()).summary();
    // The total is optional, assume that there are delete files if it is missing.
    return !"0".equals(summary.get(SnapshotSummary.TOTAL_DELETE_FILES_PROP));
  }

  /** Delete files of every data file in the snapshot that has any, regardless of filters. */
  private Map<String, List<ContentFile<?>>> deletesByDataFile() {
    if (deletesByDataFile == null) {
      Map<String, List<ContentFile<?>>> deletes = Maps.newHashMap();
      try (CloseableIterable<TableFileScanHelper.FileScanResult> results =
          new IcebergTableFileScanHelper(mixedTable.asUnkeyedTable(), currentSnapshot.snapshotId())
              .scan()) {
        for (TableFileScanHelper.FileScanResult result : results) {
          if (!result.deleteFiles().isEmpty()) {
            deletes.put(result.file().path().toString(), result.deleteFiles());
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      deletesByDataFile = deletes;
    }
    return deletesByDataFile;
  }

  private List<ContentFile<?>> deletesOf(String dataFile) {
    return deletesByDataFile().getOrDefault(dataFile, Collections.emptyList());
  }

  /** Returns null if the remaining files do not need optimizing. */
  private RewriteStageTask rebuildTask(
      RewriteStageTask task, Set<String> skippedDataFiles, Set<String> retainedDeletes) {
    RewriteFilesInput input = task.getInput();
    DataFile[] rePosDeletedDataFiles =
        Arrays.stream(input.rePosDeletedDataFiles())
            .filter(file -> !skippedDataFiles.contains(file.path().toString()))
            .toArray(DataFile[]::new);
    // Only keep the deletes of the remaining data files.
    Map<String, ContentFile<?>> readOnlyDeletes = Maps.newHashMap();
    Map<String, ContentFile<?>> rewrittenDeletes = Maps.newHashMap();
    Stream.concat(Arrays.stream(input.rewrittenDataFiles()), Arrays.stream(rePosDeletedDataFiles))
        .flatMap(file -> deletesOf(file.path().toString()).stream())
        .forEach(
            delete -> {
              String path = delete.path().toString();
              (retainedDeletes.contains(path) ? readOnlyDeletes : rewrittenDeletes)
                  .put(path, delete);
            });
    if (input.rewrittenDataFiles().length + rePosDeletedDataFiles.length <= 1
        && readOnlyDeletes.isEmpty()
        && rewrittenDeletes.isEmpty()) {
      return null;
    }
    RewriteFilesInput newInput =
        new RewriteFilesInput(
            input.rewrittenDataFiles(),
            rePosDeletedDataFiles,
            readOnlyDeletes.values().toArray(new ContentFile[0]),
            rewrittenDeletes.values().toArray(new ContentFile[0]),
            input.getTable());
    return new RewriteStageTask(
        identifier.getId(), task.getPartition(), newInput, task.getProperties());
  }
}
