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

package org.apache.amoro.formats.hudi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.amoro.CommonUnifiedCatalog;
import org.apache.amoro.NoSuchTableException;
import org.apache.amoro.TableFormat;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.catalog.CatalogTestHelpers;
import org.apache.amoro.hive.HMSMockServer;
import org.apache.amoro.utils.CatalogUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;

public class TestHudiHiveCatalog {
  private static final String DATABASE = "default";
  private static final String TABLE = "native_hive_table";
  private static HMSMockServer hms;
  private static CatalogMeta metadata;

  @BeforeAll
  static void startMetastore(@TempDir Path warehouse) throws Exception {
    hms = new HMSMockServer(warehouse.resolve("hms").toFile());
    hms.start();
    hms.getClient()
        .createTable(CatalogTestHelpers.hiveTable(DATABASE, TABLE, Collections.emptyMap()));
    metadata =
        CatalogTestHelpers.buildHiveCatalogMeta(
            "hudi_hive", new HashMap<>(), hms.hiveConf(), TableFormat.HUDI, TableFormat.HIVE);
  }

  @AfterAll
  static void stopMetastore() {
    hms.stop();
  }

  @Test
  void testUnifiedCatalogFallsBackToHiveForNativeTable() {
    CommonUnifiedCatalog catalog =
        new CommonUnifiedCatalog(metadata::deepCopy, Collections.emptyMap());

    assertEquals(TableFormat.HIVE, catalog.loadTable(DATABASE, TABLE).format());
  }

  @Test
  void testMissingTableIsReportedAsTableNotFound() {
    HudiHiveCatalog catalog =
        new HudiHiveCatalog(
            metadata.getCatalogName(),
            metadata.getCatalogProperties(),
            CatalogUtil.buildMetaStore(metadata));

    assertThrows(NoSuchTableException.class, () -> catalog.loadTable(DATABASE, "missing_table"));
  }
}
