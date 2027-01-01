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

package org.apache.amoro.server;

import static org.apache.amoro.server.AmoroServiceContainer.HAState.FOLLOWER;
import static org.apache.amoro.server.AmoroServiceContainer.HAState.INITIALIZING;
import static org.apache.amoro.server.AmoroServiceContainer.HAState.LEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import org.apache.amoro.client.AmsServerInfo;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.exception.BucketAssignStoreException;
import org.apache.amoro.server.table.TableService;
import org.apache.iceberg.common.DynFields;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

public class TestAmoroServiceContainer {

  private static final String EXPOSED_HOST = "10.0.0.5";
  private static final int OPTIMIZING_PORT = 1261;
  private static final int HTTP_PORT = 1630;

  private static final DynFields.UnboundField<Boolean> MASTER_SLAVE_MODE_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "IS_MASTER_SLAVE_MODE").build();
  private static final DynFields.UnboundField<AmoroServiceContainer.HAState> HA_STATE_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "haState").build();
  private static final DynFields.UnboundField<AmsAssignService> AMS_ASSIGN_SERVICE_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "amsAssignService").build();
  private static final DynFields.UnboundField<BucketAssignStore> BUCKET_ASSIGN_STORE_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "bucketAssignStore").build();
  private static final DynFields.UnboundField<AmsServerInfo> SELF_SERVER_INFO_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "selfServerInfo").build();
  private static final DynFields.UnboundField<Configurations> SERVICE_CONFIG_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "serviceConfig").build();
  private static final DynFields.UnboundField<TableService> TABLE_SERVICE_FIELD =
      DynFields.builder().hiddenImpl(AmoroServiceContainer.class, "tableService").build();

  private boolean originalMasterSlaveMode;

  @BeforeEach
  public void setUp() {
    originalMasterSlaveMode = MASTER_SLAVE_MODE_FIELD.asStatic().get();
    MASTER_SLAVE_MODE_FIELD.asStatic().set(false);
  }

  @AfterEach
  public void tearDown() {
    MASTER_SLAVE_MODE_FIELD.asStatic().set(originalMasterSlaveMode);
  }

  @Test
  public void testStartBaseServicesTransitionsToFollower() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);

    assertEquals(INITIALIZING, serviceContainer.getHaState());
    serviceContainer.startBaseServices();

    verify(serviceContainer).startRestServices();
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  @Test
  public void testFailedBaseServiceStartupRemainsInitializing() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    IllegalStateException startupFailure =
        new IllegalStateException("Failed to start REST service");
    doThrow(startupFailure).when(serviceContainer).startRestServices();

    IllegalStateException thrown =
        assertThrows(IllegalStateException.class, serviceContainer::startBaseServices);

    assertSame(startupFailure, thrown);
    assertEquals(INITIALIZING, serviceContainer.getHaState());
  }

  @Test
  public void testStartBaseServicesDoesNotOverwriteLeaderState() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(LEADER);

    serviceContainer.startBaseServices();

    assertEquals(LEADER, serviceContainer.getHaState());
  }

  @Test
  public void testFailedLeaderServiceStartupCleansUp() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    serviceContainer.startBaseServices();
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);

    AmsAssignService amsAssignService = mock(AmsAssignService.class);
    AMS_ASSIGN_SERVICE_FIELD.bind(serviceContainer).set(amsAssignService);
    IllegalStateException startupFailure =
        new IllegalStateException("Failed to start leader service");
    doThrow(startupFailure).when(amsAssignService).start();
    doCallRealMethod().when(serviceContainer).startLeaderServices();
    doCallRealMethod().when(serviceContainer).stopLeaderServices();

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> {
              try {
                serviceContainer.startLeaderServices();
              } finally {
                serviceContainer.stopLeaderServices();
              }
            });

    assertSame(startupFailure, thrown);
    verify(amsAssignService).stop();
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  /** Gaining and losing leadership is forwarded to the table service, which owns the tasks. */
  @Test
  public void testLeaderServicesStartAndStopTableLeaderTasks() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);
    TableService tableService = mock(TableService.class);
    TABLE_SERVICE_FIELD.bind(serviceContainer).set(tableService);
    doCallRealMethod().when(serviceContainer).startLeaderServices();
    doCallRealMethod().when(serviceContainer).stopLeaderServices();

    serviceContainer.startLeaderServices();

    verify(tableService).startLeaderTasks();
    assertEquals(LEADER, serviceContainer.getHaState());

    serviceContainer.stopLeaderServices();

    verify(tableService).stopLeaderTasks();
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  /** The leader tasks are stopped even when the leader services fail to start. */
  @Test
  public void testFailedLeaderServiceStartupStopsTableLeaderTasks() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    TableService tableService = mock(TableService.class);
    TABLE_SERVICE_FIELD.bind(serviceContainer).set(tableService);
    IllegalStateException startupFailure =
        new IllegalStateException("Failed to start leader service");
    doThrow(startupFailure).when(tableService).startLeaderTasks();
    doCallRealMethod().when(serviceContainer).startLeaderServices();
    doCallRealMethod().when(serviceContainer).stopLeaderServices();

    assertThrows(IllegalStateException.class, serviceContainer::startLeaderServices);

    verify(tableService).stopLeaderTasks();
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  /** Master-slave mode disabled: nodes are never registered, no store is even created. */
  @Test
  public void testStartBaseServicesSkipsNodeRegistrationWhenMasterSlaveModeDisabled()
      throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);

    serviceContainer.startBaseServices();

    verify(serviceContainer, never()).createBucketAssignStore();
    verify(serviceContainer, never()).startOptimizingService();
    assertNull(BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).get());
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  /**
   * Master-slave mode enabled: the node registers itself with the identity derived from the
   * configuration, after the optimizing service is started and before it is reported as follower.
   */
  @Test
  public void testStartBaseServicesRegistersNodeWhenMasterSlaveModeEnabled() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);
    SERVICE_CONFIG_FIELD.bind(serviceContainer).set(serviceConfig());
    BucketAssignStore store = mock(BucketAssignStore.class);
    doReturn(store).when(serviceContainer).createBucketAssignStore();

    serviceContainer.startBaseServices();

    ArgumentCaptor<AmsServerInfo> registered = ArgumentCaptor.forClass(AmsServerInfo.class);
    InOrder inOrder = inOrder(serviceContainer, store);
    inOrder.verify(serviceContainer).startRestServices();
    inOrder.verify(serviceContainer).createBucketAssignStore();
    inOrder.verify(serviceContainer).startOptimizingService();
    inOrder.verify(store).registerNode(registered.capture());
    assertEquals(EXPOSED_HOST, registered.getValue().getHost());
    assertEquals(OPTIMIZING_PORT, registered.getValue().getThriftBindPort());
    assertEquals(HTTP_PORT, registered.getValue().getRestBindPort());
    verify(store).registerNode(any());
    assertSame(store, BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).get());
    assertSame(registered.getValue(), SELF_SERVER_INFO_FIELD.bind(serviceContainer).get());
    assertEquals(FOLLOWER, serviceContainer.getHaState());
  }

  /** A failing registration is not swallowed: it fails the base service startup. */
  @Test
  public void testFailedNodeRegistrationFailsBaseServiceStartup() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(INITIALIZING);
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);
    SERVICE_CONFIG_FIELD.bind(serviceContainer).set(serviceConfig());
    BucketAssignStore store = mock(BucketAssignStore.class);
    doReturn(store).when(serviceContainer).createBucketAssignStore();
    BucketAssignStoreException registrationFailure =
        new BucketAssignStoreException("ZooKeeper is not reachable");
    doThrow(registrationFailure).when(store).registerNode(any());

    BucketAssignStoreException thrown =
        assertThrows(BucketAssignStoreException.class, serviceContainer::startBaseServices);

    assertSame(registrationFailure, thrown);
    assertEquals(INITIALIZING, serviceContainer.getHaState());
  }

  /** Master-slave mode enabled: stopping unregisters the node with the identity it registered. */
  @Test
  public void testStopBaseServicesUnregistersNodeWhenMasterSlaveModeEnabled() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(FOLLOWER);
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);
    BucketAssignStore store = mock(BucketAssignStore.class);
    AmsServerInfo selfServerInfo = new AmsServerInfo();
    BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).set(store);
    SELF_SERVER_INFO_FIELD.bind(serviceContainer).set(selfServerInfo);

    serviceContainer.stopBaseServices();

    InOrder inOrder = inOrder(store);
    inOrder.verify(store).removeNode(selfServerInfo);
    inOrder.verify(store).close();
    assertNull(BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).get());
  }

  /** A failing unregistration must still close the store. */
  @Test
  public void testStopBaseServicesClosesStoreWhenUnregistrationFails() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(FOLLOWER);
    MASTER_SLAVE_MODE_FIELD.asStatic().set(true);
    BucketAssignStore store = mock(BucketAssignStore.class);
    AmsServerInfo selfServerInfo = new AmsServerInfo();
    BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).set(store);
    SELF_SERVER_INFO_FIELD.bind(serviceContainer).set(selfServerInfo);
    doThrow(new BucketAssignStoreException("store is down")).when(store).removeNode(selfServerInfo);

    serviceContainer.stopBaseServices();

    verify(store).removeNode(selfServerInfo);
    verify(store).close();
    assertNull(BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).get());
  }

  /** Master-slave mode disabled: stopping never touches a store. */
  @Test
  public void testStopBaseServicesSkipsStoreWhenMasterSlaveModeDisabled() throws Exception {
    AmoroServiceContainer serviceContainer = mockServiceContainer(FOLLOWER);
    BucketAssignStore store = mock(BucketAssignStore.class);
    BUCKET_ASSIGN_STORE_FIELD.bind(serviceContainer).set(store);

    serviceContainer.stopBaseServices();

    verifyNoInteractions(store);
  }

  private Configurations serviceConfig() {
    Configurations config = new Configurations();
    config.setString(AmoroManagementConf.SERVER_EXPOSE_HOST, EXPOSED_HOST);
    config.setInteger(AmoroManagementConf.OPTIMIZING_SERVICE_THRIFT_BIND_PORT, OPTIMIZING_PORT);
    config.setInteger(AmoroManagementConf.HTTP_SERVER_PORT, HTTP_PORT);
    return config;
  }

  private AmoroServiceContainer mockServiceContainer(AmoroServiceContainer.HAState haState)
      throws Exception {
    AmoroServiceContainer serviceContainer = mock(AmoroServiceContainer.class);
    HA_STATE_FIELD.bind(serviceContainer).set(haState);
    doCallRealMethod().when(serviceContainer).getHaState();
    doCallRealMethod().when(serviceContainer).startBaseServices();
    doCallRealMethod().when(serviceContainer).stopBaseServices();
    return serviceContainer;
  }
}
