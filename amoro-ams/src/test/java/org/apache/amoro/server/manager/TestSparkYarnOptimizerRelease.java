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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.javalin.http.Context;
import org.apache.amoro.OptimizerProperties;
import org.apache.amoro.resource.Resource;
import org.apache.amoro.resource.ResourceType;
import org.apache.amoro.server.dashboard.controller.OptimizerController;
import org.apache.amoro.server.resource.Containers;
import org.apache.amoro.server.resource.OptimizerInstance;
import org.apache.amoro.server.resource.OptimizerManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Timeout(30)
class TestSparkYarnOptimizerRelease {

  private static final String APPLICATION_ID = "application_1700000000000_0001";
  private static final String OTHER_APPLICATION_ID = "application_1700000000000_0002";

  private static final String STATUS = "application -status " + APPLICATION_ID;
  private static final String KILL = "application -kill " + APPLICATION_ID;
  private static final String REPORT_UNTIL_KILLED =
      "if [ -f \"$TEST_ROOT/$3\" ]; then\n"
          + report("KILLED")
          + "else\n"
          + report("RUNNING")
          + "fi\n";

  @TempDir Path root;
  private ProcessHandle driver;

  @AfterEach
  void cleanUpDriver() throws Exception {
    if (driver != null && driver.isAlive()) {
      driver.destroyForcibly();
      driver.onExit().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void waitsForYarnKillAndUsesTheRegisteredApplicationId() throws Exception {
    writeYarn(
        "if [ -f \"$TEST_ROOT/killed\" ]; then\n"
            + "  if [ -f \"$TEST_ROOT/polled\" ]; then\n"
            + report("KILLED")
            + "    exit 0\n"
            + "  fi\n"
            + "  touch \"$TEST_ROOT/polled\"\n"
            + "fi\n"
            + report("RUNNING"),
        "touch \"$TEST_ROOT/killed\"");
    Resource resource =
        resource(APPLICATION_ID)
            .addProperties(
                SparkOptimizerContainer.YARN_APPLICATION_ID_PROPERTY, OTHER_APPLICATION_ID)
            .build();

    container("cluster").releaseResource(resource);

    assertEquals(
        List.of(STATUS, KILL, STATUS, STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void doesNotReportSuccessWhenTheKillCommandFails() throws Exception {
    writeYarn(report("RUNNING"), "exit 37");

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> container("cluster").releaseResource(resource(APPLICATION_ID).build()));

    assertTrue(failure.getMessage().contains(APPLICATION_ID));
    assertTrue(failure.getMessage().contains("37"));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "  ", "optimizer"})
  void usesTheConfiguredHadoopEnvironmentDuringRelease(String user) throws Exception {
    SparkOptimizerContainer container = container("cluster");
    if (user != null) {
      container.getContainerProperties().put("export.HADOOP_USER_NAME", user);
    }
    String check = "printf '%s\\n' \"${HADOOP_USER_NAME-unset}\" >> \"$TEST_ROOT/users\"\n";
    writeYarn(check + REPORT_UNTIL_KILLED, check + "touch \"$TEST_ROOT/$3\"");
    container.releaseResource(resource(APPLICATION_ID).build());

    String expected =
        user == null
            ? System.getenv().getOrDefault("HADOOP_USER_NAME", "unset")
            : user.isBlank() ? "unset" : user;
    assertEquals(List.of(expected, expected, expected), Files.readAllLines(root.resolve("users")));
  }

  @Test
  void skipsKillWhenTheApplicationIsAlreadyTerminal() throws Exception {
    writeYarn(report("FINISHED"), "exit 99");
    container("cluster").releaseResource(resource(APPLICATION_ID).build());
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void rejectsWrongApplicationBeforeKill() throws Exception {
    writeYarn(report("KILLED").replace("$3", OTHER_APPLICATION_ID), "exit 99");
    assertThrows(
        IllegalStateException.class,
        () -> container("cluster").releaseResource(resource(APPLICATION_ID).build()));
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void dashboardRetainsTheResourceUntilRetryConfirmsTermination() throws Exception {
    writeYarn(
        "if [ -f \"$TEST_ROOT/$3\" ] && [ ! -f \"$TEST_ROOT/retry\" ]; then exit 13; fi\n"
            + REPORT_UNTIL_KILLED,
        "touch \"$TEST_ROOT/$3\"");
    Resource resource = new Resource.Builder("spark", "test-group", ResourceType.OPTIMIZER).build();
    String id = resource.getResourceId();
    OptimizerInstance registered = mock(OptimizerInstance.class);
    when(registered.getResourceId()).thenReturn(id);
    when(registered.getProperties()).thenReturn(Map.of(Resource.PROPERTY_JOB_ID, APPLICATION_ID));
    OptimizerManager manager = mock(OptimizerManager.class);
    when(manager.listOptimizers()).thenReturn(List.of(registered));
    when(manager.getResource(id)).thenReturn(resource);
    Context ctx = mock(Context.class);
    when(ctx.pathParam("jobId")).thenReturn(id);
    OptimizerController controller = new OptimizerController(manager);
    SparkOptimizerContainer container = container("cluster");
    try (MockedStatic<Containers> containers = mockStatic(Containers.class)) {
      containers.when(() -> Containers.get("spark")).thenReturn(container);
      assertThrows(IllegalStateException.class, () -> controller.releaseOptimizer(ctx));
      verify(manager, never()).deleteOptimizerAndResource("test-group", id);

      Files.createFile(root.resolve("retry"));
      controller.releaseOptimizer(ctx);
      verify(manager).deleteOptimizerAndResource("test-group", id);
    }
    assertEquals(
        List.of(STATUS, KILL, STATUS, STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void rejectsAnInvalidApplicationIdBeforeStartingYarn() throws Exception {
    writeExecutable("yarn", "touch \"$TEST_ROOT/yarn-called\"");

    assertThrows(
        IllegalArgumentException.class,
        () -> container("cluster").releaseResource(resource("not-an-application-id").build()));

    assertFalse(Files.exists(root.resolve("yarn-called")));
  }

  @Test
  void dashboardReleasesAnUnregisteredSubmissionOnlyAfterRmConfirmsItsIdentity() throws Exception {
    Resource resource =
        resource(OTHER_APPLICATION_ID)
            .addProperties(SparkOptimizerContainer.YARN_APPLICATION_ID_PROPERTY, APPLICATION_ID)
            .build();
    String id = resource.getResourceId();
    OptimizerManager manager = mock(OptimizerManager.class);
    when(manager.getResource(id)).thenReturn(resource);
    Context ctx = mock(Context.class);
    when(ctx.pathParam("jobId")).thenReturn(id);
    OptimizerController controller = new OptimizerController(manager);
    SparkOptimizerContainer container = container("cluster");
    try (MockedStatic<Containers> containers = mockStatic(Containers.class)) {
      containers.when(() -> Containers.get("spark")).thenReturn(container);
      writeYarn(report("RUNNING"), "exit 99");
      assertThrows(IllegalStateException.class, () -> controller.releaseOptimizer(ctx));
      assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));

      verify(manager, never()).deleteUnregisteredOptimizerResource(id);
      String name = "amoro-spark-optimizer-" + id;
      writeYarn(REPORT_UNTIL_KILLED.replace("custom", name), "touch \"$TEST_ROOT/$3\"");
      controller.releaseOptimizer(ctx);
      verify(manager).deleteUnregisteredOptimizerResource(id);
      verify(manager, never()).deleteOptimizerAndResource("test-group", id);
      assertEquals(
          List.of(STATUS, STATUS, KILL, STATUS), Files.readAllLines(root.resolve("yarn-args")));
    }
  }

  @Test
  void verifiesTheSubmittedCustomNameAfterRestartWithoutRegistration() throws Exception {
    SparkOptimizerContainer submitter = container("cluster");
    submitter.getContainerProperties().put("spark-conf.spark.app.name", "custom");
    writeExecutable("spark-submit", "echo 'Submitted application " + APPLICATION_ID + "'");
    Resource resource = new Resource.Builder("spark", "test-group", ResourceType.OPTIMIZER).build();
    submitter.requestResource(resource);

    SparkOptimizerContainer releaser = container("cluster");
    writeYarn(report("RUNNING").replace("custom", "unrelated"), "exit 99");
    assertThrows(IllegalStateException.class, () -> releaser.releaseOptimizer(resource, Map.of()));
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));

    writeYarn(REPORT_UNTIL_KILLED, "touch \"$TEST_ROOT/$3\"");
    releaser.releaseOptimizer(resource, Map.of());
    assertEquals(
        List.of(STATUS, STATUS, KILL, STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void unregisteredReleaseDoesNotApplyToOtherContainers() {
    Resource resource = resource(APPLICATION_ID).build();
    String id = resource.getResourceId();
    OptimizerManager manager = mock(OptimizerManager.class);
    when(manager.getResource(id)).thenReturn(resource);
    Context ctx = mock(Context.class);
    when(ctx.pathParam("jobId")).thenReturn(id);
    try (MockedStatic<Containers> containers = mockStatic(Containers.class)) {
      FlinkOptimizerContainer flink = mock(FlinkOptimizerContainer.class);
      when(flink.isYarn()).thenReturn(true);
      containers.when(() -> Containers.get("spark")).thenReturn(flink);
      assertThrows(
          IllegalStateException.class,
          () -> new OptimizerController(manager).releaseOptimizer(ctx));
      verify(flink, never()).releaseResource(resource);
      verify(manager, never()).deleteUnregisteredOptimizerResource(id);
    }
  }

  @Test
  void confirmsTerminationIfApplicationFinishesDuringKill() throws Exception {
    writeYarn(REPORT_UNTIL_KILLED, "touch \"$TEST_ROOT/$3\"; exit 37");
    container("cluster").releaseResource(resource(APPLICATION_ID).build());
    assertEquals(List.of(STATUS, KILL, STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void registrationCannotOverridePersistedClientIdentity() throws Exception {
    writeYarn(report("FINISHED"), "exit 99");
    Resource resource = resource(APPLICATION_ID).build();
    startClient(resource);
    container("client")
        .releaseOptimizer(
            resource,
            Map.of(
                Resource.PROPERTY_JOB_ID,
                APPLICATION_ID,
                "yarn-client-driver",
                "another-host:1:2026-01-01T00:00:00Z"));
    assertFalse(driver.isAlive());
  }

  @Test
  void rejectsSubmissionIdForAnotherResource() throws Exception {
    Resource resource =
        new Resource.Builder("spark", "test-group", ResourceType.OPTIMIZER)
            .addProperties(SparkOptimizerContainer.YARN_APPLICATION_ID_PROPERTY, APPLICATION_ID)
            .build();
    writeYarn(report("RUNNING"), "exit 99");

    assertThrows(IllegalStateException.class, () -> container("cluster").releaseResource(resource));

    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void dashboardDoesNotUseAGroupPropertyAsARegisteredJobId() throws Exception {
    Resource resource = resource(OTHER_APPLICATION_ID).build();
    String id = resource.getResourceId();
    OptimizerInstance registered = mock(OptimizerInstance.class);
    when(registered.getResourceId()).thenReturn(id);
    when(registered.getProperties()).thenReturn(Map.of());
    OptimizerManager manager = mock(OptimizerManager.class);
    when(manager.listOptimizers()).thenReturn(List.of(registered));
    when(manager.getResource(id)).thenReturn(resource);
    Context ctx = mock(Context.class);
    when(ctx.pathParam("jobId")).thenReturn(id);
    SparkOptimizerContainer container = container("cluster");
    writeYarn(REPORT_UNTIL_KILLED, "touch \"$TEST_ROOT/$3\"");

    try (MockedStatic<Containers> containers = mockStatic(Containers.class)) {
      containers.when(() -> Containers.get("spark")).thenReturn(container);
      assertThrows(
          IllegalArgumentException.class,
          () -> new OptimizerController(manager).releaseOptimizer(ctx));
      verify(manager, never()).deleteOptimizerAndResource("test-group", id);
    }
    assertFalse(Files.exists(root.resolve("yarn-args")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"RUNNING", "KILLED"})
  void confirmsYarnTerminationWithoutClientDriverIdentity(String state) throws Exception {
    writeYarn(
        "RUNNING".equals(state) ? REPORT_UNTIL_KILLED : report(state), "touch \"$TEST_ROOT/$3\"");

    container("client").releaseResource(resource(APPLICATION_ID).build());

    List<String> expected =
        "RUNNING".equals(state) ? List.of(STATUS, KILL, STATUS) : List.of(STATUS);
    assertEquals(expected, Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void stillFailsIfYarnCannotConfirmTerminationWithoutClientDriverIdentity() throws Exception {
    writeYarn(report("RUNNING"), "exit 99");

    assertThrows(
        IllegalStateException.class,
        () -> container("client").releaseResource(resource(APPLICATION_ID).build()));

    assertEquals(List.of(STATUS, KILL, STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"invalid:2026-01-01T00:00:00Z", "0:2026-01-01T00:00:00Z", "1:invalid"})
  void rejectsMalformedDriverIdentityBeforeKill(String identity) throws Exception {
    Resource resource =
        resource(APPLICATION_ID)
            .addProperties(
                "yarn-client-driver", InetAddress.getLocalHost().getHostName() + ":" + identity)
            .build();
    SparkOptimizerContainer spark = container("client");
    writeYarn(report("RUNNING"), "exit 99");
    assertThrows(RuntimeException.class, () -> spark.releaseResource(resource));
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void stopsTheClientDriverBeforeReleasingYarn() throws Exception {
    writeYarn(
        REPORT_UNTIL_KILLED,
        "if [ \"$3\" = \""
            + APPLICATION_ID
            + "\" ]; then\n"
            + "  test -f \"$TEST_ROOT/driver-stopped\" || exit 42\n"
            + "fi\n"
            + "touch \"$TEST_ROOT/$3\"");
    Resource resource =
        resource(APPLICATION_ID)
            .addProperties(OptimizerProperties.OPTIMIZER_SHUTDOWN_TIMEOUT_MS, "1000")
            .addProperties("spark-conf.spark.optimizer.test.argument", "x".repeat(6000))
            .build();
    startClient(resource);

    // A new container has no in-memory launch state.
    SparkOptimizerContainer releaser = container("client");
    Resource otherResource = resource(OTHER_APPLICATION_ID).build();
    otherResource.getProperties().putAll(resource.getProperties());
    otherResource.getProperties().put(Resource.PROPERTY_JOB_ID, OTHER_APPLICATION_ID);
    assertThrows(IllegalStateException.class, () -> releaser.releaseResource(otherResource));
    assertTrue(driver.isAlive());
    assertFalse(Files.exists(root.resolve(OTHER_APPLICATION_ID)));
    assertFalse(Files.exists(root.resolve(APPLICATION_ID)));

    releaser.releaseResource(resource);
    assertFalse(driver.isAlive());
    assertTrue(Files.exists(root.resolve(APPLICATION_ID)));
  }

  @Test
  void stopsTheVerifiedClientDriverEvenIfYarnIsAlreadyTerminal() throws Exception {
    writeYarn(report("FINISHED"), "exit 99");
    Resource resource = resource(APPLICATION_ID).build();
    startClient(resource);

    container("client").releaseResource(resource);

    assertFalse(driver.isAlive());
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"RUNNING", "KILLED"})
  void releasesTheYarnApplicationWithoutSignallingARemoteClientDriver(String state)
      throws Exception {
    writeYarn(
        "RUNNING".equals(state) ? REPORT_UNTIL_KILLED : report(state), "touch \"$TEST_ROOT/$3\"");
    Resource resource = resource(APPLICATION_ID).build();
    startClient(resource);
    resource
        .getProperties()
        .compute(
            "yarn-client-driver",
            (key, identity) -> "another-host:" + identity.substring(identity.indexOf(':') + 1));

    container("client").releaseResource(resource);

    assertTrue(driver.isAlive());
    List<String> expected =
        "RUNNING".equals(state) ? List.of(STATUS, KILL, STATUS) : List.of(STATUS);
    assertEquals(expected, Files.readAllLines(root.resolve("yarn-args")));
  }

  @Test
  void leavesTheDriverRunningIfTheResourceManagerIsUnavailable() throws Exception {
    writeYarn("exit 13", "exit 99");
    Resource resource = resource(APPLICATION_ID).build();
    startClient(resource);
    assertThrows(IllegalStateException.class, () -> container("client").releaseResource(resource));
    assertEquals(List.of(STATUS), Files.readAllLines(root.resolve("yarn-args")));
    assertTrue(driver.isAlive());
  }

  @Test
  void interruptedReleaseDoesNotSignalTheDriver() throws Exception {
    writeYarn(report("RUNNING"), "exit 99");
    Resource resource = resource(APPLICATION_ID).build();
    startClient(resource);
    SparkOptimizerContainer container = container("client");
    Thread.currentThread().interrupt();
    try {
      assertThrows(IllegalStateException.class, () -> container.releaseResource(resource));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertFalse(Files.exists(root.resolve("yarn-args")));
    assertTrue(driver.isAlive());
  }

  private void startClient(Resource resource) throws IOException {
    writeExecutable(
        "spark-submit",
        "trap 'touch \"$TEST_ROOT/driver-stopped\"; exit 0' TERM\n"
            + "echo $$ > \"$TEST_ROOT/driver-pid\"\n"
            + "echo 'Submitted application "
            + APPLICATION_ID
            + "'\n"
            + "while :; do sleep 1; done");
    container("client").requestResource(resource);
    driver =
        ProcessHandle.of(Long.parseLong(Files.readString(root.resolve("driver-pid")).trim()))
            .orElseThrow();
  }

  private void writeYarn(String status, String kill) throws IOException {
    writeExecutable(
        "yarn",
        "echo \"$*\" >> \"$TEST_ROOT/yarn-args\"\n"
            + "if [ \"$2\" = -status ]; then\n"
            + status
            + "\nelif [ \"$2\" = -kill ]; then\n"
            + kill
            + "\nelse\n  exit 99\nfi");
  }

  private static String report(String state) {
    return "printf '%s\\n' \"Application-Id : $3\" 'Application-Name : custom' 'State : "
        + state
        + "'\n";
  }

  private Resource.Builder resource(String applicationId) {
    return new Resource.Builder("spark", "test-group", ResourceType.OPTIMIZER)
        .setThreadCount(1)
        .addProperties(Resource.PROPERTY_JOB_ID, applicationId);
  }

  private SparkOptimizerContainer container(String deployMode) {
    Map<String, String> properties = new HashMap<>();
    properties.put(OptimizerProperties.AMS_HOME, root.toString());
    properties.put(OptimizerProperties.AMS_OPTIMIZER_URI, "thrift://127.0.0.1:1261");
    properties.put(SparkOptimizerContainer.SPARK_HOME_PROPERTY, root.toString());
    properties.put(SparkOptimizerContainer.SPARK_DEPLOY_MODE, deployMode);
    properties.put("export.HADOOP_HOME", root.toString());
    properties.put("export.HADOOP_YARN_HOME", root.toString());
    properties.put("export.TEST_ROOT", root.toString());
    SparkOptimizerContainer container = new SparkOptimizerContainer();
    container.init("spark", properties);
    return container;
  }

  private void writeExecutable(String name, String script) throws IOException {
    Path bin = Files.createDirectories(root.resolve("bin"));
    Path executable = Files.writeString(bin.resolve(name), "#!/bin/sh\n" + script + "\n");
    assertTrue(executable.toFile().setExecutable(true));
  }
}
