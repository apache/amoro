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

package org.apache.amoro.flink.catalog;

import static org.apache.amoro.flink.table.descriptors.MixedFormatValidator.TABLE_FORMAT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.amoro.TableFormat;
import org.apache.flink.table.catalog.CatalogBaseTable;
import org.apache.flink.table.catalog.CatalogTable;
import org.apache.flink.table.catalog.ObjectPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class TestBaseStoreCatalog {

  static FlinkCatalogContext flinkCatalogContext = new FlinkCatalogContext();

  @BeforeAll
  public static void setupCatalogMeta() throws Exception {
    flinkCatalogContext.initial();
  }

  @AfterAll
  public static void tearDown() {
    flinkCatalogContext.close();
  }

  @ParameterizedTest
  @MethodSource("org.apache.amoro.flink.catalog.FlinkCatalogContext#getFlinkCatalogAndTable")
  void testBaselineCreateAndDropParent(
      FlinkUnifiedCatalog flinkUnifiedCatalog, CatalogTable table, TableFormat tableFormat)
      throws Exception {
    ObjectPath parentPath = new ObjectPath("default", "test_base_store_catalog");

    try {
      flinkUnifiedCatalog.createTable(parentPath, table, false);
      assertTrue(flinkUnifiedCatalog.tableExists(parentPath));

      CatalogBaseTable actual = flinkUnifiedCatalog.getTable(parentPath);
      assertEquals(table.getUnresolvedSchema(), actual.getUnresolvedSchema());
    } finally {
      try {
        if (flinkUnifiedCatalog.tableExists(parentPath)) {
          flinkUnifiedCatalog.dropTable(parentPath, false);
        }
        assertFalse(flinkUnifiedCatalog.tableExists(parentPath));
      } finally {
        flinkUnifiedCatalog.close();
      }
    }
  }

  @ParameterizedTest
  @MethodSource("org.apache.amoro.flink.catalog.FlinkCatalogContext#getFlinkCatalogAndTable")
  void testBaseStoreAliasExposure(
      FlinkUnifiedCatalog flinkUnifiedCatalog, CatalogTable table, TableFormat tableFormat)
      throws Exception {
    ObjectPath parentPath = new ObjectPath("default", "test_base_store_catalog");
    ObjectPath aliasPath =
        new ObjectPath(parentPath.getDatabaseName(), parentPath.getObjectName() + ".base");

    try {
      flinkUnifiedCatalog.createTable(parentPath, table, false);
      assertTrue(flinkUnifiedCatalog.tableExists(parentPath), "Parent table should exist");

      boolean isMixedFormat =
          tableFormat == TableFormat.MIXED_HIVE || tableFormat == TableFormat.MIXED_ICEBERG;

      if (isMixedFormat) {
        assertTrue(
            flinkUnifiedCatalog.tableExists(aliasPath),
            "Expected .base alias for mixed-format table");
        CatalogBaseTable aliasTable = flinkUnifiedCatalog.getTable(aliasPath);
        assertEquals(tableFormat.toString(), aliasTable.getOptions().get(TABLE_FORMAT.key()));
        assertEquals(
            table.getUnresolvedSchema(),
            aliasTable.getUnresolvedSchema(),
            "Alias table schema should match parent");
      } else {
        assertFalse(
            flinkUnifiedCatalog.tableExists(aliasPath),
            "Native format should not create .base alias");
      }
    } finally {
      try {
        if (flinkUnifiedCatalog.tableExists(parentPath)) {
          flinkUnifiedCatalog.dropTable(parentPath, false);
        }
        assertFalse(
            flinkUnifiedCatalog.tableExists(parentPath), "Parent should be dropped after test");
      } finally {
        flinkUnifiedCatalog.close();
      }
    }
  }
}
