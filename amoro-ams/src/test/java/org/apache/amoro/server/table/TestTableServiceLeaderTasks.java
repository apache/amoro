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

package org.apache.amoro.server.table;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.amoro.client.AmsServerInfo;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.server.AmoroManagementConf;
import org.apache.amoro.server.BucketAssignStore;
import org.apache.amoro.server.catalog.CatalogManager;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.SqlSessionFactoryProvider;
import org.apache.amoro.table.TableRuntimeFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class TestTableServiceLeaderTasks extends PersistentBase {

  private static final long EXPLORE_INTERVAL_MS = 100;

  private CatalogManager catalogManager;
  private TableRuntimeFactory runtimeFactory;

  @BeforeEach
  public void setUp() {
    try {
      SqlSessionFactoryProvider.getInstance().get();
    } catch (IllegalStateException e) {
      new DerbyPersistence();
    }
    catalogManager = mock(CatalogManager.class);
    when(catalogManager.getServerCatalogs()).thenReturn(Collections.emptyList());
    when(catalogManager.listCatalogMetas()).thenReturn(Collections.emptyList());
    runtimeFactory = mock(TableRuntimeFactory.class);
    when(runtimeFactory.accept(any(), any())).thenReturn(Optional.empty());
  }

  @AfterEach
  public void tearDown() {
    catalogManager = null;
    runtimeFactory = null;
  }

  @Test
  public void testLeaderTasksRunOnlyWhileLeadershipIsHeld() throws Exception {
    DefaultTableService service = newService(null, null);
    AtomicInteger explorations = countExplorations();
    service.initialize();

    // Before the node becomes the leader, nothing is explored.
    Thread.sleep(EXPLORE_INTERVAL_MS * 5);
    assertEquals(0, explorations.get());

    service.startLeaderTasks();
    assertTrue(waitFor(() -> explorations.get() >= 2, 10_000), "leader tasks did not run");

    // Losing leadership stops the periodic exploration; a cycle already in flight may finish.
    service.stopLeaderTasks();
    int explorationsWhenStopped = explorations.get();
    Thread.sleep(EXPLORE_INTERVAL_MS * 8);
    assertTrue(
        explorations.get() - explorationsWhenStopped <= 1,
        "exploration kept running after leadership was lost");

    // Regaining leadership must resume exploration with the same service instance.
    int settled = explorations.get();
    service.startLeaderTasks();
    assertTrue(waitFor(() -> explorations.get() > settled, 10_000), "leader tasks did not resume");
    service.dispose();
  }

  @Test
  public void testStartLeaderTasksIsIdempotent() throws Exception {
    DefaultTableService service = newService(null, null);
    AtomicInteger explorations = countExplorations();
    service.initialize();

    service.startLeaderTasks();
    service.startLeaderTasks();
    // Two registered periodic tasks would make the exploration count grow about twice as fast.
    assertTrue(waitFor(() -> explorations.get() >= 2, 10_000));
    int first = explorations.get();
    Thread.sleep(EXPLORE_INTERVAL_MS * 5);
    assertTrue(explorations.get() - first <= 8, "leader tasks were scheduled more than once");
    service.dispose();
  }

  @Test
  public void testExplorationIsSkippedWhenBucketsAreShardedAndLeadershipIsNotHeld()
      throws Exception {
    BucketAssignStore bucketAssignStore = mock(BucketAssignStore.class);
    AtomicInteger explorations = countExplorations();
    DefaultTableService service = newService(mock(AmsServerInfo.class), bucketAssignStore);
    service.initialize();

    // A follower never explores, whether asked directly or by a leftover scheduler run.
    service.exploreTableRuntimes();
    Thread.sleep(EXPLORE_INTERVAL_MS * 5);
    assertEquals(0, explorations.get());

    service.startLeaderTasks();
    assertTrue(waitFor(() -> explorations.get() >= 2, 10_000), "leader tasks did not run");

    service.stopLeaderTasks();
    Thread.sleep(EXPLORE_INTERVAL_MS * 8);
    int settled = explorations.get();
    service.exploreTableRuntimes();
    assertEquals(settled, explorations.get());
    service.dispose();
  }

  private DefaultTableService newService(
      AmsServerInfo selfServerInfo, BucketAssignStore bucketAssignStore) {
    Configurations configuration = new Configurations();
    configuration.set(
        AmoroManagementConf.REFRESH_EXTERNAL_CATALOGS_INTERVAL,
        Duration.ofMillis(EXPLORE_INTERVAL_MS));
    // Keep the bucket sync scheduler idle so that it does not touch the store during the tests.
    configuration.set(AmoroManagementConf.HA_BUCKET_TABLE_SYNC_INTERVAL, Duration.ofHours(1));
    return new DefaultTableService(
        configuration, catalogManager, runtimeFactory, selfServerInfo, bucketAssignStore);
  }

  private AtomicInteger countExplorations() {
    AtomicInteger explorations = new AtomicInteger();
    when(catalogManager.getServerCatalogs())
        .thenAnswer(
            invocation -> {
              explorations.incrementAndGet();
              return Collections.emptyList();
            });
    return explorations;
  }

  private static boolean waitFor(BooleanSupplier condition, long timeoutMs)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) {
        return false;
      }
      Thread.sleep(10);
    }
    return true;
  }
}
