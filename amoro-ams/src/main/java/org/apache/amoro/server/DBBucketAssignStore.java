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
import org.apache.amoro.server.persistence.BucketAssignmentMeta;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.mapper.BucketAssignMapper;
import org.apache.amoro.shade.guava32.com.google.common.util.concurrent.ThreadFactoryBuilder;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.core.type.TypeReference;
import org.apache.amoro.utils.JacksonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Database-backed implementation of BucketAssignStore for HA_TYPE_DATABASE. Stores bucket
 * assignments in the {@code bucket_assignments} table, keyed by cluster name and node key
 * (host:thriftBindPort).
 *
 * <p>Each row carries both the node's membership ({@code node_heartbeat_ts}, written only by the
 * owning node) and its bucket assignments ({@code assignments_json}, written only by the leader).
 * Unregistering a node clears its heartbeat but keeps the assignments, so the leader can still see
 * which buckets the node held and redistribute them.
 */
public class DBBucketAssignStore extends PersistentBase implements BucketAssignStore {

  private static final Logger LOG = LoggerFactory.getLogger(DBBucketAssignStore.class);
  private static final TypeReference<List<String>> LIST_STRING_TYPE =
      new TypeReference<List<String>>() {};

  private final String clusterName;
  private final long nodeHeartbeatTtlMs;
  private final long heartbeatIntervalMs;
  private final Object heartbeatLock = new Object();
  private ScheduledExecutorService heartbeatExecutor;

  /** Server info passed to {@link #registerNode}; null once the node is unregistered. */
  private volatile AmsServerInfo selfServerInfo;

  public DBBucketAssignStore(
      String clusterName, long nodeHeartbeatTtlMs, long heartbeatIntervalMs) {
    this.clusterName = clusterName;
    this.nodeHeartbeatTtlMs = nodeHeartbeatTtlMs;
    this.heartbeatIntervalMs = heartbeatIntervalMs;
  }

  @Override
  public void saveAssignments(AmsServerInfo nodeInfo, List<String> bucketIds)
      throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    String serverInfoJson = JacksonUtil.toJSONString(nodeInfo);
    String assignmentsJson =
        JacksonUtil.toJSONString(bucketIds != null ? bucketIds : new ArrayList<>());
    long now = System.currentTimeMillis();
    try {
      // Use atomic operation: try insert first, if failed then update. The heartbeat is left at
      // 0 on insert: only the owning node may mark itself alive.
      try {
        doAs(
            BucketAssignMapper.class,
            mapper ->
                mapper.insert(
                    new BucketAssignmentMeta(
                        clusterName, nodeKey, serverInfoJson, assignmentsJson, now, 0L)));
      } catch (Exception insertException) {
        // If insert failed (record already exists), then perform update
        doAsExisted(
            BucketAssignMapper.class,
            mapper -> mapper.update(clusterName, nodeKey, serverInfoJson, assignmentsJson, now),
            () ->
                new BucketAssignStoreException(
                    "Failed to save bucket assignments for node " + nodeKey, insertException));
      }
      LOG.debug("Saved bucket assignments for node {}: {}", nodeKey, bucketIds);
    } catch (Exception e) {
      LOG.error("Failed to save bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to save bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public List<String> getAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    try {
      BucketAssignmentMeta meta =
          getAs(BucketAssignMapper.class, mapper -> mapper.selectByNode(clusterName, nodeKey));
      if (meta == null
          || meta.getAssignmentsJson() == null
          || meta.getAssignmentsJson().isEmpty()) {
        return new ArrayList<>();
      }
      return JacksonUtil.parseObject(meta.getAssignmentsJson(), LIST_STRING_TYPE);
    } catch (Exception e) {
      LOG.error("Failed to get bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to get bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public void removeAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    try {
      doAs(BucketAssignMapper.class, mapper -> mapper.deleteByNode(clusterName, nodeKey));
      LOG.debug("Removed bucket assignments for node {}", nodeKey);
    } catch (Exception e) {
      LOG.error("Failed to remove bucket assignments for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to remove bucket assignments for node " + nodeKey, e);
    }
  }

  @Override
  public void registerNode(AmsServerInfo serverInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(serverInfo);
    try {
      upsertNodeHeartbeat(serverInfo);
      LOG.debug("Registered node {} in bucket_assignments", nodeKey);
    } catch (BucketAssignStoreException e) {
      throw e;
    } catch (Exception e) {
      LOG.error("Failed to register node {}", nodeKey, e);
      throw new BucketAssignStoreException("Failed to register node " + nodeKey, e);
    }
    selfServerInfo = serverInfo;
    startHeartbeat();
  }

  @Override
  public void removeNode(AmsServerInfo serverInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(serverInfo);
    // Only the membership is removed. Stop renewing the heartbeat and reset it so the leader stops
    // seeing this node; the assignments are deliberately kept for redistribution. The last update
    // time is reset first: AmsAssignService treats a node that is absent from the alive list with
    // no last update time as offline immediately, so the buckets are handed over on the leader's
    // next run instead of after the offline timeout.
    selfServerInfo = null;
    stopHeartbeat();
    try {
      updateAs(
          BucketAssignMapper.class,
          mapper -> mapper.updateLastUpdateTime(clusterName, nodeKey, 0L));
      updateAs(BucketAssignMapper.class, mapper -> mapper.resetNodeHeartbeat(clusterName, nodeKey));
      LOG.debug("Unregistered node {} from bucket_assignments", nodeKey);
    } catch (Exception e) {
      LOG.error("Failed to unregister node {}", nodeKey, e);
      throw new BucketAssignStoreException("Failed to unregister node " + nodeKey, e);
    }
  }

  @Override
  public Map<AmsServerInfo, List<String>> getAllAssignments() throws BucketAssignStoreException {
    try {
      List<BucketAssignmentMeta> rows =
          getAs(BucketAssignMapper.class, mapper -> mapper.selectAllByCluster(clusterName));
      Map<AmsServerInfo, List<String>> result = new HashMap<>();
      for (BucketAssignmentMeta meta : rows) {
        if (meta.getAssignmentsJson() == null || meta.getAssignmentsJson().isEmpty()) {
          continue;
        }
        List<String> bucketIds =
            JacksonUtil.parseObject(meta.getAssignmentsJson(), LIST_STRING_TYPE);
        if (bucketIds == null || bucketIds.isEmpty()) {
          continue;
        }
        AmsServerInfo nodeInfo = parseNodeInfo(meta);
        result.put(nodeInfo, bucketIds);
      }
      return result;
    } catch (Exception e) {
      LOG.error("Failed to get all bucket assignments", e);
      throw new BucketAssignStoreException("Failed to get all bucket assignments", e);
    }
  }

  @Override
  public long getLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    try {
      BucketAssignmentMeta meta =
          getAs(BucketAssignMapper.class, mapper -> mapper.selectByNode(clusterName, nodeKey));
      if (meta == null || meta.getLastUpdateTime() == null) {
        return 0;
      }
      return meta.getLastUpdateTime();
    } catch (Exception e) {
      LOG.error("Failed to get last update time for node {}", nodeKey, e);
      throw new BucketAssignStoreException("Failed to get last update time for node " + nodeKey, e);
    }
  }

