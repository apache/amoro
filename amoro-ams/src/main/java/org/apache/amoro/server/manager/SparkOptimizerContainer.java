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
import org.apache.amoro.resource.Resource;
import org.apache.amoro.shade.guava32.com.google.common.base.Preconditions;
import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;
import org.apache.amoro.utils.PropertyUtil;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scala.Tuple2;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

public class SparkOptimizerContainer extends AbstractOptimizerContainer {
  private static final Logger LOG = LoggerFactory.getLogger(SparkOptimizerContainer.class);

  public static final String SPARK_HOME_PROPERTY = "spark-home";
  public static final String ENV_HADOOP_USER_NAME = "HADOOP_USER_NAME";
  private static final String DEFAULT_JOB_URI = "/plugin/optimizer/spark/optimizer-job.jar";
  private static final String SPARK_JOB_MAIN_CLASS =
      "org.apache.amoro.optimizer.spark.SparkOptimizer";
  public static final String SPARK_MASTER = "master";
  public static final String SPARK_DEPLOY_MODE = "deploy-mode";
  public static final String SPARK_JOB_URI = "job-uri";
  public static final String YARN_APPLICATION_ID_PROPERTY = "yarn-application-id";
  public static final String KUBERNETES_SUBMISSION_ID_PROPERTY = "kubernetes-submission-id";
  private static final String YARN_APPLICATION_NAME_PROPERTY = "yarn-application-name";
  private static final String YARN_CLIENT_DRIVER_PROPERTY = "yarn-client-driver";
  private static final int YARN_RELEASE_TIMEOUT_SECONDS = 60;
  private static final long DRIVER_SHUTDOWN_GRACE_MS = 15_000;
  private String sparkMaster;
  private DeployMode deployMode;
  private String sparkHome;
  private String jobUri;

  @Override
  public void init(String name, Map<String, String> containerProperties) {
    super.init(name, containerProperties);
    this.sparkHome = getSparkHome();
    this.sparkMaster = containerProperties.getOrDefault(SPARK_MASTER, "yarn");
    Preconditions.checkArgument(
        StringUtils.isNotEmpty(sparkMaster), "The property: %s is required", sparkMaster);
    String runMode =
        Optional.ofNullable(containerProperties.get(SPARK_DEPLOY_MODE))
            .orElse(DeployMode.CLIENT.getValue());
    this.deployMode = DeployMode.valueToEnum(runMode);
    String jobUri = containerProperties.get(SPARK_JOB_URI);
    if (deployMode.equals(DeployMode.CLUSTER.name())) {
      Preconditions.checkArgument(
          StringUtils.isNotEmpty(jobUri),
          "The property: %s is required if running mode in cluster mode.",
          SPARK_JOB_URI);
    }
    if (StringUtils.isEmpty(jobUri)) {
      jobUri = amsHome + DEFAULT_JOB_URI;
    }
    this.jobUri = jobUri;
    SparkOptimizerContainer.SparkConf sparkConf =
        SparkOptimizerContainer.SparkConf.buildFor(loadSparkConfig(), containerProperties).build();
    if (deployedOnKubernetes()) {
      String imageRef =
          sparkConf.configValue(SparkOptimizerContainer.SparkConfKeys.KUBERNETES_IMAGE_REF);
      Preconditions.checkArgument(
          StringUtils.isNotEmpty(imageRef),
          "The spark-conf: %s is required if running mode is %s",
          SparkOptimizerContainer.SparkConfKeys.KUBERNETES_IMAGE_REF,
          deployMode.getValue());
    }
  }

