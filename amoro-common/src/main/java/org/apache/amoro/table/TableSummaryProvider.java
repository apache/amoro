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

package org.apache.amoro.table;

import org.apache.amoro.AmoroTable;
import org.apache.amoro.TableFormat;

import java.io.IOException;
import java.util.Optional;

/** Read-only summary collection for formats without an AMS optimizing evaluator. */
public interface TableSummaryProvider {
  String TABLE_SUMMARY_ENABLED = "table-summary.enabled";

  TableFormat format();

  /**
   * Collect statistics for the current snapshot, optionally reusing the last successful result.
   * Providers are shared across tables and must be thread-safe.
   *
   * @param table a freshly loaded table, including the current table options
   * @param previous the last result for this runtime, or null on first refresh
   * @return an empty optional if collection is disabled or unsupported, a zero summary for an empty
   *     table
   * @throws IOException if the metadata cannot be read
   */
  Optional<TableSnapshotSummary> collect(AmoroTable<?> table, TableSnapshotSummary previous)
      throws IOException;
}
