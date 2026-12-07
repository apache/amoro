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
import org.apache.amoro.config.Configurations;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.CuratorFramework;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.amoro.shade.zookeeper3.org.apache.curator.retry.ExponentialBackoffRetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Factory for creating BucketAssignStore implementations based on HA configuration.
 *
 * <p>Supports different storage backends (ZK, database) according to HA type. This factory is
 * independent of {@link org.apache.amoro.server.ha.HighAvailabilityContainer} — bucket assignment
 * storage and leader election are separate concerns. They still share the {@code ha.*}
 * configuration: the store of a cluster must see the nodes of that cluster, so the leader elected
 * by the HA container can assign buckets to them.
 *
 * <p>With ZooKeeper, both use their own client and session on the same address, under separate
 * paths of the same namespace ({@code /leader} for the election, {@code /nodes} and {@code
 * /bucket-assignments} for this store). ZooKeeper authentication is only set up by the HA
 * container, through process-wide system properties, so the HA container must be created before
 * this factory is used in a Kerberized cluster.
 */
public final class BucketAssignStoreFactory {
  private static final Logger LOG = LoggerFactory.getLogger(BucketAssignStoreFactory.class);

  private BucketAssignStoreFactory() {}

  /**
   * Creates a BucketAssignStore based on the given configuration.
   *
   * @param conf service configuration
   * @return a BucketAssignStore implementation according to HA type
   * @throws IllegalArgumentException if HA type is unsupported
   * @throws RuntimeException if the ZK store cannot be created
   */
  public static BucketAssignStore create(Configurations conf) {
    String haType = conf.getString(AmoroManagementConf.HA_TYPE).toLowerCase();
    String clusterName = conf.getString(AmoroManagementConf.HA_CLUSTER_NAME);

    switch (haType) {
      case AmoroManagementConf.HA_TYPE_ZK:
        String zkAddress = conf.getString(AmoroManagementConf.HA_ZOOKEEPER_ADDRESS);
        int sessionTimeoutMs =
            (int) conf.get(AmoroManagementConf.HA_ZOOKEEPER_SESSION_TIMEOUT).toMillis();
        int connectionTimeoutMs =
            (int) conf.get(AmoroManagementConf.HA_ZOOKEEPER_CONNECTION_TIMEOUT).toMillis();
        CuratorFramework zkClient =
            CuratorFrameworkFactory.builder()
                .connectString(zkAddress)
                .sessionTimeoutMs(sessionTimeoutMs)
                .connectionTimeoutMs(connectionTimeoutMs)
                .retryPolicy(new ExponentialBackoffRetry(1000, 3))
                .build();
        zkClient.start();
        LOG.info("Creating ZkBucketAssignStore for cluster: {}", clusterName);
        return new ZkBucketAssignStore(zkClient, clusterName);

      case AmoroManagementConf.HA_TYPE_DATABASE:
        // The node heartbeat reuses the lease settings: the interval says how often a node
        // refreshes its heartbeat, the TTL how long a node survives without refreshing it.
        long nodeHeartbeatTtlMs = conf.get(AmoroManagementConf.HA_LEASE_TTL).toMillis();
        long heartbeatIntervalMs = conf.get(AmoroManagementConf.HA_HEARTBEAT_INTERVAL).toMillis();
        LOG.info("Creating DBBucketAssignStore for cluster: {}", clusterName);
        return new DBBucketAssignStore(clusterName, nodeHeartbeatTtlMs, heartbeatIntervalMs);

      default:
        throw new IllegalArgumentException(
            "Unsupported ha.type: " + haType + ", only 'zk' or 'database' are allowed");
    }
  }

  /**
   * Builds the server info this AMS node registers itself with. Nodes are identified by the exposed
   * host and the optimizing Thrift port, so it must be derived from the configuration instead of
   * being asked from the HA container.
   *
   * @param conf service configuration
   * @return the server info of the current node
   */
  public static AmsServerInfo buildSelfServerInfo(Configurations conf) {
    AmsServerInfo serverInfo = new AmsServerInfo();
    serverInfo.setHost(conf.getString(AmoroManagementConf.SERVER_EXPOSE_HOST));
    serverInfo.setThriftBindPort(
        conf.getInteger(AmoroManagementConf.OPTIMIZING_SERVICE_THRIFT_BIND_PORT));
    serverInfo.setRestBindPort(conf.getInteger(AmoroManagementConf.HTTP_SERVER_PORT));
    return serverInfo;
  }
}