  @Override
  protected Map<String, String> doScaleOut(Resource resource) {
    if (!deployedOnKubernetes()) {
      resource.getProperties().remove(YARN_APPLICATION_ID_PROPERTY);
      resource.getProperties().remove(YARN_APPLICATION_NAME_PROPERTY);
      resource.getProperties().remove(YARN_CLIENT_DRIVER_PROPERTY);
    }
    SparkConf sparkConf = optimizerSparkConf(resource);
    String startUpArgs = buildOptimizerStartupArgsString(resource, sparkConf);
    try {
      boolean yarnClient = isYarnClientMode();
      String driverHost = yarnClient ? InetAddress.getLocalHost().getHostName() : null;
      String exportCmd = String.join(" && ", sparkEnvironment());
      // spark-submit execs the JVM. Replace the shell too so this PID identifies the driver.
      String startUpCmd =
          String.format("%s && %s%s", exportCmd, yarnClient ? "exec " : "", startUpArgs);
      String[] cmd = {"/bin/sh", "-c", startUpCmd};
      if (yarnClient) {
        LOG.info("Starting Spark YARN client optimizer {}", resource.getResourceId());
      } else {
        LOG.info("Starting spark optimizer using command : {}", startUpCmd);
      }
      Process exec = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      Map<String, String> startUpStatesMap = Maps.newHashMap();
      if (yarnClient) {
        Optional<Instant> startedAt = exec.info().startInstant();
        if (!startedAt.isPresent()) {
          exec.destroy();
          throw new IllegalStateException("Cannot identify the Spark YARN client driver process");
        }
        startUpStatesMap.put(
            YARN_CLIENT_DRIVER_PROPERTY, driverHost + ":" + exec.pid() + ":" + startedAt.get());
      }
      if (deployedOnKubernetes()) {
        String namespace =
            StringUtils.defaultIfEmpty(
                sparkConf.configValue(SparkConfKeys.KUBERNETES_NAMESPACE), "default");
        startUpStatesMap.put(
            KUBERNETES_SUBMISSION_ID_PROPERTY,
            String.format("%s:%s", namespace, kubernetesDriverName(resource)));
      } else {
        String applicationId =
            YarnApplicationIdReader.read(
                exec, YarnApplicationIdReader.Engine.SPARK, line -> LOG.info("{}", line));
        if (applicationId != null) {
          startUpStatesMap.put(YARN_APPLICATION_ID_PROPERTY, applicationId);
          // A retry may run after the container configuration has changed.
          startUpStatesMap.put(
              YARN_APPLICATION_NAME_PROPERTY, sparkConf.configValue(SparkConfKeys.APP_NAME));
          LOG.info(
              "Submitted Spark YARN application {} for optimizer {}",
              applicationId,
              resource.getResourceId());
        } else {
          LOG.warn(
              "Unable to confirm Spark YARN application ID from submission output; "
                  + "startup state remains unknown.");
        }
      }
      return startUpStatesMap;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to scale out spark optimizer.", e);
    }
  }

  @Override
  protected String buildOptimizerStartupArgsString(Resource resource) {
    return buildOptimizerStartupArgsString(resource, optimizerSparkConf(resource));
  }

  private SparkConf optimizerSparkConf(Resource resource) {
    return SparkConf.buildFor(loadSparkConfig(), getContainerProperties())
        .withGroupProperties(resource.getProperties())
        .build();
  }

