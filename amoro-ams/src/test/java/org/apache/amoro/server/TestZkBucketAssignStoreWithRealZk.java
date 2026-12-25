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

import org.apache.amoro.client.AmsServerInfo;
import org.apache.amoro.properties.AmsHAProperties;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.CuratorFramework;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.retry.ExponentialBackoffRetry;
import org.apache.amoro.shade.zookeeper3.org.apache.zookeeper.CreateMode;
import org.apache.amoro.utils.JacksonUtil;
import org.apache.curator.test.TestingServer;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Integration test for {@link ZkBucketAssignStore} against a real ZooKeeper server (embedded via
 * curator-test). Covers the scenario called out in review: node registration followed by bucket
 * assignment on a fresh cluster. Registration uses a dedicated ephemeral path; assignments are
 * persistent children under the bucket-assignments path. ZooKeeper rejects children of ephemeral
 * nodes with NoChildrenForEphemeralsException, so this test would fail if registration were
 * co-located with assignment storage.
 */
public class TestZkBucketAssignStoreWithRealZk {

  private static final String NODES_PATH = AmsHAProperties.getNodesPath("test-cluster");

  private TestingServer zkServer;
  private CuratorFramework zkClient;
  private ZkBucketAssignStore assignStore;
  private AmsServerInfo node1;

  @Before
  public void setUp() throws Exception {
    zkServer = new TestingServer();
    zkServer.start();
    zkClient =
        CuratorFrameworkFactory.newClient(
            zkServer.getConnectString(), new ExponentialBackoffRetry(1000, 3));
    zkClient.start();
    assignStore = new ZkBucketAssignStore(zkClient, "test-cluster");

    node1 = new AmsServerInfo();
    node1.setHost("127.0.0.1");
    node1.setThriftBindPort(1260);
    node1.setRestBindPort(1630);
  }

  @After
  public void tearDown() throws Exception {
    if (assignStore != null) {
      try {
        assignStore.removeAssignments(node1);
      } catch (Exception e) {
        // ignore
      }
    }
    if (zkClient != null) {
      zkClient.close();
    }
    if (zkServer != null) {
      zkServer.close();
    }
  }

  /** Fresh cluster: register first, then save assignments. Must not throw. */
  @Test
  public void testRegisterThenAssignOnFreshCluster() throws Exception {
    assignStore.registerNode(node1);

    List<String> bucketIds = Arrays.asList("1", "2", "3");
    assignStore.saveAssignments(node1, bucketIds);

    List<AmsServerInfo> aliveNodes = assignStore.getAliveNodes();
    Assert.assertEquals(1, aliveNodes.size());
    Assert.assertEquals(node1.getHost(), aliveNodes.get(0).getHost());
    Assert.assertEquals(node1.getThriftBindPort(), aliveNodes.get(0).getThriftBindPort());

    // Registration must be a single ephemeral node in the nodes path, not under
    // bucket-assignments
    List<String> registrations = zkClient.getChildren().forPath(NODES_PATH);
    Assert.assertEquals(1, registrations.size());
    Assert.assertTrue(
        "Registration should use the sequential node- prefix: " + registrations,
        registrations.get(0).startsWith("node-"));
    Assert.assertNotEquals(
        "Registration node should be ephemeral",
        0,
        zkClient
            .checkExists()
            .forPath(NODES_PATH + "/" + registrations.get(0))
            .getEphemeralOwner());
  }

