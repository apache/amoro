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

package org.apache.amoro.server.table;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.api.BlockableOperation;
import org.apache.amoro.config.OptimizingConfig;
import org.apache.amoro.config.TableConfiguration;
import org.apache.amoro.iceberg.Constants;
import org.apache.amoro.metrics.MetricRegistry;
import org.apache.amoro.optimizing.OptimizingType;
import org.apache.amoro.optimizing.TableRuntimeOptimizingState;
import org.apache.amoro.optimizing.plan.AbstractOptimizingEvaluator;
import org.apache.amoro.process.ProcessStatus;
import org.apache.amoro.server.AmoroServiceConstants;
import org.apache.amoro.server.optimizing.OptimizingProcess;
import org.apache.amoro.server.optimizing.OptimizingStatus;
import org.apache.amoro.server.optimizing.TaskRuntime;
import org.apache.amoro.server.persistence.mapper.OptimizerMapper;
import org.apache.amoro.server.persistence.mapper.OptimizingProcessMapper;
import org.apache.amoro.server.persistence.mapper.TableBlockerMapper;
import org.apache.amoro.server.resource.OptimizerInstance;
import org.apache.amoro.server.table.blocker.TableBlocker;
import org.apache.amoro.server.table.cleanup.TableRuntimeCleanupState;
import org.apache.amoro.server.utils.IcebergTableUtil;
import org.apache.amoro.server.utils.SnowflakeIdGenerator;
import org.apache.amoro.shade.guava32.com.google.common.collect.Lists;
import org.apache.amoro.table.BaseTable;
import org.apache.amoro.table.ChangeTable;
import org.apache.amoro.table.MixedTable;
import org.apache.amoro.table.StateKey;
import org.apache.amoro.table.TableRuntimeStore;
import org.apache.amoro.table.TableSnapshotSummary;
import org.apache.amoro.table.TableSummaryProvider;
import org.apache.amoro.table.UnkeyedTable;
import org.apache.iceberg.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/** Default table runtime implementation. */
public class DefaultTableRuntime extends AbstractTableRuntime {

  private static final Logger LOG = LoggerFactory.getLogger(DefaultTableRuntime.class);

  private static final StateKey<TableRuntimeOptimizingState> OPTIMIZING_STATE_KEY =
      StateKey.stateKey("optimizing_state")
          .jsonType(TableRuntimeOptimizingState.class)
          .defaultValue(new TableRuntimeOptimizingState());

  private static final StateKey<AbstractOptimizingEvaluator.PendingInput> PENDING_INPUT_KEY =
      StateKey.stateKey("pending_input")
          .jsonType(AbstractOptimizingEvaluator.PendingInput.class)
          .defaultValue(new AbstractOptimizingEvaluator.PendingInput());

  public static final StateKey<TableRuntimeCleanupState> CLEANUP_STATE_KEY =
      StateKey.stateKey("cleanup_state")
          .jsonType(TableRuntimeCleanupState.class)
          .defaultValue(new TableRuntimeCleanupState());

  private static final StateKey<Long> PROCESS_ID_KEY =
      StateKey.stateKey("process_id").longType().defaultValue(0L);

  public static final List<StateKey<?>> REQUIRED_STATES =
      Lists.newArrayList(
          OPTIMIZING_STATE_KEY, PENDING_INPUT_KEY, PROCESS_ID_KEY, CLEANUP_STATE_KEY);
  private final TableOptimizingMetrics optimizingMetrics;
  private final TableOrphanFilesCleaningMetrics orphanFilesCleaningMetrics;
  private final TableSummaryMetrics tableSummaryMetrics;
  private final TableSummaryProvider summaryProvider;
  private volatile long lastPlanTime;
  private volatile long latestRefreshInterval = AmoroServiceConstants.INVALID_TIME;
  private volatile boolean latestEvaluatedNeedOptimizing = true;
  private volatile OptimizingProcess optimizingProcess;
  private final List<TaskRuntime.TaskQuota> taskQuotas = new CopyOnWriteArrayList<>();

