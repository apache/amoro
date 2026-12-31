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

package org.apache.amoro.utils;

import org.apache.iceberg.util.ThreadPools;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public class TestIcebergThreadPools {

  /**
   * The pools are process-wide and can be initialized only once, and this test checks the state
   * before and after the first initialization. Start and end with no pools, so the test does not
   * depend on running first in its JVM.
   */
  @Before
  @After
  public void resetPools() throws Exception {
    Map<String, ExecutorService> pools = staticMap("POOLS");
    pools.values().forEach(ExecutorService::shutdownNow);
    pools.clear();
    staticMap("POOL_SIZES").clear();
  }

  @SuppressWarnings("unchecked")
  private static <V> Map<String, V> staticMap(String name) throws Exception {
    Field field = IcebergThreadPools.class.getDeclaredField(name);
    field.setAccessible(true);
    return (Map<String, V>) field.get(null);
  }

  @Test
  public void testDefaultPoolsAndInitialization() throws Exception {
    ExecutorService workerPool = ThreadPools.getWorkerPool();
    Assert.assertSame(workerPool, IcebergThreadPools.getPlanningExecutor());
    Assert.assertSame(workerPool, IcebergThreadPools.getCommitExecutor());
    Assert.assertSame(workerPool, IcebergThreadPools.getThreadPool("unregistered-test-pool"));

    IcebergThreadPools.newThreadPool("registered-test-pool", 1);
    ExecutorService registeredPool = IcebergThreadPools.getThreadPool("registered-test-pool");
    Assert.assertNotSame(workerPool, registeredPool);
    IcebergThreadPools.newThreadPool("registered-test-pool", 2);
    Assert.assertSame(registeredPool, IcebergThreadPools.getThreadPool("registered-test-pool"));

    IcebergThreadPools.init(1, 1);
    IcebergThreadPools.initMaintenanceThreadPool(1);

    ExecutorService planningPool = IcebergThreadPools.getPlanningExecutor();
    ExecutorService commitPool = IcebergThreadPools.getCommitExecutor();
    ExecutorService maintenancePool = IcebergThreadPools.getMaintenanceExecutor();
    Assert.assertNotSame(workerPool, planningPool);
    Assert.assertNotSame(workerPool, commitPool);
    Assert.assertNotSame(workerPool, maintenancePool);
    Assert.assertNotSame(planningPool, commitPool);
    Assert.assertNotSame(planningPool, maintenancePool);
    Assert.assertNotSame(commitPool, maintenancePool);
    Assert.assertTrue(
        planningPool
            .submit(() -> Thread.currentThread().getName())
            .get(10, TimeUnit.SECONDS)
            .startsWith("iceberg-planning-pool-"));
    Assert.assertTrue(
        commitPool
            .submit(() -> Thread.currentThread().getName())
            .get(10, TimeUnit.SECONDS)
            .startsWith("iceberg-commit-pool-"));
    Assert.assertTrue(
        maintenancePool
            .submit(() -> Thread.currentThread().getName())
            .get(10, TimeUnit.SECONDS)
            .startsWith("iceberg-maintenance-pool-"));

    IcebergThreadPools.init(2, 2);
    IcebergThreadPools.initMaintenanceThreadPool(2);
    Assert.assertSame(planningPool, IcebergThreadPools.getPlanningExecutor());
    Assert.assertSame(commitPool, IcebergThreadPools.getCommitExecutor());
    Assert.assertSame(maintenancePool, IcebergThreadPools.getMaintenanceExecutor());
    Assert.assertThrows(
        IllegalArgumentException.class, () -> IcebergThreadPools.initMaintenanceThreadPool(0));
  }
}
