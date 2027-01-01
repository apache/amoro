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
import org.apache.amoro.spark.test.MixedTableTestBase;
import org.apache.amoro.spark.test.SparkTestContext;
import org.apache.amoro.spark.test.extensions.EnableCatalogSelect;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.junit.Assert;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// TODO: @jinsilei
@EnableCatalogSelect
@EnableCatalogSelect.SelectCatalog(byTableFormat = true)
public class TestUpdateSQL extends MixedTableTestBase {

  public static Stream<Arguments> testUpdate() {
    return Stream.of(
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)", " where id = 3"),
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)", " where day = 'c'"),
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)", ""),
        Arguments.of(TableFormat.MIXED_HIVE, "", " where id = 3"),
        Arguments.of(TableFormat.MIXED_HIVE, "", ""),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)", " where id = 3"),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)", " where day = 'c'"),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)", ""),
        Arguments.of(TableFormat.MIXED_ICEBERG, "", " where id = 3"),
        Arguments.of(TableFormat.MIXED_ICEBERG, "", ""));
  }

  @DisplayName("Test `test update table`")
  @ParameterizedTest
  @MethodSource
  public void testUpdate(TableFormat format, String primaryKeyDDL, String filter) {
    String sqlText =
        "CREATE TABLE "
            + target()
            + " ( \n"
            + "id int, data string, day string "
            + primaryKeyDDL
            + " ) using "
            + provider(format)
            + " PARTITIONED BY (day)";
    sql(sqlText);
    sql(
        "insert into "
            + target().database
            + "."
            + target().table
            + " values (1, 'a', 'a'), (2, 'b', 'b'), (3, 'c', 'c')");

    sql("update " + target().database + "." + target().table + " set data = 'd'" + filter);

    Dataset<Row> sql =
        sql("select id, data from " + target().database + "." + target().table + filter);

    if (filter.isEmpty()) {
      Assertions.assertEquals(3, sql.collectAsList().size());
      Assertions.assertEquals("d", sql.collectAsList().get(0).get(1));
    } else {
      Assertions.assertEquals(1, sql.collectAsList().size());
      Assertions.assertEquals("d", sql.collectAsList().get(0).get(1));
    }
  }

  public static Stream<Arguments> testUpdatePartitionField() {
    return Stream.of(
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)", " where id = 3"),
        Arguments.of(TableFormat.MIXED_HIVE, "", " where id = 3"),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)", " where id = 3"),
        Arguments.of(TableFormat.MIXED_ICEBERG, "", " where id = 3"));
  }

  @DisplayName("Test `test update partition field`")
  @ParameterizedTest
  @MethodSource
  public void testUpdatePartitionField(TableFormat format, String primaryKeyDDL, String filter) {
    String sqlText =
        "CREATE TABLE "
            + target()
            + " ( \n"
            + "id int, data string, day string "
            + primaryKeyDDL
            + " ) using "
            + provider(format)
            + " PARTITIONED BY (day)";
    sql(sqlText);
    sql(
        "insert into "
            + target().database
            + "."
            + target().table
            + " values (1, 'a', 'a'), (2, 'b', 'b'), (3, 'c', 'c')");

    sql("update " + target().database + "." + target().table + " set day = 'd'" + filter);

    Dataset<Row> sql =
        sql("select id, day from " + target().database + "." + target().table + filter);

    Assertions.assertEquals(1, sql.collectAsList().size());
    Assertions.assertEquals("d", sql.collectAsList().get(0).get(1));
  }

  public static Stream<Arguments> testUpdatePrimaryField() {
    return Stream.of(
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)", " where data = 'c'"),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)", " where data = 'c'"));
  }

  @DisplayName("Test `test update primary field`")
  @ParameterizedTest
  @MethodSource
  public void testUpdatePrimaryField(TableFormat format, String primaryKeyDDL, String filter) {
    String sqlText =
        "CREATE TABLE "
            + target()
            + " ( \n"
            + "id int, data string, day string "
            + primaryKeyDDL
            + " ) using "
            + provider(format)
            + " PARTITIONED BY (day)";
    sql(sqlText);
    sql(
        "insert into "
            + target().database
            + "."
            + target().table
            + " values (1, 'a', 'a'), (2, 'b', 'b'), (3, 'c', 'c')");

    Assert.assertThrows(
        UnsupportedOperationException.class,
        () -> sql("update " + target().database + "." + target().table + " set id = 1" + filter));
  }

  public static Stream<Arguments> testUpdatedRows() {
    return Stream.of(
        Arguments.of(TableFormat.MIXED_HIVE, ", PRIMARY KEY(id)"),
        Arguments.of(TableFormat.MIXED_HIVE, ""),
        Arguments.of(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)"),
        Arguments.of(TableFormat.MIXED_ICEBERG, ""));
  }

  @DisplayName("Test `only matched rows are updated`")
  @ParameterizedTest
  @MethodSource
  public void testUpdatedRows(TableFormat format, String primaryKeyDDL) {
    createTableWithRows(format, primaryKeyDDL);

    sql("update " + target() + " as t set t.data = concat(t.data, '-1') where t.id >= 2");
    assertRows("1,a,a", "2,b-1,b", "3,c-1,c");

    sql("update " + target() + " set day = 'z', data = null where id = 1");
    assertRows("1,null,z", "2,b-1,b", "3,c-1,c");

    sql(
        "update "
            + target()
            + " set data = 'max' where id in (select max(id) from "
            + target()
            + ")");
    assertRows("1,null,z", "2,b-1,b", "3,max,c");
  }

  public static Stream<Arguments> testUpdateThroughOtherCatalog() {
    return Stream.of(
        Arguments.of(TableFormat.MIXED_HIVE, SPARK_SESSION_CATALOG),
        Arguments.of(TableFormat.MIXED_HIVE, SparkTestContext.SparkCatalogNames.UNIFIED_MIXED_HIVE),
        Arguments.of(
            TableFormat.MIXED_ICEBERG, SparkTestContext.SparkCatalogNames.UNIFIED_MIXED_ICEBERG));
  }

  @DisplayName("Test `update by a name with session catalog or unified catalog`")
  @ParameterizedTest
  @MethodSource
  public void testUpdateThroughOtherCatalog(TableFormat format, String catalog) {
    createTableWithRows(format, ", PRIMARY KEY(id)");

    String name = catalog + "." + database() + "." + table();
    sql("update " + name + " set data = 'd' where id = 3");

    // each Spark catalog caches tables on its own, so read with the one that was updated
    assertRowsOf(name, "1,a,a", "2,b,b", "3,d,c");
  }

  @DisplayName("Test `update a table named by the identifier clause`")
  @ParameterizedTest
  @ValueSource(strings = {"", " as t"})
  @EnableCatalogSelect.SelectCatalog(use = SparkTestContext.SparkCatalogNames.MIXED_ICEBERG)
  public void testUpdateIdentifierClause(String alias) {
    createTableWithRows(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)");

    sql("update identifier('" + target() + "')" + alias + " set data = 'd' where id = 3");

    assertRows("1,a,a", "2,b,b", "3,d,c");
  }

  @Test
  @DisplayName("Test `explain update`")
  @EnableCatalogSelect.SelectCatalog(use = SparkTestContext.SparkCatalogNames.MIXED_ICEBERG)
  public void testExplainUpdate() {
    createTableWithRows(TableFormat.MIXED_ICEBERG, ", PRIMARY KEY(id)");

    String plan =
        sql("explain update " + target() + " set data = 'd' where id = 3").head().getString(0);

    Assertions.assertTrue(plan.contains("== Physical Plan =="), plan);
    assertRows("1,a,a", "2,b,b", "3,c,c");
  }

  private void createTableWithRows(TableFormat format, String primaryKeyDDL) {
    sql(
        "create table "
            + target()
            + " (id int, data string, day string"
            + primaryKeyDDL
            + ") using "
            + provider(format)
            + " partitioned by (day)");
    sql("insert into " + target() + " values (1, 'a', 'a'), (2, 'b', 'b'), (3, 'c', 'c')");
  }

  private void assertRows(String... expected) {
    assertRowsOf(target().toString(), expected);
  }

  private void assertRowsOf(String name, String... expected) {
    List<String> actual =
        sql("select id, data, day from " + name + " order by id").collectAsList().stream()
            .map(row -> row.mkString(","))
            .collect(Collectors.toList());
    Assertions.assertEquals(Arrays.asList(expected), actual);
  }
}
