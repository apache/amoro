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

import org.apache.amoro.ServerTableIdentifier;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

public interface TableRuntimeStore {

  ServerTableIdentifier getTableIdentifier();

  String getGroupName();

  Map<String, String> getTableConfig();

  int getStatusCode();

  <T> T getState(StateKey<T> key);

  void dispose();

  void synchronizedInvoke(Runnable runnable);

  TableRuntimeOperation begin();

  /** Persist independently collected file statistics without changing optimization state. */
  default void syncFileStatistics(int count, long size) {
    begin().updateTableSummary(summary -> summary.updateFileStatistics(count, size)).commit();
  }

  interface TableRuntimeOperation {
    <T> TableRuntimeOperation updateState(StateKey<T> key, Function<T, T> updater);

    TableRuntimeOperation updateGroup(Function<String, String> updater);

    TableRuntimeOperation updateStatusCode(Function<Integer, Integer> updater);

    TableRuntimeOperation updateTableConfig(Consumer<Map<String, String>> updater);

    TableRuntimeOperation updateTableSummary(Consumer<TableSummary> updater);

    void commit();
  }
}