  private final Supplier<AmoroTable<?>> loader;

  public DefaultTableRuntime(TableRuntimeStore store, Supplier<AmoroTable<?>> loader) {
    super(store);
    this.optimizingMetrics =
        new TableOptimizingMetrics(store.getTableIdentifier(), store.getGroupName());
    if (store instanceof DefaultTableRuntimeStore) {
      DefaultTableRuntimeStore runtimeStore = (DefaultTableRuntimeStore) store;
      OptimizingStatus initialStatus = OptimizingStatus.ofCode(runtimeStore.getStatusCode());
      if (initialStatus != null) {
        this.optimizingMetrics.statusChanged(initialStatus, runtimeStore.getStatusCodeUpdateTime());
      }
    }
    this.orphanFilesCleaningMetrics =
        new TableOrphanFilesCleaningMetrics(store.getTableIdentifier());
    this.tableSummaryMetrics = new TableSummaryMetrics(store.getTableIdentifier());
    this.summaryProvider = TableSummaryProviders.get(store.getTableIdentifier().getFormat());
    this.loader = loader;
  }

  public void recover(OptimizingProcess optimizingProcess) {
    if (!Objects.equals(optimizingProcess.getProcessId(), getProcessId())) {
      throw new IllegalStateException("Table runtime and processing are not matched!");
    }
    this.optimizingProcess = optimizingProcess;
    if (this.optimizingProcess.getStatus() == ProcessStatus.SUCCESS) {
      completeProcess(true);
    }
  }

  @Override
  public void registerMetric(MetricRegistry metricRegistry) {
    // TODO: extract method to interface.
    this.optimizingMetrics.register(metricRegistry);
    this.orphanFilesCleaningMetrics.register(metricRegistry);
    this.tableSummaryMetrics.register(metricRegistry);
  }

  public TableOrphanFilesCleaningMetrics getOrphanFilesCleaningMetrics() {
    return orphanFilesCleaningMetrics;
  }

  public long getCurrentSnapshotId() {
    return store().getState(OPTIMIZING_STATE_KEY).getCurrentSnapshotId();
  }

  public long getCurrentChangeSnapshotId() {
    return store().getState(OPTIMIZING_STATE_KEY).getCurrentChangeSnapshotId();
  }

  public long getLastPlanTime() {
    return lastPlanTime;
  }

  public void setLastPlanTime(long lastPlanTime) {
    this.lastPlanTime = lastPlanTime;
  }

  public long getLatestRefreshInterval() {
    return latestRefreshInterval;
  }

  public void setLatestRefreshInterval(long latestRefreshInterval) {
    this.latestRefreshInterval = latestRefreshInterval;
  }

  public boolean getLatestEvaluatedNeedOptimizing() {
    return this.latestEvaluatedNeedOptimizing;
  }

  public void setLatestEvaluatedNeedOptimizing(boolean latestEvaluatedNeedOptimizing) {
    this.latestEvaluatedNeedOptimizing = latestEvaluatedNeedOptimizing;
  }

  public OptimizingStatus getOptimizingStatus() {
    return OptimizingStatus.ofCode(getStatusCode());
  }

  /**
   * Notifies the optimizing metrics after a status-code update has been committed to the store.
   * Invoked from the store's status-change handler callback; no-op when the committed update didn't
   * actually change the status.
   *
   * @param originalStatus the status before the committed update.
   */
  void onStatusPersisted(OptimizingStatus originalStatus) {
    OptimizingStatus currentStatus = getOptimizingStatus();
    if (currentStatus == null || currentStatus == originalStatus) {
      return;
    }
    TableRuntimeStore store = store();
    long updateTime =
        store instanceof DefaultTableRuntimeStore
            ? ((DefaultTableRuntimeStore) store).getStatusCodeUpdateTime()
            : System.currentTimeMillis();
    optimizingMetrics.statusChanged(currentStatus, updateTime);
  }

