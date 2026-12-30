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
import org.apache.amoro.TableIDWithFormat;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.mapper.CatalogMetaMapper;
import org.apache.amoro.table.TableMetaStore;
import org.apache.amoro.utils.CatalogUtil;

import java.util.List;

public abstract class ServerCatalog extends PersistentBase {

  private volatile CatalogMeta metadata;
  protected volatile TableMetaStore metaStore;
  private volatile boolean metadataReady = true;

  protected ServerCatalog(CatalogMeta metadata) {
    this.metadata = metadata;
    this.metaStore = CatalogUtil.buildMetaStore(metadata);
  }

  public String name() {
    return metadata.getCatalogName();
  }

  public CatalogMeta getMetadata() {
    return metadata;
  }

  // Serialize metadata replacement and publication of derived catalog state on this instance.
  public synchronized void updateMetadata(CatalogMeta metadata) {
    validateMetadata(metadata);
    doAs(CatalogMetaMapper.class, mapper -> mapper.updateCatalog(metadata));
    refreshMetadata(metadata);
  }

  public synchronized void reload(CatalogMeta meta) {
    if (metadataReady && this.metadata.equals(meta)) {
      return;
    }
    validateMetadata(meta);
    refreshMetadata(meta);
  }

  private void refreshMetadata(CatalogMeta metadata) {
    TableMetaStore updatedMetaStore = CatalogUtil.buildMetaStore(metadata);
    metadataReady = false;
    this.metadata = metadata;
    this.metaStore = updatedMetaStore;
    catalogMetadataChanged();
    metadataReady = true;
  }

  public abstract boolean databaseExists(String database);

  public abstract boolean tableExists(String database, String tableName);

  public abstract List<String> listDatabases();

  /**
   * List all databases without applying catalog display filters.
   *
   * <p>This is used by catalog configuration so administrators can update a filter to include a
   * table which is not currently visible through the filtered catalog view.
   */
  public List<String> listDatabasesWithoutFilter() {
    return listDatabases();
  }

  public abstract List<TableIDWithFormat> listTables();

  public abstract List<TableIDWithFormat> listTables(String database);

  /** See {@link #listDatabasesWithoutFilter()}. */
  public List<TableIDWithFormat> listTablesWithoutFilter(String database) {
    return listTables(database);
  }

  public abstract AmoroTable<?> loadTable(String database, String tableName);

  public AmoroTable<?> loadFreshTable(String database, String tableName) {
    return loadTable(database, tableName);
  }

  public void dispose() {
    // do resource clean up
  }

  public boolean isInternal() {
    return false;
  }

  /** Called when catalog metadata is changed. */
  protected void catalogMetadataChanged() {}

  /** Reject invalid metadata before replacing the current state or persisting an update. */
  protected void validateMetadata(CatalogMeta metadata) {}

  protected final void checkMetadataReady() {
    if (!metadataReady) {
      throw new IllegalStateException(
          "Catalog " + metadata.getCatalogName() + " metadata refresh has not completed");
    }
  }
}
