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
import org.apache.amoro.exception.BucketAssignStoreException;
import org.apache.amoro.properties.AmsHAProperties;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.core.type.TypeReference;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.CuratorFramework;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.state.ConnectionState;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.state.ConnectionStateListener;
import org.apache.amoro.shade.zookeeper3.org.apache.zookeeper.CreateMode;
import org.apache.amoro.shade.zookeeper3.org.apache.zookeeper.KeeperException;
import org.apache.amoro.utils.JacksonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * ZooKeeper-based implementation of BucketAssignStore. Bucket assignments are stored as persistent
 * nodes, while ephemeral node membership is tracked in a separate registration path so that
 * ephemeral nodes never carry children (ZooKeeper rejects children of ephemeral nodes with
 * NoChildrenForEphemeralsException):
 *
 * <p>- bucket assignments (persistent):
 * /{namespace}/amoro/ams/bucket-assignments/{nodeKey}/assignments - bucket IDs
 * /{namespace}/amoro/ams/bucket-assignments/{nodeKey}/last-update-time - timestamp
 *
 * <p>- node registration (ephemeral, liveness): /{namespace}/amoro/ams/nodes/node-{sequence}, with
 * the {@link AmsServerInfo} of the registering node as its JSON payload. Each registration gets its
 * own sequential node, so a restarting process never fights a previous session over a fixed path,
 * and membership is discovered from the payload rather than from the node name.
 */
public class ZkBucketAssignStore implements BucketAssignStore {

  private static final Logger LOG = LoggerFactory.getLogger(ZkBucketAssignStore.class);
  private static final String ASSIGNMENTS_SUFFIX = "/assignments";
  private static final String LAST_UPDATE_TIME_SUFFIX = "/last-update-time";
  private static final String REGISTRATION_PREFIX = "node-";
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private static final TypeReference<List<String>> LIST_STRING_TYPE =
      new TypeReference<List<String>>() {};

  private final CuratorFramework zkClient;
  private final String assignmentsBasePath;
  private final String nodesBasePath;
  private final ReRegistrationListener reRegistrationListener = new ReRegistrationListener();

  /**
   * Nodes registered through this store in the current ZK session, keyed by node key and mapped to
   * the ephemeral node that holds the registration.
   */
  private final ConcurrentMap<String, String> registrations = new ConcurrentHashMap<>();

  public ZkBucketAssignStore(CuratorFramework zkClient, String clusterName) {
    this.zkClient = zkClient;
    this.assignmentsBasePath = AmsHAProperties.getBucketAssignmentsPath(clusterName);
    this.nodesBasePath = AmsHAProperties.getNodesPath(clusterName);
    try {
      createPathIfNeeded(assignmentsBasePath);
      createPathIfNeeded(nodesBasePath);
    } catch (Exception e) {
      LOG.error("Failed to create bucket assignments path", e);
      throw new RuntimeException("Failed to initialize ZkBucketAssignStore", e);
    }
    zkClient.getConnectionStateListenable().addListener(reRegistrationListener);
  }