  public long getLastMajorOptimizingTime() {
    return store().getState(OPTIMIZING_STATE_KEY).getLastMajorOptimizingTime();
  }

  public long getLastFullOptimizingTime() {
    return store().getState(OPTIMIZING_STATE_KEY).getLastFullOptimizingTime();
  }

  public long getLastMinorOptimizingTime() {
    return store().getState(OPTIMIZING_STATE_KEY).getLastMinorOptimizingTime();
  }

  public long getLastOptimizedChangeSnapshotId() {
    return store().getState(OPTIMIZING_STATE_KEY).getLastOptimizedChangeSnapshotId();
  }

  public long getLastOptimizedSnapshotId() {
    return store().getState(OPTIMIZING_STATE_KEY).getLastOptimizedSnapshotId();
  }

  public OptimizingConfig getOptimizingConfig() {
    return getTableConfiguration().getOptimizingConfig();
  }

  public AbstractOptimizingEvaluator.PendingInput getPendingInput() {
    return store().getState(PENDING_INPUT_KEY);
  }

  public long getProcessId() {
    return store().getState(PROCESS_ID_KEY);
  }

  public OptimizingProcess getOptimizingProcess() {
    return optimizingProcess;
  }

  public void addTaskQuota(TaskRuntime.TaskQuota taskQuota) {
    doAsIgnoreError(OptimizingProcessMapper.class, mapper -> mapper.insertTaskQuota(taskQuota));
    taskQuotas.add(taskQuota);
    long validTime = System.currentTimeMillis() - AmoroServiceConstants.QUOTA_LOOK_BACK_TIME;
    this.taskQuotas.removeIf(task -> task.checkExpired(validTime));
  }

  /**
   * TODO: this is not final solution
   *
   * @param startTimeMills
   */
  public void resetTaskQuotas(long startTimeMills) {
    store()
        .synchronizedInvoke(
            () -> {
              long minProcessId = SnowflakeIdGenerator.getMinSnowflakeId(startTimeMills);
              taskQuotas.clear();
              taskQuotas.addAll(
                  getAs(
                      OptimizingProcessMapper.class,
                      mapper ->
                          mapper.selectTaskQuotasByTime(
                              getTableIdentifier().getId(), minProcessId)));
            });
  }

  public double calculateQuotaOccupy() {
    double targetQuota = getOptimizingConfig().getTargetQuota();
    // Guard against a non-positive target quota (misconfigured property): a zero limit would
    // turn the weight into Infinity/NaN and corrupt quota-based sorting.
    int targetQuotaLimit =
        targetQuota > 1
            ? (int) targetQuota
            : (int) Math.max(1, Math.ceil(targetQuota * getThreadCount()));
    return (double) getQuotaTime() / AmoroServiceConstants.QUOTA_LOOK_BACK_TIME / targetQuotaLimit;
  }

  public boolean isAllowPartialCommit() {
    return getOptimizingConfig().isAllowPartialCommit();
  }

  public void setPendingInput(AbstractOptimizingEvaluator.PendingInput pendingInput) {
    long pendingFileSize =
        pendingInput.getDataFileSize()
            + pendingInput.getEqualityDeleteBytes()
            + pendingInput.getPositionalDeleteBytes();
    int pendingFileCount =
        pendingInput.getDataFileCount()
            + pendingInput.getEqualityDeleteFileCount()
            + pendingInput.getPositionalDeleteFileCount();
    store()
        .begin()
        .updateState(PENDING_INPUT_KEY, i -> pendingInput)
        .updateStatusCode(
            code -> {
              if (code == OptimizingStatus.IDLE.getCode()) {
                LOG.info(
                    "{} status changed from idle to pending with pendingInput {}",
                    getTableIdentifier(),
                    pendingInput);
                return OptimizingStatus.PENDING.getCode();
              }
              return code;
            })
        .updateTableSummary(
            summary -> {
              summary.setTotalFileSize(pendingFileSize);
              summary.setTotalFileCount(pendingFileCount);
            })
        .commit();
  }

