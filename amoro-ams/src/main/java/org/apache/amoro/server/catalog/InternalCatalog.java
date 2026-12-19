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

import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableIDWithFormat;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.exception.AlreadyExistsException;
import org.apache.amoro.exception.IllegalMetadataException;
import org.apache.amoro.exception.ObjectNotExistsException;
import org.apache.amoro.server.persistence.mapper.CatalogMetaMapper;
import org.apache.amoro.server.persistence.mapper.TableBlockerMapper;
import org.apache.amoro.server.persistence.mapper.TableMetaMapper;
import org.apache.amoro.server.table.TableMetadata;
import org.apache.amoro.server.table.internal.InternalTableCreator;
import org.apache.amoro.server.table.internal.InternalTableHandler;
import org.apache.amoro.table.TableIdentifier;
import org.apache.iceberg.rest.requests.CreateTableRequest;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public abstract class InternalCatalog extends ServerCatalog {

  protected InternalCatalog(CatalogMeta metadata) {
    super(metadata);
  }

  @Override
  public boolean isInternal() {
    return true;
  }

  @Override
  public List<String> listDatabases() {
    return getAs(
        TableMetaMapper.class, mapper -> mapper.selectDatabases(getMetadata().getCatalogName()));
  }

  public void createDatabase(String databaseName) {
    createDatabase(databaseName, Collections.emptyMap());
  }

  public void createDatabase(String databaseName, Map<String, String> properties) {
    Map<String, String> databaseProperties =
        properties == null ? Collections.emptyMap() : new HashMap<>(properties);
    if (!databaseExists(databaseName)) {
      doAsTransaction(
          // make sure catalog existed in database
          () ->
              doAsExisted(
                  CatalogMetaMapper.class,
                  mapper -> mapper.incDatabaseCount(1, name()),
                  () -> new ObjectNotExistsException("Catalog " + name())),
          () ->
              doAs(
                  TableMetaMapper.class,
                  mapper ->
                      mapper.insertDatabase(
                          getMetadata().getCatalogName(), databaseName, databaseProperties)),
          () -> createDatabaseInternal(databaseName));
    } else {
      throw new AlreadyExistsException("Database " + databaseName);
    }
  }

  public Map<String, String> getDatabaseProperties(String databaseName) {
    DatabaseMetadata databaseMetadata =
        getAs(TableMetaMapper.class, mapper -> mapper.selectDatabaseMetadata(name(), databaseName));
    if (databaseMetadata == null) {
      throw new ObjectNotExistsException(getDatabaseDesc(databaseName));
    }

    Map<String, String> properties = databaseMetadata.getProperties();
    return properties == null ? new HashMap<>() : new HashMap<>(properties);
  }

  public Map<String, String> applyDatabasePropertiesUpdate(
      String databaseName, Map<String, String> updates, List<String> removals) {
    Map<String, String> requestedUpdates =
        updates == null ? Collections.emptyMap() : new HashMap<>(updates);
    List<String> requestedRemovals =
        removals == null ? Collections.emptyList() : List.copyOf(removals);
    Map<String, String> previousProperties = new HashMap<>();

    doAsTransaction(
        () -> {
          DatabaseMetadata metadata =
              getAs(
                  TableMetaMapper.class,
                  mapper -> mapper.selectDatabaseMetadataForUpdate(name(), databaseName));
          if (metadata == null) {
            throw new ObjectNotExistsException(getDatabaseDesc(databaseName));
          }

          Map<String, String> properties =
              metadata.getProperties() == null
                  ? new HashMap<>()
                  : new HashMap<>(metadata.getProperties());
          previousProperties.putAll(properties);
          requestedRemovals.forEach(properties::remove);
          properties.putAll(requestedUpdates);
          doAsExisted(
              TableMetaMapper.class,
              mapper -> mapper.updateDatabaseProperties(name(), databaseName, properties),
              () -> new ObjectNotExistsException(getDatabaseDesc(databaseName)));
        });

    return previousProperties;
  }

  public void dropDatabase(String databaseName) {
    if (databaseExists(databaseName)) {
      doAsTransaction(
          () ->
              doAsExisted(
                  TableMetaMapper.class,
                  mapper -> mapper.dropDb(getMetadata().getCatalogName(), databaseName),
                  () ->
                      new IllegalMetadataException(
                          "Database " + databaseName + " has more than one table")),
          () -> dropDatabaseInternal(databaseName),
          () ->
              doAsExisted(
                  CatalogMetaMapper.class,
                  mapper -> mapper.decDatabaseCount(1, name()),
                  () -> new ObjectNotExistsException(name())));
    } else {
      throw new ObjectNotExistsException("Database " + databaseName);
    }
  }

  @Override
  public List<TableIDWithFormat> listTables(String database) {
    return getAs(
            TableMetaMapper.class,
            mapper -> mapper.selectTableIdentifiersByDb(getMetadata().getCatalogName(), database))
        .stream()
        .map(sid -> TableIDWithFormat.of(sid.getIdentifier(), sid.getFormat()))
        .collect(Collectors.toList());
  }

  @Override
  public List<TableIDWithFormat> listTables() {
    return getAs(
            TableMetaMapper.class,
            mapper -> mapper.selectTableIdentifiersByCatalog(getMetadata().getCatalogName()))
        .stream()
        .map(sid -> TableIDWithFormat.of(sid.getIdentifier(), sid.getFormat()))
        .collect(Collectors.toList());
  }

  public abstract InternalTableCreator newTableCreator(
      String database, String tableName, TableFormat format, CreateTableRequest creatorArguments);

  public abstract <O> InternalTableHandler<O> newTableHandler(String database, String tableName);

  public TableMetadata createTable(TableMetadata tableMetadata) {
    validateTableIdentifier(tableMetadata.getTableIdentifier().getIdentifier());
    ServerTableIdentifier tableIdentifier = tableMetadata.getTableIdentifier();
    doAsTransaction(
        () -> doAs(TableMetaMapper.class, mapper -> mapper.insertTable(tableIdentifier)),
        () -> doAs(TableMetaMapper.class, mapper -> mapper.insertTableMeta(tableMetadata)),
        () ->
            doAsExisted(
                CatalogMetaMapper.class,
                mapper -> mapper.incTableCount(1, name()),
                () -> new ObjectNotExistsException(name())),
        () -> increaseDatabaseTableCount(tableIdentifier.getDatabase()));

    return getAs(
        TableMetaMapper.class,
        mapper ->
            mapper.selectTableMetaByName(
                tableIdentifier.getCatalog(),
                tableIdentifier.getDatabase(),
                tableIdentifier.getTableName()));
  }

  public ServerTableIdentifier dropTable(String databaseName, String tableName) {
    ServerTableIdentifier tableIdentifier =
        getAs(
            TableMetaMapper.class,
            mapper ->
                mapper.selectTableIdentifier(
                    getMetadata().getCatalogName(), databaseName, tableName));
    if (tableIdentifier.getId() == null) {
      throw new ObjectNotExistsException(getTableDesc(databaseName, tableName));
    }
    doAsTransaction(
        () ->
            doAsExisted(
                TableMetaMapper.class,
                mapper -> mapper.deleteTableIdById(tableIdentifier.getId()),
                () -> new ObjectNotExistsException(getTableDesc(databaseName, tableName))),
        () ->
            doAs(
                TableMetaMapper.class,
                mapper -> mapper.deleteTableMetaById(tableIdentifier.getId())),
        () ->
            doAs(
                TableBlockerMapper.class,
                mapper -> mapper.deleteTableBlockers(this.name(), databaseName, tableName)),
        () -> dropTableInternal(databaseName, tableName),
        () ->
            doAsExisted(
                CatalogMetaMapper.class,
                mapper -> mapper.decTableCount(1, tableIdentifier.getCatalog()),
                () -> new ObjectNotExistsException(name())),
        () -> decreaseDatabaseTableCount(tableIdentifier.getDatabase()));
    return tableIdentifier;
  }

  @Override
  public boolean databaseExists(String database) {
    return getAs(
            TableMetaMapper.class,
            mapper -> mapper.selectDatabase(getMetadata().getCatalogName(), database))
        != null;
  }

  @Override
  public boolean tableExists(String database, String tableName) {
    ServerTableIdentifier tableIdentifier =
        getAs(
            TableMetaMapper.class,
            mapper ->
                mapper.selectTableIdentifier(getMetadata().getCatalogName(), database, tableName));
    return tableIdentifier != null
        && getAs(
                TableMetaMapper.class,
                mapper -> mapper.selectTableMetaById(tableIdentifier.getId()))
            != null;
  }

  public TableMetadata loadTableMetadata(String database, String table) {
    return Optional.ofNullable(
            getAs(
                TableMetaMapper.class,
                mapper -> mapper.selectTableMetaByName(name(), database, table)))
        .orElseThrow(
            () ->
                new ObjectNotExistsException(
                    org.apache.amoro.table.TableIdentifier.of(name(), database, table).toString()));
  }

  public List<TableMetadata> listTableMetadataInDatabase(String database) {
    return getAs(TableMetaMapper.class, mapper -> mapper.selectTableMetasByDb(name(), database));
  }

  private String getDatabaseDesc(String database) {
    return name() + '.' + database;
  }

  protected String getTableDesc(String database, String tableName) {
    return name() + '.' + database + '.' + tableName;
  }

  public Integer getTableCount() {
    return getAs(CatalogMetaMapper.class, mapper -> mapper.selectTableCount(name()));
  }

  public Integer getTableCount(String databaseName) {
    return getAs(TableMetaMapper.class, mapper -> mapper.selectTableCount(name(), databaseName));
  }

  protected void decreaseDatabaseTableCount(String databaseName) {
    doAsExisted(
        TableMetaMapper.class,
        mapper -> mapper.decTableCount(1, name(), databaseName),
        () -> new ObjectNotExistsException(getDatabaseDesc(databaseName)));
  }

  protected void increaseDatabaseTableCount(String databaseName) {
    doAsExisted(
        TableMetaMapper.class,
        mapper -> mapper.incTableCount(1, name(), databaseName),
        () -> new ObjectNotExistsException(getDatabaseDesc(databaseName)));
  }

  protected void createDatabaseInternal(String databaseName) {
    // do nothing, create internal table default done on client side
  }

  protected void dropTableInternal(String databaseName, String tableName) {
    // do nothing, create internal table default done on client side
  }

  protected void dropDatabaseInternal(String databaseName) {
    // do nothing, create internal table default done on client side
  }

  protected void validateTableIdentifier(TableIdentifier tableIdentifier) {
    if (!name().equals(tableIdentifier.getCatalog())) {
      throw new IllegalMetadataException("Catalog name is error in table identifier");
    }
  }
}
