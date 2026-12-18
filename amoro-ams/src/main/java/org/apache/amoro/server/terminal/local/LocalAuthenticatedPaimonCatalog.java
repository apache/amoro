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

package org.apache.amoro.server.terminal.local;

import org.apache.amoro.table.TableMetaStore;
import org.apache.hadoop.conf.Configuration;
import org.apache.paimon.catalog.CatalogContext;
import org.apache.paimon.catalog.CatalogFactory;
import org.apache.paimon.options.Options;
import org.apache.paimon.spark.SparkCatalog;
import org.apache.paimon.spark.SparkCatalogOptions;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.analysis.NamespaceAlreadyExistsException;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Paimon 0.8 SparkCatalog adapter for Local Terminal catalog authentication. */
public class LocalAuthenticatedPaimonCatalog extends SparkCatalog {
  private static final ThreadLocal<TableMetaStore> INITIALIZING_META_STORE = new ThreadLocal<>();
  private String defaultDatabase;

  static <T> T withMetaStore(TableMetaStore metaStore, Supplier<T> action) {
    TableMetaStore previous = INITIALIZING_META_STORE.get();
    INITIALIZING_META_STORE.set(Objects.requireNonNull(metaStore, "metaStore"));
    try {
      return metaStore.doAs(action::get);
    } finally {
      if (previous == null) {
        INITIALIZING_META_STORE.remove();
      } else {
        INITIALIZING_META_STORE.set(previous);
      }
    }
  }

  @Override
  public void initialize(String name, CaseInsensitiveStringMap options) {
    TableMetaStore metaStore =
        Objects.requireNonNull(
            INITIALIZING_META_STORE.get(),
            "Paimon catalog must be initialized with a TableMetaStore");
    this.catalogName = name;
    Configuration conf = SparkSession.active().sessionState().newHadoopConf();
    for (Map.Entry<String, String> entry : metaStore.getConfiguration()) {
      conf.set(entry.getKey(), entry.getValue());
    }
    options
        .asCaseSensitiveMap()
        .forEach(
            (key, value) -> {
              if (key.startsWith("hadoop.")) {
                conf.set(key.substring("hadoop.".length()), value);
              }
            });
    Options paimonOptions = Options.fromMap(options.asCaseSensitiveMap());
    CatalogContext original = CatalogContext.create(paimonOptions, conf);
    CatalogContext bound =
        CatalogContext.create(
            paimonOptions, conf, new CatalogBoundPaimonFileIOLoader(metaStore, original), null);
    // Mirrors Paimon 0.8 initialization, retaining its default namespace behavior.
    this.catalog = CatalogFactory.createCatalog(bound);
    this.defaultDatabase =
        options.getOrDefault(
            SparkCatalogOptions.DEFAULT_DATABASE.key(),
            SparkCatalogOptions.DEFAULT_DATABASE.defaultValue());
    if (!namespaceExists(defaultNamespace())) {
      try {
        createNamespace(defaultNamespace(), new HashMap<>());
      } catch (NamespaceAlreadyExistsException ignored) {
        // Another session may have created it concurrently.
      }
    }
  }

  @Override
  public String[] defaultNamespace() {
    return new String[] {defaultDatabase};
  }
}