  public void setTableSummary(AbstractOptimizingEvaluator.PendingInput tableSummary) {
    store()
        .begin()
        .updateTableSummary(
            summary -> {
              summary.setHealthScore(tableSummary.getHealthScore());
              summary.setSmallFileScore(tableSummary.getSmallFileScore());
              summary.setEqualityDeleteScore(tableSummary.getEqualityDeleteScore());
              summary.setPositionalDeleteScore(tableSummary.getPositionalDeleteScore());
              summary.setTotalFileCount(tableSummary.getTotalFileCount());
              summary.setTotalFileSize(tableSummary.getTotalFileSize());
            })
        .commit();
    tableSummaryMetrics.refresh(tableSummary);
  }

  public boolean hasIndependentSummary() {
    return summaryProvider != null;
  }

  /** Collect outside the store transaction. Only publish successfully persisted file statistics. */
  public void refreshTableSummary(AmoroTable<?> table) throws IOException {
    TableSnapshotSummary previous = tableSummaryMetrics.getSnapshotSummary();
    Optional<TableSnapshotSummary> collected = summaryProvider.collect(table, previous);
    if (collected.isEmpty()) {
      return;
    }

    TableSnapshotSummary current = collected.get();
    store().syncFileStatistics(current.getFileCount(), current.getFileSize());
    // Expiring historical snapshots can change the count without a new data snapshot.
    tableSummaryMetrics.refreshSnapshotSummary(current);
  }

  public DefaultTableRuntime refresh(AmoroTable<?> table) {
    Map<String, String> tableConfig = table.properties();
    TableConfiguration newConfiguration = TableConfigurations.parseTableConfig(tableConfig);
    String newGroupName = newConfiguration.getOptimizingConfig().getOptimizerGroup();

    if (!Objects.equals(getGroupName(), newGroupName)) {
      if (optimizingProcess != null) {
        optimizingProcess.close(false);
      }
      this.optimizingMetrics.optimizerGroupChanged(getGroupName());
    }

    store()
        .begin()
        .updateTableConfig(
            config -> {
              config.clear();
              config.putAll(tableConfig);
            })
        .updateGroup(g -> newGroupName)
        .updateState(
            OPTIMIZING_STATE_KEY,
            s -> {
              refreshSnapshots(table, s);
              return s;
            })
        .commit();
    return this;
  }

  /** Clear disabled pending work without marking its snapshot as optimized. */
  public void resetDisabledPending() {
    store()
        .synchronizedInvoke(
            () -> {
              if (!getOptimizingConfig().isEnabled()
                  && getOptimizingStatus() == OptimizingStatus.PENDING
                  && (optimizingProcess == null
                      || optimizingProcess.getStatus() != ProcessStatus.RUNNING)) {
                store()
                    .begin()
                    .updateStatusCode(code -> OptimizingStatus.IDLE.getCode())
                    .updateState(
                        PENDING_INPUT_KEY, any -> new AbstractOptimizingEvaluator.PendingInput())
                    .commit();
                optimizingProcess = null;
              }
            });
  }

  public void beginPlanning() {
    store().begin().updateStatusCode(code -> OptimizingStatus.PLANNING.getCode()).commit();
  }

  public void planFailed() {
    store().begin().updateStatusCode(code -> OptimizingStatus.PENDING.getCode()).commit();
  }

  /** Stop scheduling unsupported metadata without marking its snapshot as optimized. */
  public void suspendUnsupportedOptimizing() {
    store()
        .begin()
        .updateStatusCode(code -> OptimizingStatus.IDLE.getCode())
        .updateState(PENDING_INPUT_KEY, any -> new AbstractOptimizingEvaluator.PendingInput())
        .commit();
  }