  private String buildOptimizerStartupArgsString(Resource resource, SparkConf resourceSparkConf) {
    // Default enable the spark DRA(dynamic resource allocation)
    resourceSparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_DRA_ENABLED,
        StringUtils.defaultIfEmpty(
            resourceSparkConf.configValue(SparkConfKeys.KUBERNETES_DRA_ENABLED), "true"));
    resourceSparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_DRA_MAX_EXECUTORS,
        StringUtils.defaultIfEmpty(
            resourceSparkConf.configValue(SparkConfKeys.KUBERNETES_DRA_MAX_EXECUTORS),
            String.valueOf(resource.getThreadCount())));

    if (deployedOnKubernetes()) {
      addKubernetesProperties(resource, resourceSparkConf);
    }
    String appName =
        StringUtils.defaultIfBlank(
            resourceSparkConf.configValue(SparkConfKeys.APP_NAME),
            defaultApplicationName(resource));
    Preconditions.checkArgument(
        !StringUtils.containsAny(appName, '\r', '\n'),
        "Spark application name must be on one line");
    resourceSparkConf.putToOptions(SparkConfKeys.APP_NAME, appName);
    String sparkOptions = resourceSparkConf.toConfOptions();
    String proxyUser = getProxyUser();
    String proxyUserOption = StringUtils.isBlank(proxyUser) ? "" : " --proxy-user " + proxyUser;
    String jobArgs = super.buildOptimizerStartupArgsString(resource);
    // ./bin/spark-submit --master <master> --deploy-mode=<sparkMode> <options> [--proxy-user
    // <user>]
    // --class
    // <main-class>
    // <job-file>
    // <arguments>
    //  options: --conf <property=value>
    return String.format(
        "%s/bin/spark-submit --master %s --deploy-mode=%s %s%s --class %s %s %s",
        sparkHome,
        sparkMaster,
        deployMode.getValue(),
        sparkOptions,
        proxyUserOption,
        SPARK_JOB_MAIN_CLASS,
        jobUri,
        jobArgs);
  }

  private static String defaultApplicationName(Resource resource) {
    return "amoro-spark-optimizer-" + resource.getResourceId();
  }

  private List<String> sparkEnvironment() throws IOException {
    List<String> environmentCommands = exportSystemProperties();
    if (StringUtils.isBlank(getProxyUser())) {
      String hadoopUserExport = "export " + ENV_HADOOP_USER_NAME + "=";
      // Unset the variable for simple authentication, even if AMS inherited it.
      environmentCommands.replaceAll(
          command ->
              command.startsWith(hadoopUserExport) ? "unset " + ENV_HADOOP_USER_NAME : command);
    }
    return environmentCommands;
  }

  private String getProxyUser() {
    return getContainerProperties()
        .getOrDefault(OptimizerProperties.EXPORT_PROPERTY_PREFIX + ENV_HADOOP_USER_NAME, "hadoop");
  }

  private Map<String, String> loadSparkConfig() {
    try {
      return Arrays.stream(new org.apache.spark.SparkConf().getAll())
          .collect(Collectors.toMap(Tuple2::_1, Tuple2::_2));
    } catch (Exception e) {
      LOG.error("Load spark conf failed.", e);
      return Collections.emptyMap();
    }
  }

  private boolean deployedOnKubernetes() {
    return sparkMaster.startsWith("k8s://");
  }

  @Override
  public boolean isYarn() {
    return "yarn".equals(sparkMaster);
  }

  private boolean isYarnClientMode() {
    return isYarn() && deployMode == DeployMode.CLIENT;
  }

  private void addKubernetesProperties(
      Resource resource, SparkOptimizerContainer.SparkConf sparkConf) {
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_SUBMISSION_WAIT_APP_COMPLETION,
        StringUtils.defaultIfEmpty(
            sparkConf.configValue(SparkConfKeys.KUBERNETES_SUBMISSION_WAIT_APP_COMPLETION),
            "false"));

    String driverName = kubernetesDriverName(resource);
    sparkConf.putToOptions(
        SparkOptimizerContainer.SparkConfKeys.KUBERNETES_DRIVER_NAME, driverName);

    // add labels to the driver pod
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_DRIVER_LABEL_PREFIX + "optimizer-group", resource.getGroupName());
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_DRIVER_LABEL_PREFIX + "optimizer-implementation",
        "spark-native-kubernetes");
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_DRIVER_LABEL_PREFIX + "optimizer-id", resource.getResourceId());

    // add labels to the executor pod
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_EXECUTOR_LABEL_PREFIX + "optimizer-group",
        resource.getGroupName());
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_EXECUTOR_LABEL_PREFIX + "optimizer-implementation",
        "spark-native-kubernetes");
    sparkConf.putToOptions(
        SparkConfKeys.KUBERNETES_EXECUTOR_LABEL_PREFIX + "optimizer-id", resource.getResourceId());
  }

  @Override
  public void releaseResource(Resource resource) {
    if (isYarn()) {
      releaseYarnResource(resource);
      return;
    }
    String releaseCommand = buildReleaseKubernetesCommand(resource);
    try {
      String exportCmd = String.join(" && ", exportSystemProperties());
      String releaseCmd = exportCmd + " && " + releaseCommand;
      String[] cmd = {"/bin/sh", "-c", releaseCmd};
      LOG.info("Releasing spark optimizer using command: {}", releaseCmd);
      Runtime.getRuntime().exec(cmd);
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to release spark optimizer.", e);
    }
  }

  private void releaseYarnResource(Resource resource) {
    String applicationId = resource.getProperties().get(Resource.PROPERTY_JOB_ID);
    String expectedName = null;
    if (StringUtils.isBlank(applicationId)) {
      // Only new submissions record the name alongside the confirmed ID. For legacy logs,
      // require the resource-specific default name rather than trusting a shared custom name.
      Preconditions.checkArgument(
          StringUtils.isNotBlank(resource.getResourceId()), "Missing Spark optimizer resource ID");
      applicationId = resource.getProperties().get(YARN_APPLICATION_ID_PROPERTY);
      expectedName =
          resource
              .getProperties()
              .getOrDefault(YARN_APPLICATION_NAME_PROPERTY, defaultApplicationName(resource));
    }
    try {
      YarnApplicationRelease application =
          new YarnApplicationRelease(
              sparkEnvironment(), applicationId, expectedName, YARN_RELEASE_TIMEOUT_SECONDS);
      LOG.info(
          "Checking Spark YARN application {} for optimizer {}",
          applicationId,
          resource.getResourceId());
      // If RM is unreachable, leave the client driver and its heartbeat intact for a retry.
      boolean terminal = application.isTerminal();
      boolean driverVerified = true;
      if (isYarnClientMode() || resource.getProperties().containsKey(YARN_CLIENT_DRIVER_PROPERTY)) {
        // Killing the application alone can leave a client driver serving requests without Spark.
        long shutdownStartNanos = System.nanoTime();
        driverVerified = stopLocalYarnClientDriver(resource);
        // Graceful driver shutdown has its own timeout, separate from the YARN CLI budget.
        application.excludeDriverShutdownTime(shutdownStartNanos);
      }
      if (!terminal) {
        application.killAndAwaitTermination();
      }
      if (!driverVerified) {
        LOG.warn(
            "Spark YARN application {} is terminal, but AMS could not verify the client driver "
                + "for optimizer {}. Check the original AMS host.",
            applicationId,
            resource.getResourceId());
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to release YARN application " + applicationId, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted releasing YARN application " + applicationId, e);
    }
  }

  private boolean stopLocalYarnClientDriver(Resource resource)
      throws IOException, InterruptedException {
    String identity = resource.getProperties().get(YARN_CLIENT_DRIVER_PROPERTY);
    if (identity == null) {
      return false;
    }
    String[] parts = identity.split(":", 3);
    Preconditions.checkState(parts.length == 3, "Invalid Spark YARN client driver identity");
    long pid = Long.parseLong(parts[1]);
    Preconditions.checkState(pid > 0, "Invalid Spark YARN client driver PID");
    Instant startedAt = Instant.parse(parts[2]);
    if (!InetAddress.getLocalHost().getHostName().equals(parts[0])) {
      return false;
    }
    Optional<ProcessHandle> process = ProcessHandle.of(pid);
    if (process.isEmpty() || !process.get().isAlive()) {
      return true;
    }

    ProcessHandle driver = process.get();
    ProcessHandle.Info info = driver.info();
    Instant actualStart = info.startInstant().orElse(null);
    if (!driver.isAlive()) {
      return true;
    }
    Preconditions.checkState(actualStart != null, "Cannot verify Spark client driver start time");
    if (!startedAt.equals(actualStart)) {
      // The original driver has exited and its PID has been reused.
      return true;
    }
    String resourceId = resource.getResourceId();
    List<String> args = Arrays.asList(info.arguments().orElse(new String[0]));
    if (!matchesDriverArguments(args, resourceId) && SystemUtils.IS_OS_LINUX) {
      // Linux JDK 11 may omit or truncate argv past one page. Read the NUL-separated
      // arguments of this one PID, without logging them.
      try {
        String commandLine =
            Files.readString(
                Path.of("/proc", Long.toString(driver.pid()), "cmdline"),
                StandardCharsets.ISO_8859_1);
        args = Arrays.asList(commandLine.split("\\x00"));
      } catch (NoSuchFileException e) {
        if (driver.isAlive()) {
          throw e;
        }
        return true;
      }
    }
    if (!driver.isAlive()) {
      return true;
    }
    Preconditions.checkState(
        matchesDriverArguments(args, resourceId)
            && driver.info().startInstant().filter(startedAt::equals).isPresent(),
        "PID does not match the Spark YARN client driver for optimizer %s",
        resourceId);

    long timeoutMs =
        PropertyUtil.propertyAsLong(
            resource.getProperties(),
            OptimizerProperties.OPTIMIZER_SHUTDOWN_TIMEOUT_MS,
            OptimizerProperties.OPTIMIZER_SHUTDOWN_TIMEOUT_MS_DEFAULT);
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
    Preconditions.checkState(
        driver.destroy() || !driver.isAlive(),
        "Could not stop the Spark YARN client driver for optimizer %s",
        resourceId);
    try {
      driver.onExit().get(timeoutMs + DRIVER_SHUTDOWN_GRACE_MS, TimeUnit.MILLISECONDS);
    } catch (ExecutionException | TimeoutException e) {
      throw new IllegalStateException(
          "Spark YARN client driver did not exit for optimizer " + resourceId, e);
    }
    return true;
  }

  private static boolean matchesDriverArguments(List<String> args, String resourceId) {
    int idArg = args.lastIndexOf("-id");
    return args.contains(SPARK_JOB_MAIN_CLASS)
        && idArg >= 0
        && idArg + 1 < args.size()
        && resourceId.equals(args.get(idArg + 1));
  }

  private String buildReleaseKubernetesCommand(Resource resource) {
    Map<String, String> sparkConfig = loadSparkConfig();
    Preconditions.checkArgument(
        resource.getProperties().containsKey(KUBERNETES_SUBMISSION_ID_PROPERTY),
        "Cannot find %s from optimizer start up stats.",
        KUBERNETES_SUBMISSION_ID_PROPERTY);
    SparkOptimizerContainer.SparkConf resourceSparkConf =
        SparkOptimizerContainer.SparkConf.buildFor(sparkConfig, getContainerProperties())
            .withGroupProperties(resource.getProperties())
            .build();
    String sparkOptions = resourceSparkConf.toConfOptions();
    String submissionId = resource.getProperties().get(KUBERNETES_SUBMISSION_ID_PROPERTY);
    return String.format(
        "%s/bin/spark-submit --kill %s --master %s %s",
        sparkHome, submissionId, sparkMaster, sparkOptions);
  }

  private String getSparkHome() {
    String sparkHome = getContainerProperties().get(SPARK_HOME_PROPERTY);
    Preconditions.checkNotNull(
        sparkHome, "Container property: %s is required", SPARK_HOME_PROPERTY);
    return sparkHome.replaceAll("/$", "");
  }

  private String kubernetesDriverName(Resource resource) {
    return "amoro-optimizer-" + resource.getResourceId();
  }

  private enum DeployMode {
    CLIENT("client"),
    CLUSTER("cluster");

    private final String value;

    DeployMode(String value) {
      this.value = value;
    }

    public static DeployMode valueToEnum(String value) {
      return Arrays.stream(values())
          .filter(t -> t.value.equalsIgnoreCase(value))
          .findFirst()
          .orElseThrow(() -> new IllegalArgumentException("can't parse value: " + value));
    }

    public String getValue() {
      return value;
    }
  }

  public static class SparkConfKeys {
    public static final String APP_NAME = "spark.app.name";
    public static final String KUBERNETES_IMAGE_REF = "spark.kubernetes.container.image";
    public static final String KUBERNETES_DRIVER_NAME = "spark.kubernetes.driver.pod.name";
    public static final String KUBERNETES_NAMESPACE = "spark.kubernetes.namespace";
    public static final String KUBERNETES_SUBMISSION_WAIT_APP_COMPLETION =
        "spark.kubernetes.submission.waitAppCompletion";
    public static final String KUBERNETES_EXECUTOR_LABEL_PREFIX =
        "spark.kubernetes.executor.label.";
    public static final String KUBERNETES_DRIVER_LABEL_PREFIX = "spark.kubernetes.driver.label.";
    public static final String KUBERNETES_DRA_ENABLED = "spark.dynamicAllocation.enabled";
    public static final String KUBERNETES_DRA_MAX_EXECUTORS =
        "spark.dynamicAllocation.maxExecutors";
  }

  public static class SparkConf {
    public static final String SPARK_PARAMETER_PREFIX = "spark-conf.";

    final Map<String, String> sparkConf;
    final Map<String, String> sparkOptions;

    public SparkConf(Map<String, String> sparkConf, Map<String, String> sparkOptions) {
      this.sparkConf = sparkConf;
      this.sparkOptions = sparkOptions;
    }

    public String configValue(String key) {
      if (sparkOptions.containsKey(key)) {
        return sparkOptions.get(key);
      }
      return sparkConf.get(key);
    }

    public void putToOptions(String key, String value) {
      this.sparkOptions.put(key, value);
    }

    /**
     * The properties with prefix "spark-conf." will be merged with the following priority and
     * transformed into Spark options. 1. optimizing-group properties 2. optimizing-container
     * properties
     *
     * @return spark options, format is `--conf key1=value1 --conf key2=value2`
     */
    public String toConfOptions() {
      return sparkOptions.entrySet().stream()
          .map(
              entry -> {
                String key = entry.getKey();
                String value = entry.getValue();
                if (SparkConfKeys.APP_NAME.equals(key)) {
                  value = "'" + StringUtils.defaultString(value).replace("'", "'\\''") + "'";
                }
                return "--conf " + key + "=" + value;
              })
          .collect(Collectors.joining(" "));
    }

    public static SparkOptimizerContainer.SparkConf.Builder buildFor(
        Map<String, String> sparkConf, Map<String, String> containerProperties) {
      return new SparkOptimizerContainer.SparkConf.Builder(sparkConf, containerProperties);
    }

    public static class Builder {
      final Map<String, String> sparkConf;
      Map<String, String> containerProperties;
      Map<String, String> groupProperties = Collections.emptyMap();

      public Builder(Map<String, String> sparkConf, Map<String, String> containerProperties) {
        this.sparkConf = Maps.newHashMap(sparkConf);
        this.containerProperties =
            containerProperties == null ? Collections.emptyMap() : containerProperties;
      }

      public SparkOptimizerContainer.SparkConf.Builder withGroupProperties(
          Map<String, String> groupProperties) {
        this.groupProperties = groupProperties;
        return this;
      }

      public SparkOptimizerContainer.SparkConf build() {
        Map<String, String> options = Maps.newHashMap();
        this.containerProperties.entrySet().stream()
            .filter(entry -> entry.getKey().startsWith(SPARK_PARAMETER_PREFIX))
            .forEach(
                entry ->
                    options.put(
                        entry.getKey().substring(SPARK_PARAMETER_PREFIX.length()),
                        entry.getValue()));

        this.groupProperties.entrySet().stream()
            .filter(entry -> entry.getKey().startsWith(SPARK_PARAMETER_PREFIX))
            .forEach(
                entry ->
                    options.put(
                        entry.getKey().substring(SPARK_PARAMETER_PREFIX.length()),
                        entry.getValue()));

        return new SparkOptimizerContainer.SparkConf(this.sparkConf, options);
      }
    }
  }
}