  /** Registration and assignments live in separate ZK paths. */
  @Test
  public void testRegistrationAndAssignmentsUseSeparatePaths() throws Exception {
    assignStore.registerNode(node1);
    assignStore.saveAssignments(node1, Arrays.asList("1", "2"));

    String assignmentsPath = AmsHAProperties.getBucketAssignmentsPath("test-cluster");
    String nodeKey = node1.getHost() + ":" + node1.getThriftBindPort();

    // /nodes has one registration (ephemeral)
    Assert.assertEquals(1, zkClient.getChildren().forPath(NODES_PATH).size());
    // /bucket-assignments/{nodeKey}/assignments exists (persistent assignment)
    Assert.assertNotNull(zkClient.checkExists().forPath(assignmentsPath + "/" + nodeKey));
    Assert.assertNotNull(
        zkClient.checkExists().forPath(assignmentsPath + "/" + nodeKey + "/assignments"));
    Assert.assertNotNull(
        zkClient.checkExists().forPath(assignmentsPath + "/" + nodeKey + "/last-update-time"));
    // No ephemeral node under bucket-assignments/{nodeKey}: data lives in persistent children
    List<String> assignmentChildren =
        zkClient.getChildren().forPath(assignmentsPath + "/" + nodeKey);
    Assert.assertTrue(
        "Assignment subtree should only contain persistent children",
        assignmentChildren.contains("assignments")
            && assignmentChildren.contains("last-update-time"));
  }

  /**
   * Unregistering only drops the membership. The assignments stay so that AmsAssignService can see
   * which buckets the node held and redistribute them.
   */
  @Test
  public void testRemoveNodeKeepsAssignments() throws Exception {
    assignStore.registerNode(node1);
    assignStore.saveAssignments(node1, Arrays.asList("1", "2"));
    Assert.assertTrue(assignStore.getLastUpdateTime(node1) > 0);

    assignStore.removeNode(node1);

    Assert.assertEquals(0, assignStore.getAliveNodes().size());
    Assert.assertEquals(Arrays.asList("1", "2"), assignStore.getAssignments(node1));
    // Reset so that the assigner hands the buckets over without waiting for the offline timeout
    Assert.assertEquals(0, assignStore.getLastUpdateTime(node1));

    String assignmentsPath = AmsHAProperties.getBucketAssignmentsPath("test-cluster");
    String nodeKey = node1.getHost() + ":" + node1.getThriftBindPort();
    Assert.assertTrue(zkClient.getChildren().forPath(NODES_PATH).isEmpty());
    Assert.assertNotNull(zkClient.checkExists().forPath(assignmentsPath + "/" + nodeKey));
  }

  /** Assignment path nodes are persistent, so they survive client restart. */
  @Test
  public void testAssignmentsArePersistent() throws Exception {
    assignStore.registerNode(node1);
    assignStore.saveAssignments(node1, Arrays.asList("1", "2", "3"));

    String assignmentsPath = AmsHAProperties.getBucketAssignmentsPath("test-cluster");
    long ephemeralOwner =
        zkClient
            .checkExists()
            .forPath(assignmentsPath + "/127.0.0.1:1260/assignments")
            .getEphemeralOwner();
    Assert.assertEquals("Assignment node must be persistent", 0, ephemeralOwner);
  }

  /**
   * Upgrade regression: a cluster upgraded from the previous layout has persistent per-node
   * directories under /bucket-assignments (no /nodes registration). Those persistent directories
   * must NOT be reported as alive members, otherwise a crashed node would still be considered alive
   * and its buckets would never be reassigned.
   */
  @Test
  public void testUpgradePersistentAssignmentDirsNotReportedAlive() throws Exception {
    // Simulate the pre-upgrade layout: persistent nodes under /bucket-assignments only,
    // with assignments written by the old code path (parent created implicitly persistent).
    String assignmentsPath = AmsHAProperties.getBucketAssignmentsPath("test-cluster");
    String nodeDir = assignmentsPath + "/127.0.0.1:1260";
    zkClient
        .create()
        .creatingParentsIfNeeded()
        .withMode(CreateMode.PERSISTENT)
        .forPath(nodeDir + "/assignments", "[\"1\",\"2\"]".getBytes(StandardCharsets.UTF_8));

    // The old persistent directory is not a live member
    Assert.assertEquals(
        "Persistent assignment dirs from old layout must not be reported alive",
        0,
        assignStore.getAliveNodes().size());

    // But its assignments are still readable (data survives the upgrade)
    Assert.assertEquals(Arrays.asList("1", "2"), assignStore.getAssignments(node1));

    // After the node re-registers on the new layout, it becomes alive
    assignStore.registerNode(node1);
    Assert.assertEquals(1, assignStore.getAliveNodes().size());
  }