  public void beginProcess(OptimizingProcess optimizingProcess) {
    this.optimizingProcess = optimizingProcess;

    store()
        .begin()
        .updateState(PROCESS_ID_KEY, any -> optimizingProcess.getProcessId())
        .updateStatusCode(
            code ->
                OptimizingStatus.ofOptimizingType(optimizingProcess.getOptimizingType()).getCode())
        .updateState(PENDING_INPUT_KEY, any -> new AbstractOptimizingEvaluator.PendingInput())
        .commit();
  }

  public void completeProcess(boolean success) {
    OptimizingType processType = optimizingProcess.getOptimizingType();

    store()
        .begin()
        .updateState(
            OPTIMIZING_STATE_KEY,
            state -> {
              if (success) {
                state.setLastOptimizedSnapshotId(optimizingProcess.getTargetSnapshotId());
                state.setLastOptimizedChangeSnapshotId(
                    optimizingProcess.getTargetChangeSnapshotId());
              }
              if (processType == OptimizingType.MINOR) {
                state.setLastMinorOptimizingTime(optimizingProcess.getPlanTime());
              } else if (processType == OptimizingType.MAJOR) {
                state.setLastMajorOptimizingTime(optimizingProcess.getPlanTime());
              } else if (processType == OptimizingType.FULL) {
                state.setLastFullOptimizingTime(optimizingProcess.getPlanTime());
              }
              return state;
            })
        .updateStatusCode(code -> OptimizingStatus.IDLE.getCode())
        .commit();

    optimizingMetrics.processComplete(processType, success, optimizingProcess.getPlanTime());
    optimizingProcess = null;
  }

  /**
   * Resets the table to IDLE from any non-IDLE state. This is used both when planning determines
   * that optimization is unnecessary (from PLANNING state) and during startup recovery to reset
   * tables with unrecoverable processes (from any processing state).
   */
  public void completeEmptyProcess() {
    OptimizingStatus originalStatus = getOptimizingStatus();
    if (originalStatus == OptimizingStatus.IDLE) {
      return;
    }
    store()
        .begin()
        .updateStatusCode(code -> OptimizingStatus.IDLE.getCode())
        .updateState(
            OPTIMIZING_STATE_KEY,
            state -> {
              state.setLastOptimizedSnapshotId(state.getCurrentSnapshotId());
              state.setLastOptimizedChangeSnapshotId(state.getCurrentChangeSnapshotId());
              return state;
            })
        .updateState(PENDING_INPUT_KEY, any -> new AbstractOptimizingEvaluator.PendingInput())
        .commit();
    optimizingProcess = null;
  }

  public void optimizingNotNecessary() {
    if (getOptimizingStatus() == OptimizingStatus.IDLE) {
      store()
          .begin()
          .updateState(
              OPTIMIZING_STATE_KEY,
              state -> {
                state.setLastOptimizedSnapshotId(state.getCurrentSnapshotId());
                state.setLastOptimizedChangeSnapshotId(state.getCurrentChangeSnapshotId());
                return state;
              })
          .commit();
    }
  }

  public void beginCommitting() {
    store().begin().updateStatusCode(code -> OptimizingStatus.COMMITTING.getCode()).commit();
  }

  @Override
  public void unregisterMetric() {
    tableSummaryMetrics.unregister();
    orphanFilesCleaningMetrics.unregister();
    optimizingMetrics.unregister();
  }

  @Override
  public void dispose() {
    unregisterMetric();
    store()
        .synchronizedInvoke(
            () -> {
              Optional.ofNullable(optimizingProcess).ifPresent(process -> process.close(false));
            });
    super.dispose();
  }

  @Override
  public AmoroTable<?> loadTable() {
    return loader.get();
  }

