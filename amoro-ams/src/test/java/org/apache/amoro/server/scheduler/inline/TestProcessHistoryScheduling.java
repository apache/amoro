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

package org.apache.amoro.server.scheduler.inline;

import org.apache.amoro.Action;
import org.apache.amoro.IcebergActions;
import org.apache.amoro.PaimonActions;
import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableRuntime;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.process.ProcessFactory;
import org.apache.amoro.process.ProcessStatus;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.mapper.TableMetaMapper;
import org.apache.amoro.server.persistence.mapper.TableProcessMapper;
import org.apache.amoro.server.process.ActionCoordinatorScheduler;
import org.apache.amoro.server.table.DefaultTableRuntimeFactory;
import org.apache.amoro.server.table.DerbyPersistence;
import org.apache.amoro.server.table.TableService;
import org.apache.amoro.server.utils.SnowflakeIdGenerator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class TestProcessHistoryScheduling extends PersistentBase {
  private static final Map<TableFormat, Set<Action>> HISTORY_ACTIONS =
      Map.of(TableFormat.PAIMON, Set.of(PaimonActions.EXPIRE_SNAPSHOTS));

  private final DerbyPersistence persistence = new DerbyPersistence();
  private int sequence;

  @Test
  void onlyRegisteredActionsThatOptInAreScheduled() {
    Action snapshots = PaimonActions.EXPIRE_SNAPSHOTS;
    Action custom = Action.register("custom-compaction");
    Action orphanFiles = IcebergActions.CLEAN_ORPHAN;
    ProcessFactory existing = Mockito.mock(ProcessFactory.class, Mockito.CALLS_REAL_METHODS);
    Mockito.when(existing.supportedActions())
        .thenReturn(
            Map.of(TableFormat.PAIMON, Set.of(snapshots), TableFormat.HUDI, Set.of(custom)));
    ProcessFactory optedIn = Mockito.mock(ProcessFactory.class, Mockito.CALLS_REAL_METHODS);
    Mockito.when(optedIn.supportedActions())
        .thenReturn(Map.of(TableFormat.HUDI, Set.of(snapshots, orphanFiles)));
    Mockito.when(optedIn.supportsProcessHistoryExpiration(TableFormat.HUDI, snapshots))
        .thenReturn(true);
    Mockito.when(optedIn.supportsProcessHistoryExpiration(TableFormat.HUDI, orphanFiles))
        .thenReturn(true);

    DefaultTableRuntimeFactory runtimes = new DefaultTableRuntimeFactory();
    runtimes.initialize(List.of(existing, optedIn));
    Map<TableFormat, Set<Action>> actions = runtimes.historyExpirationActions();
    Assertions.assertEquals(Map.of(TableFormat.HUDI, Set.of(snapshots, orphanFiles)), actions);
    ServerTableIdentifier table =
        ServerTableIdentifier.of("catalog", "db", "plugin_history", TableFormat.HUDI);
    InlineTableExecutors executors = new InlineTableExecutors();
    executors.setup(Mockito.mock(TableService.class), new Configurations(), actions);
    ProcessDataExpiringExecutor executor = executors.getProcessDataExpiringExecutor();
    try {
      Assertions.assertFalse(executor.formatSupported(TableFormat.PAIMON));
      Assertions.assertTrue(executor.formatSupported(TableFormat.HUDI));
      doAs(TableMetaMapper.class, mapper -> mapper.insertTable(table));
      long first = insert(table.getId(), ProcessStatus.SUCCESS, 10, 0, snapshots.getName());
      long second = insert(table.getId(), ProcessStatus.SUCCESS, 10, 0, orphanFiles.getName());
      long keep = insert(table.getId(), ProcessStatus.SUCCESS, 10, 0, custom.getName());
      executor.execute(runtimeFor(table));
      Assertions.assertNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(first)));
      Assertions.assertNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(second)));
      Assertions.assertNotNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(keep)));
    } finally {
      executor.dispose();
      executors.getBlockerExpiringExecutor().dispose();
      executors.getOptimizingCommitExecutor().dispose();
      executors.getTableRefreshingExecutor().dispose();
      persistence.clearTable(table.getId());
    }
    runtimes.initialize(List.of(existing));
    Assertions.assertTrue(runtimes.historyExpirationActions().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"ICEBERG", "MIXED_ICEBERG", "MIXED_HIVE"})
  void existingOptimizingRetentionTakesPrecedence(String name) {
    TableFormat format = TableFormat.valueOf(name);
    ServerTableIdentifier table = ServerTableIdentifier.of("catalog", "db", "history", format);
    ProcessDataExpiringExecutor executor =
        new ProcessDataExpiringExecutor(
            Mockito.mock(TableService.class),
            Duration.ofDays(1),
            Duration.ofHours(1),
            Duration.ofDays(7),
            Map.of(format, Set.of(IcebergActions.EXPIRE_SNAPSHOTS)));
    try {
      doAs(TableMetaMapper.class, mapper -> mapper.insertTable(table));
      long expired = insert(table.getId(), ProcessStatus.SUCCESS, 2, 0);
      executor.execute(runtimeFor(table));
      Assertions.assertNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(expired)));
    } finally {
      executor.dispose();
      persistence.clearTable(table.getId());
    }
  }

  @ParameterizedTest(name = "{0}, startup={1}, optimizingDays={2}, historyDays={3}")
  @CsvSource({
    "PAIMON,true,30,7",
    "PAIMON,false,30,7",
    "PAIMON,true,1,7",
    "PAIMON,false,1,7",
    "PAIMON,true,7,7",
    "PAIMON,false,30,14",
    "PAIMON,true,30,2",
    "ICEBERG,true,30,7",
    "ICEBERG,false,30,7"
  })
  void schedulesHistoryCleanup(String format, boolean startup, int optimizingDays, int historyDays)
      throws InterruptedException {
    ServerTableIdentifier table =
        ServerTableIdentifier.of("catalog", "db", "history", TableFormat.valueOf(format));
    TableRuntime runtime = runtimeFor(table);
    TableService tables = Mockito.mock(TableService.class);
    CountDownLatch completed = new CountDownLatch(1);
    ProcessDataExpiringExecutor executor =
        new ProcessDataExpiringExecutor(
            tables,
            Duration.ofDays(optimizingDays),
            Duration.ofHours(1),
            Duration.ofDays(historyDays),
            HISTORY_ACTIONS) {
          @Override
          protected long getStartDelay() {
            return 0;
          }

          @Override
          protected void execute(TableRuntime runtime) {
            super.execute(runtime);
            completed.countDown();
          }
        };
    try {
      doAs(TableMetaMapper.class, mapper -> mapper.insertTable(table));
      // Stop rescheduling after the first sweep.
      Mockito.when(tables.contains(table.getId())).thenAnswer(call -> completed.getCount() > 0);
      long expired = insert(table.getId(), ProcessStatus.SUCCESS, historyDays + 1, 0);
      long active = insert(table.getId(), ProcessStatus.RUNNING, historyDays + 2, 0);
      long recent = insert(table.getId(), ProcessStatus.SUCCESS, historyDays - 1, 0);

      executor.initialize(startup ? List.of(runtime) : List.of());
      if (!startup) {
        executor.fireTableAdded(null, runtime);
      }
      Assertions.assertTrue(completed.await(10, TimeUnit.SECONDS), "History cleanup did not run");
      Assertions.assertNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(expired)));
      Assertions.assertNotNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(active)));
      Assertions.assertNotNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(recent)));
    } finally {
      executor.dispose();
      persistence.clearTable(table.getId());
    }
  }

  @Test
  void paimonOnlyDeletesTerminalProcessesEvenBeyondOptimizingRetention() {
    ServerTableIdentifier table =
        ServerTableIdentifier.of("catalog", "db", "history", TableFormat.PAIMON);
    ServerTableIdentifier other =
        ServerTableIdentifier.of("catalog", "db", "other_history", TableFormat.ICEBERG);
    ProcessDataExpiringExecutor executor =
        new ProcessDataExpiringExecutor(
            Mockito.mock(TableService.class),
            Duration.ofDays(30),
            Duration.ofHours(1),
            Duration.ofDays(7),
            HISTORY_ACTIONS);
    try {
      doAs(TableMetaMapper.class, mapper -> mapper.insertTable(table));
      doAs(TableMetaMapper.class, mapper -> mapper.insertTable(other));
      long id = table.getId();
      int maxRetries = ActionCoordinatorScheduler.PROCESS_MAX_RETRY_NUMBER;
      long otherFailure = insert(other.getId(), ProcessStatus.FAILED, 35, maxRetries);
      long otherAction = insert(id, ProcessStatus.SUCCESS, 35, 0, "CUSTOM-COMPACTION");
      List<Long> active =
          List.of(
              insert(id, ProcessStatus.UNKNOWN, 10, 0),
              insert(id, ProcessStatus.PENDING, 31, 0),
              insert(id, ProcessStatus.SUBMITTED, 32, 0),
              insert(id, ProcessStatus.RUNNING, 33, 0),
              insert(id, ProcessStatus.CANCELING, 34, 0),
              insert(id, ProcessStatus.FAILED, 11, maxRetries - 1));
      List<Long> terminal =
          List.of(
              insert(id, ProcessStatus.SUCCESS, 12, 0),
              insert(id, ProcessStatus.CANCELED, 13, 0),
              insert(id, ProcessStatus.CLOSED, 14, 0),
              insert(id, ProcessStatus.KILLED, 15, 0),
              insert(id, ProcessStatus.FAILED, 16, maxRetries));

      executor.execute(runtimeFor(table));
      Assertions.assertNotNull(
          getAs(TableProcessMapper.class, m -> m.getProcessMeta(otherAction)),
          "Cleanup must preserve another plugin's action on the same table");
      Assertions.assertNotNull(
          getAs(TableProcessMapper.class, m -> m.getProcessMeta(otherFailure)));
      for (long processId : active) {
        Assertions.assertNotNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(processId)));
      }
      for (long processId : terminal) {
        Assertions.assertNull(getAs(TableProcessMapper.class, m -> m.getProcessMeta(processId)));
      }
    } finally {
      executor.dispose();
      persistence.clearTable(table.getId());
      persistence.clearTable(other.getId());
    }
  }

  private TableRuntime runtimeFor(ServerTableIdentifier table) {
    TableRuntime runtime = Mockito.mock(TableRuntime.class);
    Mockito.when(runtime.getTableIdentifier()).thenReturn(table);
    Mockito.when(runtime.getFormat()).thenReturn(table.getFormat());
    return runtime;
  }

  private long insert(long tableId, ProcessStatus status, int ageDays, int retryNumber) {
    return insert(tableId, status, ageDays, retryNumber, PaimonActions.EXPIRE_SNAPSHOTS.getName());
  }

  private long insert(
      long tableId, ProcessStatus status, int ageDays, int retryNumber, String processType) {
    long time = System.currentTimeMillis() - Duration.ofDays(ageDays).toMillis();
    long id = SnowflakeIdGenerator.getMinSnowflakeId(time) + ++sequence;
    doAs(
        TableProcessMapper.class,
        mapper ->
            mapper.insertProcess(
                tableId,
                id,
                "",
                status,
                processType,
                "default",
                "local",
                retryNumber,
                time,
                Map.of(),
                Map.of()));
    return id;
  }
}
