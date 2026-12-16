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

import java.util.List;
import java.util.Map;

/**
 * Interface for storing and retrieving bucket ID assignments to AMS nodes. Different
 * implementations can use different storage backends (e.g., ZooKeeper, database).
 *
 * <p>The store is independent of leader election and is used by every node. Methods come in two
 * groups: membership ({@link #registerNode}, {@link #removeNode}, {@link #getAliveNodes}), written
 * by each node about itself, and assignment (save/get/remove assignments and update times), written
 * only by the leader.
 */
public interface BucketAssignStore {

  /**
   * Save bucket ID assignments for a node.
   *
   * @param nodeInfo The node information
   * @param bucketIds List of bucket IDs assigned to this node
   * @throws BucketAssignStoreException If save operation fails
   */
  void saveAssignments(AmsServerInfo nodeInfo, List<String> bucketIds)
      throws BucketAssignStoreException;

  /**
   * Get bucket ID assignments for a node.
   *
   * @param nodeInfo The node information
   * @return List of bucket IDs assigned to this node, empty list if not found
   * @throws BucketAssignStoreException If retrieval operation fails
   */
  List<String> getAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException;

  /**
   * Remove bucket ID assignments for a node.
   *
   * @param nodeInfo The node information
   * @throws BucketAssignStoreException If removal operation fails
   */
  void removeAssignments(AmsServerInfo nodeInfo) throws BucketAssignStoreException;

  /**
   * Get all bucket ID assignments for all nodes.
   *
   * @return Map of node info to list of bucket IDs
   * @throws BucketAssignStoreException If retrieval operation fails
   */
  Map<AmsServerInfo, List<String>> getAllAssignments() throws BucketAssignStoreException;

  /**
   * Get all alive AMS nodes, i.e. the nodes that registered themselves through {@link
   * #registerNode(AmsServerInfo)} and have not been unregistered or lost. Used by the leader to
   * assign buckets and by optimizers in master-slave mode to discover all AMS optimizing endpoints.
   *
   * @return List of AmsServerInfo for all alive nodes, empty list if none
   * @throws BucketAssignStoreException If retrieval operation fails
   */
  List<AmsServerInfo> getAliveNodes() throws BucketAssignStoreException;

  /**
   * Register this node in the store so it can be discovered by {@link #getAliveNodes()}. Called by
   * every node (not only the leader) about itself, and keeps the registration alive until {@link
   * #removeNode(AmsServerInfo)} or {@link #close()} is called.
   *
   * @param serverInfo this node's server info
   * @throws BucketAssignStoreException If registration fails
   */
  void registerNode(AmsServerInfo serverInfo) throws BucketAssignStoreException;

  /**
   * Remove this node's registration from the store so {@link #getAliveNodes()} no longer reports
   * it, and mark it as leaving. Called by a node about itself when it shuts down. The bucket
   * assignments of the node are deliberately kept, so that the leader can see which buckets it held
   * and hand them over right away (without waiting for the offline timeout); only the assigner may
   * remove them, after redistributing their buckets.
   *
   * @param serverInfo this node's server info
   * @throws BucketAssignStoreException If removal fails
   */
  void removeNode(AmsServerInfo serverInfo) throws BucketAssignStoreException;

  /**
   * Get the last update time for a node's assignments.
   *
   * @param nodeInfo The node information
   * @return Last update timestamp in milliseconds, 0 if not found
   * @throws BucketAssignStoreException If retrieval operation fails
   */
  long getLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException;

  /**
   * Update the last update time for a node's assignments.
   *
   * @param nodeInfo The node information
   * @throws BucketAssignStoreException If update operation fails
   */
  void updateLastUpdateTime(AmsServerInfo nodeInfo) throws BucketAssignStoreException;

  /** Close the store and release any resources (e.g. ZK connection). */
  void close();
}