  @Override
  public void saveAssignments(AmsServerInfo nodeInfo, List<String> bucketIds)
      throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String assignmentsPath = assignmentsBasePath + "/" + nodeKey + ASSIGNMENTS_SUFFIX;
    String assignmentsJson = JacksonUtil.toJSONString(bucketIds);
    try {
      if (zkClient.checkExists().forPath(assignmentsPath) != null) {
        zkClient
            .setData()
            .forPath(assignmentsPath, assignmentsJson.getBytes(StandardCharsets.UTF_8));
      } else {
        zkClient
            .create()
            .creatingParentsIfNeeded()
            .withMode(CreateMode.PERSISTENT)
            .forPath(assignmentsPath, assignmentsJson.getBytes(StandardCharsets.UTF_8));
      }
      updateLastUpdateTime(nodeInfo);
      LOG.debug("Saved bucket assignments for node {}: {}", nodeKey, bucketIds);
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to save bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to save bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public List<String> getAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String assignmentsPath = assignmentsBasePath + "/" + nodeKey + ASSIGNMENTS_SUFFIX;
    try {
      if (zkClient.checkExists().forPath(assignmentsPath) == null) {
        return new ArrayList<>();
      }
      byte[] data = zkClient.getData().forPath(assignmentsPath);
      if (data == null || data.length == 0) {
        return new ArrayList<>();
      }
      String assignmentsJson = new String(data, StandardCharsets.UTF_8);
      return OBJECT_MAPPER.readValue(assignmentsJson, LIST_STRING_TYPE);
    } catch (KeeperException.NoNodeException e) {
      return new ArrayList<>();
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to get bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to get bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public void removeAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String nodePath = assignmentsBasePath + "/" + nodeKey;
    try {
      if (zkClient.checkExists().forPath(nodePath) != null) {
        zkClient.delete().deletingChildrenIfNeeded().forPath(nodePath);
        LOG.debug("Removed bucket assignments for node {}", nodeKey);
      }
    } catch (KeeperException.NoNodeException e) {
      // Already deleted, ignore
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to remove bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to remove bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public Map<AmsServerInfo, List<String>> getAllAssignments() throws BucketAssignStoreException {
    Map<AmsServerInfo, List<String>> allAssignments = new HashMap<>();
    try {
      if (zkClient.checkExists().forPath(assignmentsBasePath) == null) {
        return allAssignments;
      }
      List<String> nodeKeys = zkClient.getChildren().forPath(assignmentsBasePath);
      for (String nodeKey : nodeKeys) {
        try {
          AmsServerInfo nodeInfo = parseNodeKey(nodeKey);
          List<String> bucketIds = getAssignments(nodeInfo);
          if (!bucketIds.isEmpty()) {
            allAssignments.put(nodeInfo, bucketIds);
          }
        } catch (BucketAssignStoreException e) {
          throw e;
        } catch (Exception e) {
          LOG.warn("Failed to parse node key or get assignments: {}", nodeKey, e);
        }
      }
    } catch (KeeperException.NoNodeException e) {
      // Path doesn't exist, return empty map
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to get all bucket assignments", e);
      throw new BucketAssignStoreException("Failed to get all bucket assignments", e);
    }
    return allAssignments;
  }

  @Override
  public List<AmsServerInfo> getAliveNodes() throws BucketAssignStoreException {
    // Keyed by host:thriftBindPort so a node that is registered twice (its previous session has
    // not expired yet when it restarts) is reported once.
    Map<String, AmsServerInfo> aliveNodes = new LinkedHashMap<>();
    try {
      if (zkClient.checkExists().forPath(nodesBasePath) == null) {
        return new ArrayList<>();
      }
      List<String> registrations = zkClient.getChildren().forPath(nodesBasePath);
      for (String registration : registrations) {
        String registrationPath = nodesBasePath + "/" + registration;
        try {
          // Membership is read from the registration payload, never from the node name, so
          // registrations written by other AMS versions under this path are discovered too.
          byte[] data = zkClient.getData().forPath(registrationPath);
          if (data == null || data.length == 0) {
            LOG.warn("Skip registration {} because it carries no server info", registrationPath);
            continue;
          }
          AmsServerInfo nodeInfo =
              JacksonUtil.parseObject(
                  new String(data, StandardCharsets.UTF_8), AmsServerInfo.class);
          if (nodeInfo == null
              || nodeInfo.getHost() == null
              || nodeInfo.getHost().isEmpty()
              || nodeInfo.getThriftBindPort() == null
              || nodeInfo.getThriftBindPort() <= 0) {
            LOG.warn("Skip registration {} with invalid server info", registrationPath);
            continue;
          }
          aliveNodes.putIfAbsent(getNodeKey(nodeInfo), nodeInfo);
        } catch (KeeperException.NoNodeException e) {
          // The registration vanished between getChildren and getData: the node is gone.
          LOG.debug("Registration {} disappeared while listing alive nodes", registrationPath);
        } catch (Exception e) {
          LOG.warn("Skip registration {} with unreadable payload", registrationPath, e);
        }
      }
    } catch (KeeperException.NoNodeException e) {
      // path doesn't exist
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to get alive nodes", e);
      throw new BucketAssignStoreException("Failed to get alive nodes", e);
    }
    return new ArrayList<>(aliveNodes.values());
  }

  @Override
  public void registerNode(AmsServerInfo serverInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(serverInfo);
    try {
      // Registration lives in the dedicated membership path, NOT under the bucket-assignments
      // path: ephemeral nodes cannot have children in ZooKeeper, and assignments are stored as
      // children of the per-node path.
      String registeredPath = registrations.get(nodeKey);
      if (registeredPath != null && zkClient.checkExists().forPath(registeredPath) != null) {
        LOG.debug("Node {} is already registered at {}", nodeKey, registeredPath);
        return;
      }
      String createdPath = createRegistration(serverInfo);
      registrations.put(nodeKey, createdPath);
      LOG.info("Registered node {} in ZK at {}", nodeKey, createdPath);
    } catch (Exception e) {
      throw new BucketAssignStoreException("Failed to register node " + nodeKey, e);
    }
  }

  @Override
  public void removeNode(AmsServerInfo serverInfo) throws BucketAssignStoreException {
    // Only the membership is removed. The bucket assignments of this node are deliberately kept
    // so that AmsAssignService can still see which buckets it held and redistribute them. Its
    // last update time is reset first: AmsAssignService treats a node that is absent from the
    // alive list with no last update time as offline immediately, so the buckets are handed over
    // on the leader's next run instead of after the offline timeout.
    resetLastUpdateTime(serverInfo);
    String nodeKey = getNodeKey(serverInfo);
    // Forget the node first so a concurrent reconnect does not register it again.
    String registeredPath = registrations.remove(nodeKey);
    if (registeredPath == null) {
      LOG.debug("Node {} has no registration in this session", nodeKey);
      return;
    }
    try {
      if (zkClient.checkExists().forPath(registeredPath) != null) {
        zkClient.delete().forPath(registeredPath);
        LOG.info("Removed registration of node {} from ZK", nodeKey);
      }
    } catch (KeeperException.NoNodeException e) {
      // Already deleted, ignore
    } catch (Exception e) {
      LOG.error("Failed to remove registration of node {}", nodeKey, e);
      throw new BucketAssignStoreException("Failed to remove registration of node " + nodeKey, e);
    }
  }

  private String createRegistration(AmsServerInfo serverInfo) throws Exception {
    byte[] payload = JacksonUtil.toJSONString(serverInfo).getBytes(StandardCharsets.UTF_8);
    return zkClient
        .create()
        .creatingParentsIfNeeded()
        .withMode(CreateMode.EPHEMERAL_SEQUENTIAL)
        .forPath(nodesBasePath + "/" + REGISTRATION_PREFIX, payload);
  }

  /**
   * Creates a new registration for every node whose current one is gone. Called after the ZooKeeper
   * connection is re-established: ephemeral nodes do not survive a session loss, and without this
   * the node would silently drop out of the membership for the rest of its lifetime.
   */
  void reRegisterIfMissing() {
    for (Map.Entry<String, String> registration : registrations.entrySet()) {
      String nodeKey = registration.getKey();
      try {
        if (zkClient.checkExists().forPath(registration.getValue()) != null) {
          continue;
        }
        String createdPath = createRegistration(parseNodeKey(nodeKey));
        // Keep the new registration only if the node was not unregistered in the meantime
        if (registrations.replace(nodeKey, registration.getValue(), createdPath)) {
          LOG.info("Re-registered node {} in ZK at {} after reconnect", nodeKey, createdPath);
        } else {
          zkClient.delete().forPath(createdPath);
        }
      } catch (Exception e) {
        LOG.warn(
            "Failed to re-register node {} after reconnect, will retry on next reconnect",
            nodeKey,
            e);
      }
    }
  }

  private class ReRegistrationListener implements ConnectionStateListener {

    @Override
    public void stateChanged(CuratorFramework client, ConnectionState newState) {
      if (newState == ConnectionState.RECONNECTED) {
        reRegisterIfMissing();
      }
    }
  }

  @Override
  public long getLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String timePath = assignmentsBasePath + "/" + nodeKey + LAST_UPDATE_TIME_SUFFIX;
    try {
      if (zkClient.checkExists().forPath(timePath) == null) {
        return 0;
      }
      byte[] data = zkClient.getData().forPath(timePath);
      if (data == null || data.length == 0) {
        return 0;
      }
      return Long.parseLong(new String(data, StandardCharsets.UTF_8));
    } catch (KeeperException.NoNodeException e) {
      return 0;
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to get last update time for node {}", nodeKey, e);
      throw new BucketAssignStoreException("Failed to get last update time for node " + nodeKey, e);
    }
  }

  /**
   * Resets the last update time of the node to 0, which tells AmsAssignService to hand over the
   * node's buckets without waiting for the offline timeout. A node the leader never tracked has no
   * last update time node yet and is already reported with 0, so nothing is created for it.
   */
  private void resetLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String timePath = assignmentsBasePath + "/" + nodeKey + LAST_UPDATE_TIME_SUFFIX;
    try {
      if (zkClient.checkExists().forPath(timePath) != null) {
        zkClient.setData().forPath(timePath, "0".getBytes(StandardCharsets.UTF_8));
      }
    } catch (Exception e) {
      LOG.error("Failed to reset last update time for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to reset last update time for node " + nodeKey, e);
    }
  }

  @Override
  public void updateLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String timePath = assignmentsBasePath + "/" + nodeKey + LAST_UPDATE_TIME_SUFFIX;
    long currentTime = System.currentTimeMillis();
    String timeStr = String.valueOf(currentTime);
    try {
      if (zkClient.checkExists().forPath(timePath) != null) {
        zkClient.setData().forPath(timePath, timeStr.getBytes(StandardCharsets.UTF_8));
      } else {
        zkClient
            .create()
            .creatingParentsIfNeeded()
            .withMode(CreateMode.PERSISTENT)
            .forPath(timePath, timeStr.getBytes(StandardCharsets.UTF_8));
      }
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to update last update time for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to update last update time for node " + nodeKey, e);
    }
  }

  private String getNodeKey(AmsServerInfo nodeInfo) {
    return nodeInfo.getHost() + ":" + nodeInfo.getThriftBindPort();
  }

  private AmsServerInfo parseNodeKey(String nodeKey) {
    String[] parts = nodeKey.split(":");
    if (parts.length != 2) {
      throw new IllegalArgumentException("Invalid node key format: " + nodeKey);
    }
    AmsServerInfo nodeInfo = new AmsServerInfo();
    nodeInfo.setHost(parts[0]);
    nodeInfo.setThriftBindPort(Integer.parseInt(parts[1]));
    return nodeInfo;
  }

  private void createPathIfNeeded(String path) throws BucketAssignStoreException {
    try {
      zkClient.create().creatingParentsIfNeeded().withMode(CreateMode.PERSISTENT).forPath(path);
    } catch (KeeperException.NodeExistsException e) {
      // ignore
    } catch (Exception e) {
      throw new BucketAssignStoreException("Failed to create path: " + path, e);
    }
  }

  @Override
  public void close() {
    zkClient.close();
  }
}
