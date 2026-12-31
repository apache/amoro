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

package org.apache.amoro.server.manager;

import org.apache.amoro.OptimizerProperties;
import org.apache.amoro.resource.InternalResourceContainer;
import org.apache.amoro.resource.Resource;
import org.apache.amoro.resource.ResourceStatus;
import org.apache.amoro.shade.guava32.com.google.common.base.Preconditions;
import org.apache.amoro.utils.PropertyUtil;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public abstract class AbstractOptimizerContainer implements InternalResourceContainer {
  private String containerName;
  private Map<String, String> containerProperties;

  protected String amsHome;
  protected String amsOptimizingUrl;

  @Override
  public String name() {
    return containerName;
  }

  @Override
  public void init(String name, Map<String, String> containerProperties) {
    this.containerName = name;
    this.containerProperties = containerProperties;
    this.amsHome = containerProperties.get(OptimizerProperties.AMS_HOME);
    this.amsOptimizingUrl = containerProperties.get(OptimizerProperties.AMS_OPTIMIZER_URI);
    Preconditions.checkNotNull(
        this.amsHome, "Container Property: %s is required", OptimizerProperties.AMS_HOME);
    Preconditions.checkNotNull(
        this.amsOptimizingUrl,
        "Container Property: %s is required",
        OptimizerProperties.AMS_OPTIMIZER_URI);
  }

  @Override
  public void requestResource(Resource resource) {
    Map<String, String> startupStats = doScaleOut(resource);
    resource.getProperties().putAll(startupStats);
  }

  /** Dedicated YARN applications require synchronous confirmation from ResourceManager. */
  public boolean isYarn() {
    return false;
  }

  public void releaseOptimizer(Resource resource, Map<String, String> registration) {
    if (isYarn()) {
      // Only job-id comes from registration. Neither group defaults nor a heartbeat can
      // supply or replace the application and driver identities recorded at submission.
      String jobId = registration.get(Resource.PROPERTY_JOB_ID);
      if (jobId == null) {
        resource.getProperties().remove(Resource.PROPERTY_JOB_ID);
      } else {
        resource.getProperties().put(Resource.PROPERTY_JOB_ID, jobId);
      }
    } else {
      resource.getProperties().putAll(registration);
    }
    releaseResource(resource);
  }

  protected abstract Map<String, String> doScaleOut(Resource resource);

  protected String getOptimizingUri(Map<String, String> resourceProperties) {
    String optimizingUrl =
        resourceProperties.getOrDefault(OptimizerProperties.AMS_OPTIMIZER_URI, null);
    if (StringUtils.isNotEmpty(optimizingUrl)) {
      return optimizingUrl;
    }
    return amsOptimizingUrl;
  }

  public Map<String, String> getContainerProperties() {
    return containerProperties;
  }

  protected String buildOptimizerStartupArgsString(Resource resource) {
    StringBuilder stringBuilder = new StringBuilder();
    stringBuilder
        .append(" -a ")
        .append(getOptimizingUri(resource.getProperties()))
        .append(" -p ")
        .append(resource.getThreadCount())
        .append(" -g ")
        .append(resource.getGroupName());
    if (resource.getProperties().containsKey(OptimizerProperties.OPTIMIZER_HEART_BEAT_INTERVAL)) {
      stringBuilder
          .append(" -hb ")
          .append(resource.getProperties().get(OptimizerProperties.OPTIMIZER_HEART_BEAT_INTERVAL));
    }
    if (resource.getProperties().containsKey(OptimizerProperties.OPTIMIZER_SHUTDOWN_TIMEOUT_MS)) {
      stringBuilder
          .append(" -st ")
          .append(resource.getProperties().get(OptimizerProperties.OPTIMIZER_SHUTDOWN_TIMEOUT_MS));
    }
    if (PropertyUtil.propertyAsBoolean(
        resource.getProperties(),
        OptimizerProperties.OPTIMIZER_EXTEND_DISK_STORAGE,
        OptimizerProperties.OPTIMIZER_EXTEND_DISK_STORAGE_DEFAULT)) {
      stringBuilder
          .append(" -eds -dsp ")
          .append(resource.getRequiredProperty(OptimizerProperties.OPTIMIZER_DISK_STORAGE_PATH));
      if (resource.getProperties().containsKey(OptimizerProperties.OPTIMIZER_MEMORY_STORAGE_SIZE)) {
        stringBuilder
            .append(" -msz ")
            .append(
                resource.getProperties().get(OptimizerProperties.OPTIMIZER_MEMORY_STORAGE_SIZE));
      }
    }
    if (PropertyUtil.propertyAsBoolean(
        resource.getProperties(),
        OptimizerProperties.OPTIMIZER_CACHE_ENABLED,
        OptimizerProperties.OPTIMIZER_CACHE_ENABLED_DEFAULT)) {
      stringBuilder.append(" -ce ");
      if (resource
          .getProperties()
          .containsKey(OptimizerProperties.OPTIMIZER_CACHE_MAX_TOTAL_SIZE)) {
        stringBuilder
            .append(" -cmts ")
            .append(
                resource.getProperties().get(OptimizerProperties.OPTIMIZER_CACHE_MAX_TOTAL_SIZE));
      }
      if (resource
          .getProperties()
          .containsKey(OptimizerProperties.OPTIMIZER_CACHE_MAX_ENTRY_SIZE)) {
        stringBuilder
            .append(" -cmes ")
            .append(
                resource.getProperties().get(OptimizerProperties.OPTIMIZER_CACHE_MAX_ENTRY_SIZE));
      }
      if (resource.getProperties().containsKey(OptimizerProperties.OPTIMIZER_CACHE_TIMEOUT)) {
        stringBuilder
            .append(" -ct ")
            .append(resource.getProperties().get(OptimizerProperties.OPTIMIZER_CACHE_TIMEOUT));
      }
    }
    if (StringUtils.isNotEmpty(resource.getResourceId())) {
      stringBuilder.append(" -id ").append(resource.getResourceId());
    }
    // Add master-slave mode flag if enabled
    if (containerProperties != null
        && "true"
            .equalsIgnoreCase(
                containerProperties.get(OptimizerProperties.OPTIMIZER_MASTER_SLAVE_MODE_ENABLED))) {
      stringBuilder.append(" -msm");
    }
    return stringBuilder.toString();
  }

  protected List<String> exportSystemProperties() throws IOException {
    List<String> cmds = new ArrayList<>();
    if (containerProperties != null) {
      for (Map.Entry<String, String> entry : containerProperties.entrySet()) {
        if (entry.getKey().startsWith(OptimizerProperties.EXPORT_PROPERTY_PREFIX)) {
          String exportPropertyName =
              entry.getKey().substring(OptimizerProperties.EXPORT_PROPERTY_PREFIX.length());
          String exportValue = entry.getValue();
          cmds.add(String.format("export %s=%s", exportPropertyName, exportValue));
        }
      }
    }
    return cmds;
  }

  @Override
  public ResourceStatus getStatus(String resourceId) {
    return null;
  }
}
