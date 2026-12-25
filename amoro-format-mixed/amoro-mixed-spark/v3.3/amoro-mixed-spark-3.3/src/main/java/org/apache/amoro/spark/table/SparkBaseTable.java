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

package org.apache.amoro.spark.table;

import org.apache.amoro.shade.guava32.com.google.common.collect.ImmutableSet;
import org.apache.iceberg.Table;
import org.apache.iceberg.spark.source.SparkTable;
import org.apache.spark.sql.connector.catalog.MetadataColumn;
import org.apache.spark.sql.connector.catalog.SupportsMetadataColumns;
import org.apache.spark.sql.connector.catalog.SupportsRead;
import org.apache.spark.sql.connector.catalog.TableCapability;
import org.apache.spark.sql.connector.read.ScanBuilder;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;

import java.util.Map;
import java.util.Set;

/**
 * A read-only Spark table implementation for the base store of a mixed-format table.
 *
 * <p>This class wraps an Iceberg {@link SparkTable} to provide read-only access to the base table.
 * It supports only batch reads and metadata columns. Write operations are not supported.
 *
 * <p>The base table can be either a keyed table's base store or an unkeyed table itself.
 */
public class SparkBaseTable implements SupportsRead, SupportsMetadataColumns {

  private static final Set<TableCapability> CAPABILITIES =
      ImmutableSet.of(TableCapability.BATCH_READ);

  private final SparkTable delegate;

  /**
   * Constructs a SparkBaseTable for the current state of the base table.
   *
   * @param icebergTable the Iceberg table representing the base store
   */
  public SparkBaseTable(Table icebergTable) {
    this(icebergTable, null);
  }

  /**
   * Constructs a SparkBaseTable for a specific snapshot of the base table.
   *
   * @param icebergTable the Iceberg table representing the base store
   * @param snapshotId the snapshot ID to read, or {@code null} for the current snapshot
   */
  public SparkBaseTable(Table icebergTable, Long snapshotId) {
    icebergTable.refresh();
    this.delegate = new SparkTable(icebergTable, snapshotId, true);
  }

  @Override
  public String name() {
    return delegate.name()
        + ".base"
        + (delegate.snapshotId() == null ? "" : "@" + delegate.snapshotId());
  }

  @Override
  public StructType schema() {
    return delegate.schema();
  }

  @Override
  public Map<String, String> properties() {
    return delegate.properties();
  }

  @Override
  public Set<TableCapability> capabilities() {
    return CAPABILITIES;
  }

  @Override
  public ScanBuilder newScanBuilder(CaseInsensitiveStringMap options) {
    return delegate.newScanBuilder(options);
  }

  @Override
  public MetadataColumn[] metadataColumns() {
    return delegate.metadataColumns();
  }

  @Override
  public String toString() {
    return name();
  }
}
