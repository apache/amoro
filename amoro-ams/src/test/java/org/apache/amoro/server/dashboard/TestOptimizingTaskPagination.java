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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.TableFormat;
import org.apache.amoro.api.TableIdentifier;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.server.catalog.CatalogManager;
import org.apache.amoro.server.catalog.ServerCatalog;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.SqlSessionFactoryProvider;
import org.apache.amoro.server.persistence.mapper.OptimizingProcessMapper;
import org.apache.amoro.server.table.DerbyPersistence;
import org.apache.amoro.server.table.TableManager;
import org.apache.amoro.table.descriptor.OptimizingTaskInfo;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

class TestOptimizingTaskPagination extends PersistentBase {
  private static final long TABLE_ID = 4640;
  private static final long PROCESS_ID = 46401;

  @SuppressWarnings("unused")
  private final DerbyPersistence persistence = new DerbyPersistence();

  @AfterEach
  void deleteTasks() {
    doAs(
        OptimizingProcessMapper.class,
        mapper -> mapper.deleteTaskRuntimesBefore(TABLE_ID, Long.MAX_VALUE));
  }

  @ParameterizedTest
  @MethodSource("formats")
  void pagesTaskDetailsAtTheDatabase(TableFormat format) throws SQLException {
    insertTask(PROCESS_ID, 5, "{}");
    insertTask(PROCESS_ID, 1, "{}");
    insertTask(PROCESS_ID, 3, "{}");
    // An eagerly read off-page row would fail the metrics JSON type handler.
    insertTask(PROCESS_ID, 7, "invalid metrics JSON");
    insertTask(PROCESS_ID + 1, 2, "{}");

    AmoroTable<?> table = mock(AmoroTable.class);
    when(table.format()).thenReturn(format);
    CatalogManager catalogs = mock(CatalogManager.class);
    ServerCatalog catalog = mock(ServerCatalog.class);
    when(catalogs.getServerCatalog("catalog")).thenReturn(catalog);
    doReturn(table).when(catalog).loadTable("db", "table");
    ServerTableDescriptor descriptor =
        new ServerTableDescriptor(catalogs, mock(TableManager.class), new Configurations());
    TableIdentifier tableId = new TableIdentifier("catalog", "db", "table");
    String processId = String.valueOf(PROCESS_ID);

    Pair<List<OptimizingTaskInfo>, Integer> first =
        descriptor.getOptimizingProcessTaskInfos(tableId, processId, 2, 0);
    assertEquals(4, first.getRight());
    assertEquals(
        List.of(1, 3),
        first.getLeft().stream().map(OptimizingTaskInfo::getTaskId).collect(Collectors.toList()));

    Pair<List<OptimizingTaskInfo>, Integer> second =
        descriptor.getOptimizingProcessTaskInfos(tableId, processId, 1, 2);
    assertEquals(4, second.getRight());
    assertEquals(1, second.getLeft().size());
    OptimizingTaskInfo task = second.getLeft().get(0);
    assertEquals(5, task.getTaskId());
    assertEquals(processId, task.getProcessId());
    assertEquals("test", task.getProperties().get("source"));

    Pair<List<OptimizingTaskInfo>, Integer> beyondEnd =
        descriptor.getOptimizingProcessTaskInfos(tableId, processId, 2, 4);
    assertEquals(4, beyondEnd.getRight());
    assertTrue(beyondEnd.getLeft().isEmpty());

    Pair<List<OptimizingTaskInfo>, Integer> empty =
        descriptor.getOptimizingProcessTaskInfos(tableId, String.valueOf(PROCESS_ID + 2), 2, 0);
    assertEquals(0, empty.getRight());
    assertTrue(empty.getLeft().isEmpty());
  }

  private static Stream<TableFormat> formats() {
    return Stream.of(TableFormat.ICEBERG, TableFormat.MIXED_ICEBERG, TableFormat.MIXED_HIVE);
  }

  private void insertTask(long processId, int taskId, String metrics) throws SQLException {
    try (SqlSession session = SqlSessionFactoryProvider.getInstance().get().openSession(true);
        PreparedStatement statement =
            session
                .getConnection()
                .prepareStatement(
                    "INSERT INTO task_runtime (process_id, task_id, table_id, status, metrics_summary, properties) "
                        + "VALUES (?, ?, ?, 'SUCCESS', ?, ?)")) {
      statement.setLong(1, processId);
      statement.setInt(2, taskId);
      statement.setLong(3, TABLE_ID);
      statement.setString(4, metrics);
      statement.setString(5, "{\"source\":\"test\"}");
      statement.executeUpdate();
    }
  }
}