  /**
   * Rolling-upgrade regression: nodes running the previous version register as ephemeral sequential
   * nodes whose server info is only in the payload. Membership is read from the payload, so a
   * leader on this version must discover them, and never report a registration whose payload cannot
   * be parsed.
   */
  @Test
  public void testPreviousVersionRegistrationIsDiscovered() throws Exception {
    // Written exactly as the previous ZkHighAvailabilityContainer registers a node
    AmsServerInfo oldNode = new AmsServerInfo();
    oldNode.setHost("127.0.0.2");
    oldNode.setThriftBindPort(1261);
    oldNode.setRestBindPort(1631);
    zkClient
        .create()
        .creatingParentsIfNeeded()
        .withMode(CreateMode.EPHEMERAL_SEQUENTIAL)
        .forPath(
            NODES_PATH + "/node-",
            JacksonUtil.toJSONString(oldNode).getBytes(StandardCharsets.UTF_8));
    // A registration without any server info must be skipped
    zkClient
        .create()
        .creatingParentsIfNeeded()
        .withMode(CreateMode.PERSISTENT)
        .forPath(NODES_PATH + "/not-a-registration", new byte[0]);
    assignStore.registerNode(node1);

    List<AmsServerInfo> aliveNodes = assignStore.getAliveNodes();
    Assert.assertEquals(2, aliveNodes.size());
    Assert.assertTrue(aliveNodes.stream().anyMatch(info -> info.getThriftBindPort() == 1261));
    Assert.assertTrue(aliveNodes.stream().anyMatch(info -> info.getThriftBindPort() == 1260));
  }

  /**
   * Crash regression: when a node's ZK session dies (node crash), its ephemeral registration
   * disappears and it must be dropped from the alive list so its buckets can be reassigned, even
   * though its persistent assignment data still exists.
   */
  @Test
  public void testCrashedNodeDroppedFromAliveList() throws Exception {
    // Use a second client to register a node that will "crash" independently
    CuratorFramework crashingClient =
        CuratorFrameworkFactory.newClient(
            zkServer.getConnectString(), 3000, 3000, new ExponentialBackoffRetry(1000, 3));
    crashingClient.start();
    ZkBucketAssignStore crashingStore = new ZkBucketAssignStore(crashingClient, "test-cluster");

    AmsServerInfo node2 = new AmsServerInfo();
    node2.setHost("127.0.0.2");
    node2.setThriftBindPort(1261);
    node2.setRestBindPort(1631);

    // node1 (stable) and node2 (will crash) both register and hold assignments
    assignStore.registerNode(node1);
    crashingStore.registerNode(node2);
    assignStore.saveAssignments(node1, Arrays.asList("1", "2"));
    crashingStore.saveAssignments(node2, Arrays.asList("3", "4"));

    Assert.assertEquals(2, assignStore.getAliveNodes().size());

    // Simulate node2's crash: close its ZK client so the session ends and the ephemeral
    // registration is removed by ZooKeeper. Persistent assignment data is intentionally
    // left behind so the assign service can reclaim and redistribute its buckets.
    crashingClient.close();

    // Wait for the session to end and the ephemeral registration to disappear
    waitForRegistrationCount(1, 15000);

    // node2 is gone from the alive list even though its persistent assignments remain
    List<AmsServerInfo> aliveNodes = assignStore.getAliveNodes();
    Assert.assertEquals("Crashed node must be dropped from alive list", 1, aliveNodes.size());
    Assert.assertEquals(node1.getThriftBindPort(), aliveNodes.get(0).getThriftBindPort());

    // Its assignment data is still there so the assign service can reclaim and redistribute it
    Assert.assertEquals(
        "Crashed node's assignments must remain readable for redistribution",
        Arrays.asList("3", "4"),
        assignStore.getAssignments(node2));
  }

