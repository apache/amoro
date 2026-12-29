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

import org.apache.amoro.shade.guava32.com.google.common.collect.ImmutableMap;
import org.apache.amoro.spark.test.extensions.EnableCatalogSelect;

import java.util.Map;

/** Runs the UPDATE tests with the Iceberg extension placed before the Amoro one. */
@EnableCatalogSelect
@EnableCatalogSelect.SelectCatalog(byTableFormat = true)
public class TestUpdateSQLWithIcebergExtensionFirst extends TestUpdateSQL {

  @Override
  protected Map<String, String> sparkSessionConfig() {
    return ImmutableMap.<String, String>builder()
        .putAll(super.sparkSessionConfig())
        .put(
            "spark.sql.extensions",
            "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions"
                + ",org.apache.paimon.spark.extensions.PaimonSparkSessionExtensions"
                + ",org.apache.amoro.spark.MixedFormatSparkExtensions")
        .build();
  }
}
