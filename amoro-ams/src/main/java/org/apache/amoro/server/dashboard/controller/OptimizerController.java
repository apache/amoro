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

package org.apache.amoro.server.dashboard.controller;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import org.apache.amoro.resource.Resource;
import org.apache.amoro.resource.ResourceContainer;
import org.apache.amoro.resource.ResourceGroup;
import org.apache.amoro.resource.ResourceType;
import org.apache.amoro.server.dashboard.response.OkResponse;
import org.apache.amoro.server.manager.AbstractOptimizerContainer;
import org.apache.amoro.server.manager.SparkOptimizerContainer;
import org.apache.amoro.server.resource.Containers;
import org.apache.amoro.server.resource.OptimizerInstance;
import org.apache.amoro.server.resource.OptimizerManager;
import org.apache.amoro.shade.guava32.com.google.common.base.Preconditions;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The controller that handles optimizer requests. */
public class OptimizerController {

  private final OptimizerManager optimizerManager;

  public OptimizerController(OptimizerManager optimizerManager) {
    this.optimizerManager = optimizerManager;
  }

  /**
   * release optimizer.
   *
   * @pathParam jobId
   */
  public void releaseOptimizer(Context ctx) {
    String resourceId = ctx.pathParam("jobId");
    Preconditions.checkArgument(
        !resourceId.isEmpty(), "resource id can not be empty, maybe it's a external optimizer");

    List<OptimizerInstance> optimizerInstances =
        optimizerManager.listOptimizers().stream()
            .filter(e -> resourceId.equals(e.getResourceId()))
            .collect(Collectors.toList());
    Resource resource = optimizerManager.getResource(resourceId);
    Preconditions.checkState(
        resource != null && resourceId.equals(resource.getResourceId()),
        "Unknown optimizer resource %s",
        resourceId);
    ResourceContainer rc = Containers.get(resource.getContainerName());
    Preconditions.checkState(
        rc instanceof AbstractOptimizerContainer,
        "Cannot release optimizer on non-optimizer resource container %s.",
        resource.getContainerName());
    AbstractOptimizerContainer container = (AbstractOptimizerContainer) rc;
    if (optimizerInstances.isEmpty()) {
      // Spark can verify and stop a submission even before its optimizer registers.
      Preconditions.checkState(
          resource.getType() == ResourceType.OPTIMIZER
              && container instanceof SparkOptimizerContainer
              && container.isYarn(),
          "No registered optimizer for resource %s",
          resourceId);
      container.releaseOptimizer(resource, Collections.emptyMap());
      optimizerManager.deleteUnregisteredOptimizerResource(resourceId);
    } else {
      container.releaseOptimizer(resource, optimizerInstances.get(0).getProperties());
      optimizerManager.deleteOptimizerAndResource(resource.getGroupName(), resourceId);
    }
    ctx.json(OkResponse.of("Success to release optimizer"));
  }

  /** scale out optimizers, url:/optimizers. */
  public void createOptimizer(Context ctx) {
    Map<String, Object> map = ctx.bodyAsClass(Map.class);
    int parallelism = Integer.parseInt(map.get("parallelism").toString());
    if (parallelism <= 0) {
      throw new BadRequestResponse("Parallelism must be greater than 0.");
    }
    String optimizerGroup = map.get("optimizerGroup").toString();
    ResourceGroup resourceGroup = optimizerManager.getResourceGroup(optimizerGroup);
    Resource resource =
        new Resource.Builder(
                resourceGroup.getContainer(), resourceGroup.getName(), ResourceType.OPTIMIZER)
            .setProperties(resourceGroup.getProperties())
            .setThreadCount(parallelism)
            .build();
    ResourceContainer rc = Containers.get(resource.getContainerName());
    Preconditions.checkState(
        rc instanceof AbstractOptimizerContainer,
        "Cannot create optimizer on non-optimizer resource container %s.",
        resource.getContainerName());
    ((AbstractOptimizerContainer) rc).requestResource(resource);

    optimizerManager.createResource(resource);
    ctx.json(OkResponse.of("success to create optimizer"));
  }
}
