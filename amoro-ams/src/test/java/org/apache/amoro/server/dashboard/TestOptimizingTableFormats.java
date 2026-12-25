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

package org.apache.amoro.server.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.javalin.http.Context;
import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.metrics.MetricRegistry;
import org.apache.amoro.server.catalog.CatalogManager;
import org.apache.amoro.server.dashboard.controller.TableController;
import org.apache.amoro.server.dashboard.model.TableOptimizingInfo;
import org.apache.amoro.server.optimizing.OptimizingStatus;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.TableRuntimeMeta;
import org.apache.amoro.server.persistence.mapper.TableMetaMapper;
import org.apache.amoro.server.persistence.mapper.TableRuntimeMapper;
import org.apache.amoro.server.resource.DefaultOptimizerManager;
import org.apache.amoro.server.table.DefaultTableManager;
import org.apache.amoro.server.table.DerbyPersistence;
import org.apache.amoro.server.table.TableOptimizingMetrics;
import org.apache.amoro.table.TableSummary;
import org.apache.amoro.table.descriptor.ServerTableMeta;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

class TestOptimizingTableFormats extends PersistentBase {
  private static final String GROUP = "mixed_format_group";

  private final DerbyPersistence persistence = new DerbyPersistence();
  private final List<Long> tableIds = new ArrayList<>();
  private final CatalogManager catalogs = mock(CatalogManager.class);
  private final DefaultTableManager tables =
      new DefaultTableManager(new Configurations(), catalogs);

  @AfterEach
  void clearTables() {
    tableIds.forEach(persistence::clearTable);
  }

  @Test
  void onlySelfOptimizingTablesCountTowardsGroupPages() {
    addRuntime(TableFormat.PAIMON, OptimizingStatus.IDLE);
    addRuntime(TableFormat.HUDI, OptimizingStatus.IDLE);
    addRuntime(TableFormat.ICEBERG, OptimizingStatus.PENDING);
    addRuntime(TableFormat.MIXED_ICEBERG, OptimizingStatus.PLANNING);
    addRuntime(TableFormat.MIXED_HIVE, OptimizingStatus.IDLE);

    Pair<List<TableOptimizingInfo>, Integer> first =
        tables.queryTableOptimizingInfo(GROUP, null, null, null, 2, 0);
    assertEquals(3, first.getRight());
    assertEquals(
        TableFormat.MIXED_ICEBERG, first.getLeft().get(0).getTableIdentifier().getFormat());
    assertEquals(TableFormat.ICEBERG, first.getLeft().get(1).getTableIdentifier().getFormat());
    Pair<List<TableOptimizingInfo>, Integer> second =
        tables.queryTableOptimizingInfo(GROUP, null, null, null, 2, 2);
    assertEquals(3, second.getRight());
    assertEquals(1, second.getLeft().size());
    assertEquals(TableFormat.MIXED_HIVE, second.getLeft().get(0).getTableIdentifier().getFormat());

    Pair<List<TableOptimizingInfo>, Integer> idle =
        tables.queryTableOptimizingInfo(
            null, "format_db", null, List.of(OptimizingStatus.IDLE.getCode()), 10, 0);
    assertEquals(1, idle.getRight());
  }

  @Test
  void maintenanceAloneDoesNotBindAnOptimizerGroup() {
    DefaultOptimizerManager optimizers =
        new DefaultOptimizerManager(new Configurations(), catalogs);
    addRuntime(TableFormat.PAIMON, OptimizingStatus.IDLE);
    assertTrue(optimizers.canDeleteResourceGroup(GROUP));
    addRuntime(TableFormat.ICEBERG, OptimizingStatus.IDLE);
    assertFalse(optimizers.canDeleteResourceGroup(GROUP));
  }

  @Test
  void overviewKeepsAllTablesAndOnlyCountsSelfOptimizingStatuses() {
    OverviewManager overview = new OverviewManager(10, Duration.ZERO);
    overview.refresh();
    int count = overview.getTotalTableCount();
    long size = overview.getTotalDataSize();
    long idle = overview.getOptimizingStatus().get(OverviewManager.STATUS_IDLE);

    addRuntime(TableFormat.ICEBERG, OptimizingStatus.IDLE);
    addRuntime(TableFormat.PAIMON, OptimizingStatus.IDLE);
    addRuntime(TableFormat.HUDI, OptimizingStatus.IDLE);
    overview.refresh();
    assertEquals(count + 3, overview.getTotalTableCount());
    assertEquals(size + 300, overview.getTotalDataSize());
    assertEquals(idle + 1, overview.getOptimizingStatus().get(OverviewManager.STATUS_IDLE));
  }

  @Test
  void maintenanceRuntimeDoesNotPublishOptimizingMetrics() {
    MetricRegistry registry = new MetricRegistry();
    TableOptimizingMetrics metrics =
        new TableOptimizingMetrics(addRuntime(TableFormat.PAIMON, OptimizingStatus.IDLE), GROUP);
    metrics.register(registry);
    try {
      assertTrue(registry.getMetrics().isEmpty());
      metrics.optimizerGroupChanged("another_group");
      assertTrue(registry.getMetrics().isEmpty());
    } finally {
      metrics.unregister();
    }
  }

  @Test
  void tableDetailsDoNotReportIdleForMaintenanceOnlyTables() {
    assertNull(optimizingStatus(TableFormat.PAIMON));
    assertEquals("IDLE", optimizingStatus(TableFormat.ICEBERG));
  }

  private String optimizingStatus(TableFormat format) {
    ServerTableIdentifier id = addRuntime(format, OptimizingStatus.IDLE);
    ServerTableMeta meta = new ServerTableMeta();
    meta.setTableSummary(new org.apache.amoro.table.descriptor.TableSummary());
    ServerTableDescriptor descriptor = mock(ServerTableDescriptor.class);
    when(descriptor.getTableDetail(id.getIdentifier().buildTableIdentifier())).thenReturn(meta);
    when(catalogs.catalogExist(id.getCatalog())).thenReturn(true);
    Context ctx = mock(Context.class);
    when(ctx.pathParam("catalog")).thenReturn(id.getCatalog());
    when(ctx.pathParam("db")).thenReturn(id.getDatabase());
    when(ctx.pathParam("table")).thenReturn(id.getTableName());
    new TableController(catalogs, tables, descriptor, new Configurations()).getTableDetail(ctx);
    return meta.getTableSummary().getOptimizingStatus();
  }

  private ServerTableIdentifier addRuntime(TableFormat format, OptimizingStatus status) {
    ServerTableIdentifier id =
        ServerTableIdentifier.of("catalog", "format_db", format.name(), format);
    doAs(TableMetaMapper.class, mapper -> mapper.insertTable(id));
    tableIds.add(id.getId());
    TableRuntimeMeta meta = new TableRuntimeMeta();
    meta.setTableId(id.getId());
    meta.setGroupName(GROUP);
    meta.setStatusCode(status.getCode());
    TableSummary summary = new TableSummary();
    summary.setTotalFileSize(100);
    meta.setTableSummary(summary);
    doAs(TableRuntimeMapper.class, mapper -> mapper.insertRuntime(meta));
    return id;
  }
}