  @Override
  public void updateLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(nodeInfo);
    long now = System.currentTimeMillis();
    try {
      Long updated =
          updateAs(
              BucketAssignMapper.class,
              mapper -> mapper.updateLastUpdateTime(clusterName, nodeKey, now));
      if (updated != null && updated == 0) {
        // Row may not exist; insert a minimal row so last_update_time is stored. The heartbeat
        // is left at 0: only the owning node may mark itself alive.
        doAs(
            BucketAssignMapper.class,
            mapper ->
                mapper.insert(new BucketAssignmentMeta(clusterName, nodeKey, null, null, now, 0L)));
      }
    } catch (Exception e) {
      LOG.error("Failed to update last update time for node {}", nodeKey, e);
      throw new BucketAssignStoreException(
          "Failed to update last update time for node " + nodeKey, e);
    }
  }

  @Override
  public List<AmsServerInfo> getAliveNodes() throws BucketAssignStoreException {
    try {
      long cutoff = System.currentTimeMillis() - nodeHeartbeatTtlMs;
      List<BucketAssignmentMeta> rows =
          getAs(BucketAssignMapper.class, mapper -> mapper.selectAllByCluster(clusterName));
      List<AmsServerInfo> nodes = new ArrayList<>();
      for (BucketAssignmentMeta meta : rows) {
        Long heartbeatTs = meta.getNodeHeartbeatTs();
        if (heartbeatTs == null || heartbeatTs < cutoff) {
          LOG.debug(
              "Skipping stale node key={}, node_heartbeat_ts={}", meta.getNodeKey(), heartbeatTs);
          continue;
        }
        AmsServerInfo nodeInfo = parseNodeInfo(meta);
        if (nodeInfo.getThriftBindPort() != null && nodeInfo.getThriftBindPort() > 0) {
          nodes.add(nodeInfo);
        }
      }
      return nodes;
    } catch (Exception e) {
      LOG.error("Failed to get alive nodes", e);
      throw new BucketAssignStoreException("Failed to get alive nodes", e);
    }
  }

  private static String getNodeKey(AmsServerInfo nodeInfo) {
    return nodeInfo.getHost() + ":" + nodeInfo.getThriftBindPort();
  }

  private static AmsServerInfo parseNodeInfo(BucketAssignmentMeta meta) {
    if (meta.getServerInfoJson() != null && !meta.getServerInfoJson().isEmpty()) {
      try {
        return JacksonUtil.parseObject(meta.getServerInfoJson(), AmsServerInfo.class);
      } catch (Exception e) {
        LOG.warn(
            "Failed to parse server_info_json for node {}, fallback to node_key",
            meta.getNodeKey(),
            e);
      }
    }
    return parseNodeKey(meta.getNodeKey());
  }

  /**
   * Refreshes this node's heartbeat so it is seen as alive, inserting the row on first
   * registration. Called by {@link #registerNode(AmsServerInfo)} and periodically by the heartbeat
   * started there; only the owning node may write {@code node_heartbeat_ts}.
   */
  private void upsertNodeHeartbeat(AmsServerInfo serverInfo) throws BucketAssignStoreException {
    String nodeKey = getNodeKey(serverInfo);
    String serverInfoJson = JacksonUtil.toJSONString(serverInfo);
    long now = System.currentTimeMillis();
    int updated =
        updateAs(
                BucketAssignMapper.class,
                mapper -> mapper.updateNodeHeartbeat(clusterName, nodeKey, now))
            .intValue();
    if (updated > 0) {
      return;
    }
    try {
      doAs(
          BucketAssignMapper.class,
          mapper ->
              mapper.insert(
                  new BucketAssignmentMeta(clusterName, nodeKey, serverInfoJson, null, now, now)));
    } catch (Exception insertException) {
      // Two writers may both see UPDATE == 0 and both attempt the INSERT (e.g. registerNode()
      // racing with the heartbeat task). Complete the registration with a retried UPDATE
      // instead of failing.
      int retried =
          updateAs(
                  BucketAssignMapper.class,
                  mapper -> mapper.updateNodeHeartbeat(clusterName, nodeKey, now))
              .intValue();
      if (retried == 0) {
        // The row vanished between the failed insert and the retry (e.g. a concurrent
        // removeNode); surface the original insert failure.
        throw new BucketAssignStoreException("Failed to register node " + nodeKey, insertException);
      }
      LOG.info(
          "Node {} was concurrently inserted during registration, completed via update retry",
          nodeKey);
    }
  }

  /** Starts the heartbeat task that keeps this node's heartbeat fresh. Idempotent. */
  private void startHeartbeat() {
    synchronized (heartbeatLock) {
      if (heartbeatExecutor != null && !heartbeatExecutor.isShutdown()) {
        return;
      }
      heartbeatExecutor =
          Executors.newSingleThreadScheduledExecutor(
              new ThreadFactoryBuilder()
                  .setNameFormat("bucket-assign-heartbeat-%d")
                  .setDaemon(true)
                  .build());
      heartbeatExecutor.scheduleWithFixedDelay(
          this::renewHeartbeat, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
    }
  }

  private void renewHeartbeat() {
    AmsServerInfo serverInfo = selfServerInfo;
    if (serverInfo == null) {
      return;
    }
    try {
      upsertNodeHeartbeat(serverInfo);
    } catch (Exception e) {
      // Logged and retried on the next beat; the node only drops out if this outlasts the TTL.
      LOG.warn("Failed to renew node heartbeat for node {}", getNodeKey(serverInfo), e);
    }
  }

  private void stopHeartbeat() {
    ScheduledExecutorService executor;
    synchronized (heartbeatLock) {
      executor = heartbeatExecutor;
      heartbeatExecutor = null;
    }
    if (executor == null) {
      return;
    }
    executor.shutdownNow();
    try {
      // A renewal in flight could otherwise re-mark the node as alive right after removeNode()
      // cleared the heartbeat.
      if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
        LOG.warn("Timed out waiting for the node heartbeat task to stop");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static AmsServerInfo parseNodeKey(String nodeKey) {
    String[] parts = nodeKey.split(":");
    if (parts.length != 2) {
      throw new IllegalArgumentException("Invalid node key format: " + nodeKey);
    }
    AmsServerInfo nodeInfo = new AmsServerInfo();
    nodeInfo.setHost(parts[0]);
    nodeInfo.setThriftBindPort(Integer.parseInt(parts[1]));
    return nodeInfo;
  }

  @Override
  public void close() {
    stopHeartbeat();
    // The DataSource itself is shared and managed globally: nothing else to release.
  }
}