  /**
   * Check if operation are blocked now.
   *
   * @param operation - operation to check
   * @return true if blocked
   */
  public boolean isBlocked(BlockableOperation operation) {
    List<TableBlocker> tableBlockers =
        getAs(
            TableBlockerMapper.class,
            mapper ->
                mapper.selectBlockers(
                    getTableIdentifier().getCatalog(),
                    getTableIdentifier().getDatabase(),
                    getTableIdentifier().getTableName(),
                    System.currentTimeMillis()));
    return TableBlocker.conflict(operation, tableBlockers);
  }

  private long getQuotaTime() {
    long calculatingEndTime = System.currentTimeMillis();
    long calculatingStartTime = calculatingEndTime - AmoroServiceConstants.QUOTA_LOOK_BACK_TIME;
    taskQuotas.removeIf(task -> task.checkExpired(calculatingStartTime));
    long finishedTaskQuotaTime =
        taskQuotas.stream()
            .mapToLong(taskQuota -> taskQuota.getQuotaTime(calculatingStartTime))
            .sum();
    return optimizingProcess == null
        ? finishedTaskQuotaTime
        : finishedTaskQuotaTime
            + optimizingProcess.getRunningQuotaTime(calculatingStartTime, calculatingEndTime);
  }

  private int getThreadCount() {
    List<OptimizerInstance> instances = getAs(OptimizerMapper.class, OptimizerMapper::selectAll);
    if (instances == null || instances.isEmpty()) {
      return 1;
    }
    String groupName = getGroupName();
    return Math.max(
        instances.stream()
            .filter(instance -> Objects.equals(groupName, instance.getGroupName()))
            .mapToInt(OptimizerInstance::getThreadCount)
            .sum(),
        1);
  }

  private boolean refreshSnapshots(AmoroTable<?> amoroTable, TableRuntimeOptimizingState state) {
    MixedTable table = (MixedTable) amoroTable.originalTable();
    tableSummaryMetrics.refreshSnapshots(table);
    long lastSnapshotId = state.getCurrentSnapshotId();
    if (table.isKeyedTable()) {
      long changeSnapshotId = state.getCurrentChangeSnapshotId();
      ChangeTable changeTable = table.asKeyedTable().changeTable();
      BaseTable baseTable = table.asKeyedTable().baseTable();

      long currentChangeSnapshotId = doRefreshSnapshots(changeTable);
      long currentSnapshotId = doRefreshSnapshots(baseTable);

      if (currentSnapshotId != lastSnapshotId || currentChangeSnapshotId != changeSnapshotId) {
        LOG.debug(
            "Refreshing table {} with base snapshot id {} and change snapshot id {}",
            getTableIdentifier(),
            currentSnapshotId,
            currentChangeSnapshotId);
        state.setCurrentChangeSnapshotId(currentChangeSnapshotId);
        state.setCurrentSnapshotId(currentSnapshotId);
        return true;
      }
    } else {
      long currentSnapshotId = doRefreshSnapshots((UnkeyedTable) table);
      if (currentSnapshotId != lastSnapshotId) {
        LOG.debug(
            "Refreshing table {} with base snapshot id {}",
            getTableIdentifier(),
            currentSnapshotId);
        state.setCurrentSnapshotId(currentSnapshotId);
        return true;
      }
    }
    return false;
  }

  private long doRefreshSnapshots(UnkeyedTable table) {
    long currentSnapshotId = Constants.INVALID_SNAPSHOT_ID;
    Snapshot currentSnapshot = IcebergTableUtil.getSnapshot(table, false);
    if (currentSnapshot != null) {
      currentSnapshotId = currentSnapshot.snapshotId();
    }

    optimizingMetrics.nonMaintainedSnapshotTime(currentSnapshot);
    optimizingMetrics.lastOptimizingSnapshotTime(
        IcebergTableUtil.findLatestOptimizingSnapshot(table).orElse(null));

    return currentSnapshotId;
  }
}