  /**
   * Fast-restart regression: a node restarts while the ephemeral registration of its previous
   * session is still there. Each session gets its own registration, so nothing collides, the node
   * is reported exactly once, and it stays alive when the previous session finally ends.
   */
  @Test
  public void testRestartWhileOldRegistrationExists() throws Exception {
    // The "previous life" of the node, whose session has not expired yet
    assignStore.registerNode(node1);

    CuratorFramework restartedClient = newClient();
    restartedClient.start();
    CuratorFramework observerClient = newClient();
    observerClient.start();
    try {
      ZkBucketAssignStore restartedStore = new ZkBucketAssignStore(restartedClient, "test-cluster");
      ZkBucketAssignStore observerStore = new ZkBucketAssignStore(observerClient, "test-cluster");

      restartedStore.registerNode(node1);
      Assert.assertEquals(
          "Each session has its own registration",
          2,
          observerClient.getChildren().forPath(NODES_PATH).size());
      Assert.assertEquals(
          "Registered twice, but still a single node", 1, observerStore.getAliveNodes().size());

      // The previous session ends
      zkClient.close();

      waitForRegistrationCount(observerClient, 1, 15000);
      List<AmsServerInfo> aliveNodes = observerStore.getAliveNodes();
      Assert.assertEquals(
          "Node must remain alive after fast restart with new session", 1, aliveNodes.size());
      Assert.assertEquals(node1.getThriftBindPort(), aliveNodes.get(0).getThriftBindPort());

      // The restarted node unregisters itself: only its own registration is removed
      restartedStore.removeNode(node1);
      Assert.assertTrue(observerClient.getChildren().forPath(NODES_PATH).isEmpty());
      Assert.assertEquals(0, observerStore.getAliveNodes().size());
    } finally {
      restartedClient.close();
      observerClient.close();
    }
  }

  /**
   * Session-loss regression: a lost ZK session silently removes the ephemeral registration. After
   * the client reconnects the node must register again, otherwise it would be considered dead for
   * the rest of its lifetime.
   */
  @Test
  public void testReconnectReRegistersLostRegistration() throws Exception {
    assignStore.registerNode(node1);
    // Emulate what a session loss leaves behind: the registration is gone
    Assert.assertEquals(1, zkClient.getChildren().forPath(NODES_PATH).size());
    for (String registration : zkClient.getChildren().forPath(NODES_PATH)) {
      zkClient.delete().forPath(NODES_PATH + "/" + registration);
    }
    Assert.assertEquals(0, assignStore.getAliveNodes().size());

    assignStore.reRegisterIfMissing();

    List<AmsServerInfo> aliveNodes = assignStore.getAliveNodes();
    Assert.assertEquals(1, aliveNodes.size());
    Assert.assertEquals(node1.getThriftBindPort(), aliveNodes.get(0).getThriftBindPort());

    // An unregistered node must not come back on reconnect
    assignStore.removeNode(node1);
    assignStore.reRegisterIfMissing();
    Assert.assertEquals(0, assignStore.getAliveNodes().size());
  }

  private CuratorFramework newClient() {
    return CuratorFrameworkFactory.newClient(
        zkServer.getConnectString(), 3000, 3000, new ExponentialBackoffRetry(1000, 3));
  }

  /** Waits until the nodes path holds exactly {@code expected} registrations, then fails. */
  private void waitForRegistrationCount(CuratorFramework client, int expected, long timeoutMs)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    int last = -1;
    while (System.currentTimeMillis() < deadline) {
      last = client.getChildren().forPath(NODES_PATH).size();
      if (last == expected) {
        return;
      }
      Thread.sleep(200);
    }
    Assert.assertEquals("Unexpected number of registrations under " + NODES_PATH, expected, last);
  }

  private void waitForRegistrationCount(int expected, long timeoutMs) throws Exception {
    waitForRegistrationCount(zkClient, expected, timeoutMs);
  }
}
