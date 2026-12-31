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

package org.apache.amoro.server.catalog;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.CommonUnifiedCatalog;
import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableIDWithFormat;
import org.apache.amoro.UnifiedCatalog;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.properties.CatalogMetaProperties;
import org.apache.amoro.server.persistence.mapper.TableMetaMapper;
import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class ExternalCatalog extends ServerCatalog {

  UnifiedCatalog unifiedCatalog;
  private Pattern tableFilterPattern;
  private Pattern databaseFilterPattern;

  protected ExternalCatalog(CatalogMeta metadata) {
    super(metadata);
    this.unifiedCatalog =
        metaStore.doAs(() -> new CommonUnifiedCatalog(this::getMetadata, Maps.newHashMap()));
    catalogMetadataChanged();
  }

  @Override
  protected void catalogMetadataChanged() {
    this.unifiedCatalog.refresh();
    updateDatabaseFilter(getMetadata());
    updateTableFilter(getMetadata());
  }

  @Override
  protected void validateMetadata(CatalogMeta metadata) {
    validateNameFilters(metadata);
  }

  /** Validate both name filters without changing the live catalog. */
  static void validateNameFilters(CatalogMeta metadata) {
    filterPattern(metadata, CatalogMetaProperties.KEY_DATABASE_FILTER);
    filterPattern(metadata, CatalogMetaProperties.KEY_TABLE_FILTER);
  }

  public void syncTable(String database, String tableName, TableFormat format) {
    ServerTableIdentifier tableIdentifier =
        ServerTableIdentifier.of(getMetadata().getCatalogName(), database, tableName, format);
    doAs(TableMetaMapper.class, mapper -> mapper.insertTable(tableIdentifier));
  }

  public ServerTableIdentifier getServerTableIdentifier(String database, String tableName) {
    return getAs(
        TableMetaMapper.class,
        mapper ->
            mapper.selectTableIdentifier(getMetadata().getCatalogName(), database, tableName));
  }

  public void disposeTable(String database, String tableName) {
    doAs(
        TableMetaMapper.class,
        mapper -> mapper.deleteTableIdByName(getMetadata().getCatalogName(), database, tableName));
  }

  @Override
  public boolean databaseExists(String database) {
    return doAs(() -> unifiedCatalog.databaseExists(database));
  }

  @Override
  public boolean tableExists(String database, String tableName) {
    return doAs(() -> unifiedCatalog.tableExists(database, tableName));
  }

  @Override
  public List<String> listDatabases() {
    checkMetadataReady();
    return doAs(
        () ->
            unifiedCatalog.listDatabases().stream()
                .filter(
                    database ->
                        databaseFilterPattern == null
                            || databaseFilterPattern.matcher(database).matches())
                .collect(Collectors.toList()));
  }

  @Override
  public List<String> listDatabasesWithoutFilter() {
    return doAs(() -> new ArrayList<>(unifiedCatalog.listDatabases()));
  }

  @Override
  public List<TableIDWithFormat> listTables() {
    checkMetadataReady();
    return doAs(
        () ->
            unifiedCatalog.listDatabases().stream()
                .map(this::listTables)
                .flatMap(List::stream)
                .collect(Collectors.toList()));
  }

  @Override
  public List<TableIDWithFormat> listTables(String database) {
    checkMetadataReady();
    return doAs(
        () ->
            new ArrayList<>(
                unifiedCatalog.listTables(database).stream()
                    .filter(
                        tableIDWithFormat ->
                            tableFilterPattern == null
                                || tableFilterPattern
                                    .matcher(
                                        (database
                                            + "."
                                            + tableIDWithFormat.getIdentifier().getTableName()))
                                    .matches())
                    .collect(Collectors.toList())));
  }

  @Override
  public List<TableIDWithFormat> listTablesWithoutFilter(String database) {
    return doAs(() -> new ArrayList<>(unifiedCatalog.listTables(database)));
  }

  @Override
  public AmoroTable<?> loadTable(String database, String tableName) {
    return doAs(() -> unifiedCatalog.loadTable(database, tableName));
  }

  @Override
  public AmoroTable<?> loadFreshTable(String database, String tableName) {
    return doAs(() -> unifiedCatalog.loadFreshTable(database, tableName));
  }

  private void updateDatabaseFilter(CatalogMeta metadata) {
    databaseFilterPattern = filterPattern(metadata, CatalogMetaProperties.KEY_DATABASE_FILTER);
  }

  private void updateTableFilter(CatalogMeta metadata) {
    tableFilterPattern = filterPattern(metadata, CatalogMetaProperties.KEY_TABLE_FILTER);
  }

  private static Pattern filterPattern(CatalogMeta metadata, String key) {
    String value = metadata.getCatalogProperties().get(key);
    return value == null ? null : Pattern.compile(value);
  }

  private <T> T doAs(Callable<T> callable) {
    return metaStore.doAs(callable);
  }
}
