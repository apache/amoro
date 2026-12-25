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

package org.apache.amoro.flink.table;

import static org.apache.flink.table.planner.factories.TestValuesTableFactory.registerData;

import org.apache.amoro.BasicTableTestHelper;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableTestHelper;
import org.apache.amoro.catalog.BasicCatalogTestHelper;
import org.apache.amoro.flink.FlinkTestBase;
import org.apache.amoro.flink.util.DataUtil;
import org.apache.amoro.flink.util.MixedFormatUtils;
import org.apache.amoro.flink.util.TestUtil;
import org.apache.amoro.table.KeyedTable;
import org.apache.amoro.table.TableIdentifier;
import org.apache.flink.api.common.JobStatus;
import org.apache.flink.runtime.testutils.CommonTestUtils;
import org.apache.flink.shaded.guava31.com.google.common.collect.Lists;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.TableResult;
import org.apache.flink.table.catalog.Column;
import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.planner.factories.TestValuesTableFactory;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.types.Row;
import org.apache.flink.types.RowKind;
import org.apache.flink.util.CloseableIterator;
import org.apache.iceberg.io.TaskWriter;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class TestJoin extends FlinkTestBase {

  public static final Logger LOG = LoggerFactory.getLogger(TestJoin.class);

  @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

  private static final String DB = TableTestHelper.TEST_DB_NAME;
  private static final String TABLE = "test_keyed";
  private static final TableIdentifier TABLE_ID =
      TableIdentifier.of(TableTestHelper.TEST_CATALOG_NAME, TableTestHelper.TEST_DB_NAME, TABLE);

  public TestJoin() {
    super(
        new BasicCatalogTestHelper(TableFormat.MIXED_ICEBERG),
        new BasicTableTestHelper(false, false));
  }

  @Before
  public void before() throws Exception {
    super.before();
    super.config();
  }

  @After
  public void after() {
    getMixedFormatCatalog().dropTable(TABLE_ID, true);
  }

  @Test
  public void testRightEmptyLookupJoin() throws Exception {
    getEnv().getCheckpointConfig().disableCheckpointing();
    List<Object[]> data = new LinkedList<>();
    data.add(new Object[] {RowKind.INSERT, 1000004L, "a", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 1000015L, "b", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 1000011L, "c", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 1000022L, "d", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 1000021L, "e", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 1000016L, "e", LocalDateTime.now()});
    String id = TestValuesTableFactory.registerData(DataUtil.toRowList(data));
    sql(
        "CREATE TABLE `user` (id bigint, name string, op_time timestamp(3), watermark for op_time as op_time) "
            + "with ("
            + " 'connector' = 'values',"
            + " 'bounded' = 'false',"
            + " 'data-id' = '"
            + id
            + "' "
            + " )");

    sql(String.format("CREATE CATALOG mixed_catalog WITH %s", toWithClause(props)));
    Map<String, String> tableProperties = new HashMap<>();
    String table = String.format("mixed_catalog.%s.%s", DB, TABLE);

    String sql =
        String.format(
            "CREATE TABLE IF NOT EXISTS %s ("
                + " info int, id bigint, name STRING"
                + ", PRIMARY KEY (id) NOT ENFORCED) WITH %s",
            table, toWithClause(tableProperties));
    sql(sql);

    sql("create table d (op_time timestamp(3), watermark for op_time as op_time) like %s", table);

    TableResult result =
        exec(
            "select u.name, u.id, dim.info, dim.name dname from `user` as u left join d "
                + "/*+OPTIONS('streaming'='true', 'dim-table.enabled'='true')*/ for system_time as of u.op_time as dim"
                + " on u.id = dim.id");

    CommonTestUtils.waitForJobStatus(
        result.getJobClient().get(), Lists.newArrayList(JobStatus.RUNNING));
    Set<Row> actual = new HashSet<>();
    try (CloseableIterator<Row> iterator = result.collect()) {
      for (Object[] datum : data) {
        Row row = iterator.next();
        actual.add(row);
      }
    }
    result.getJobClient().ifPresent(TestUtil::cancelJob);

    List<Object[]> expected = new LinkedList<>();
    expected.add(new Object[] {"a", 1000004L, null, null});
    expected.add(new Object[] {"b", 1000015L, null, null});
    expected.add(new Object[] {"c", 1000011L, null, null});
    expected.add(new Object[] {"d", 1000022L, null, null});
    expected.add(new Object[] {"e", 1000021L, null, null});
    expected.add(new Object[] {"e", 1000016L, null, null});
    Assert.assertEquals(DataUtil.toRowSet(expected), actual);
  }

  @Test
  public void testLookupJoin() throws Exception {
    getEnv().getCheckpointConfig().disableCheckpointing();
    List<Object[]> data = new LinkedList<>();
    data.add(new Object[] {RowKind.INSERT, 1L, "a", LocalDateTime.now().minusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 2L, "b", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 3L, "c", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 4L, "d", LocalDateTime.now().plusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 5L, "e", LocalDateTime.now().plusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 3L, "e", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 6L, "f", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 8L, "g", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 9L, "h", LocalDateTime.now()});
    String id = registerData(DataUtil.toRowList(data));
    sql(
        "CREATE TABLE `user` (id bigint, name string, op_time timestamp(3), watermark for op_time as op_time) "
            + "with ("
            + " 'connector' = 'values',"
            + " 'bounded' = 'false',"
            + " 'data-id' = '"
            + id
            + "' "
            + " )");

    sql(String.format("CREATE CATALOG mixed_catalog WITH %s", toWithClause(props)));
    Map<String, String> tableProperties = new HashMap<>();
    String table = String.format("mixed_catalog.%s.%s", DB, TABLE);

    String sql =
        String.format(
            "CREATE TABLE IF NOT EXISTS %s ("
                + " info int, id bigint, name STRING"
                + ", PRIMARY KEY (id) NOT ENFORCED) WITH %s",
            table, toWithClause(tableProperties));
    sql(sql);

    ResolvedSchema flinkSchema =
        ResolvedSchema.of(
            Column.physical("info", DataTypes.INT()),
            Column.physical("id", DataTypes.BIGINT()),
            Column.physical("name", DataTypes.STRING()));
    RowType rowType = (RowType) flinkSchema.toSourceRowDataType().getLogicalType();
    KeyedTable keyedTable =
        (KeyedTable)
            MixedFormatUtils.loadMixedTable(MixedFormatTableLoader.of(TABLE_ID, catalogBuilder));
    TaskWriter<RowData> taskWriter = createKeyedTaskWriter(keyedTable, rowType, true);
    List<RowData> baseData =
        new ArrayList<RowData>() {
          {
            add(GenericRowData.ofKind(RowKind.INSERT, 123, 1L, StringData.fromString("a")));
            add(GenericRowData.ofKind(RowKind.INSERT, 324, 2L, StringData.fromString("b")));
            add(GenericRowData.ofKind(RowKind.INSERT, 456, 3L, StringData.fromString("c")));
            add(GenericRowData.ofKind(RowKind.INSERT, 463, 4L, StringData.fromString("d")));
          }
        };
    for (RowData record : baseData) {
      taskWriter.write(record);
    }
    commit(keyedTable, taskWriter.complete(), true);

    writeChange(keyedTable, rowType);

    sql("create table d (op_time timestamp(3), watermark for op_time as op_time) like %s", table);

    TableResult result =
        exec(
            "select u.name, u.id, dim.info, dim.name dname from `user` as u left join d "
                + "/*+OPTIONS('streaming'='true', 'dim-table.enabled'='true')*/ for system_time as of u.op_time as dim"
                + " on u.id = dim.id");

    CommonTestUtils.waitForJobStatus(
        result.getJobClient().get(), Lists.newArrayList(JobStatus.RUNNING));
    Set<Row> actual = new HashSet<>();
    try (CloseableIterator<Row> iterator = result.collect()) {
      for (Object[] datum : data) {
        Row row = iterator.next();
        actual.add(row);
      }
    }
    result.getJobClient().ifPresent(TestUtil::cancelJob);

    List<Object[]> expected = new LinkedList<>();
    expected.add(new Object[] {"a", 1L, 123, "a"});
    expected.add(new Object[] {"b", 2L, 324, "b"});
    expected.add(new Object[] {"c", 3L, null, null});
    expected.add(new Object[] {"d", 4L, 463, "d"});
    expected.add(new Object[] {"e", 5L, 324, "john"});
    expected.add(new Object[] {"e", 3L, null, null});
    expected.add(new Object[] {"f", 6L, 324, "lily"});
    expected.add(new Object[] {"g", 8L, null, null});
    expected.add(new Object[] {"h", 9L, null, null});
    Assert.assertEquals(DataUtil.toRowSet(expected), actual);
  }

  @Test
  public void testLookupJoinWithPartialFields() throws Exception {
    getEnv().getCheckpointConfig().disableCheckpointing();
    List<Object[]> data = new LinkedList<>();
    data.add(new Object[] {RowKind.INSERT, 1L, "a", LocalDateTime.now().minusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 2L, "b", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 3L, "c", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 4L, "d", LocalDateTime.now().plusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 5L, "e", LocalDateTime.now().plusDays(3)});
    data.add(new Object[] {RowKind.INSERT, 3L, "e", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 6L, "f", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 8L, "g", LocalDateTime.now()});
    data.add(new Object[] {RowKind.INSERT, 9L, "h", LocalDateTime.now()});
    String id = registerData(DataUtil.toRowList(data));
    sql(
        "CREATE TABLE `user` (id bigint, name string, op_time timestamp(3), watermark for op_time as op_time) "
            + "with ("
            + " 'connector' = 'values',"
            + " 'bounded' = 'false',"
            + " 'data-id' = '"
            + id
            + "' "
            + " )");

    sql(String.format("CREATE CATALOG mixed_catalog WITH %s", toWithClause(props)));
    Map<String, String> tableProperties = new HashMap<>();
    String table = String.format("mixed_catalog.%s.%s", DB, TABLE);

    String sql =
        String.format(
            "CREATE TABLE IF NOT EXISTS %s ("
                + " info int, id bigint, name STRING"
                + ", PRIMARY KEY (id) NOT ENFORCED) WITH %s",
            table, toWithClause(tableProperties));
    sql(sql);

    ResolvedSchema flinkSchema =
        ResolvedSchema.of(
            Column.physical("info", DataTypes.INT()),
            Column.physical("id", DataTypes.BIGINT()),
            Column.physical("name", DataTypes.STRING()));
    RowType rowType = (RowType) flinkSchema.toSourceRowDataType().getLogicalType();
    KeyedTable keyedTable =
        (KeyedTable)
            MixedFormatUtils.loadMixedTable(MixedFormatTableLoader.of(TABLE_ID, catalogBuilder));
    TaskWriter<RowData> taskWriter = createKeyedTaskWriter(keyedTable, rowType, true);
    List<RowData> baseData =
        new ArrayList<RowData>() {
          {
            add(GenericRowData.ofKind(RowKind.INSERT, 123, 1L, StringData.fromString("a")));
            add(GenericRowData.ofKind(RowKind.INSERT, 324, 2L, StringData.fromString("b")));
            add(GenericRowData.ofKind(RowKind.INSERT, 456, 3L, StringData.fromString("c")));
            add(GenericRowData.ofKind(RowKind.INSERT, 463, 4L, StringData.fromString("d")));
          }
        };
    for (RowData record : baseData) {
      taskWriter.write(record);
    }
    commit(keyedTable, taskWriter.complete(), true);

    writeChange(keyedTable, rowType);

    sql("create table d (op_time timestamp(3), watermark for op_time as op_time) like %s", table);

    // schema fields:[info, id, name], now only use [id, name]
    TableResult result =
        exec(
            "select u.name, u.id, dim.name dname from `user` as u left join d "
                + "/*+OPTIONS('streaming'='true', 'dim-table.enabled'='true')*/ for system_time as of u.op_time as dim"
                + " on u.id = dim.id");

    CommonTestUtils.waitForJobStatus(
        result.getJobClient().get(), Lists.newArrayList(JobStatus.RUNNING));
    Set<Row> actual = new HashSet<>();
    try (CloseableIterator<Row> iterator = result.collect()) {
      for (Object[] datum : data) {
        Row row = iterator.next();
        actual.add(row);
      }
    }
    result.getJobClient().ifPresent(TestUtil::cancelJob);

    List<Object[]> expected = new LinkedList<>();
    expected.add(new Object[] {"a", 1L, "a"});
    expected.add(new Object[] {"b", 2L, "b"});
    expected.add(new Object[] {"c", 3L, null});
    expected.add(new Object[] {"d", 4L, "d"});
    expected.add(new Object[] {"e", 5L, "john"});
    expected.add(new Object[] {"e", 3L, null});
    expected.add(new Object[] {"f", 6L, "lily"});
    expected.add(new Object[] {"g", 8L, null});
    expected.add(new Object[] {"h", 9L, null});
    Assert.assertEquals(DataUtil.toRowSet(expected), actual);
  }

  private void writeChange(KeyedTable keyedTable, RowType rowType) {
    TaskWriter<RowData> taskWriter = createKeyedTaskWriter(keyedTable, rowType, false);
    List<RowData> data =
        new ArrayList<RowData>() {
          {
            add(GenericRowData.ofKind(RowKind.INSERT, 324, 5L, StringData.fromString("john")));
            add(GenericRowData.ofKind(RowKind.INSERT, 324, 6L, StringData.fromString("lily")));
            add(GenericRowData.ofKind(RowKind.DELETE, 324, 3L, StringData.fromString("jake1")));
          }
        };
    try {
      for (RowData record : data) {
        taskWriter.write(record);
      }
      commit(keyedTable, taskWriter.complete(), false);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }
}
