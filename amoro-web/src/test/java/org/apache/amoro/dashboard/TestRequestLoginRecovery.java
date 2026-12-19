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

package org.apache.amoro.dashboard;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/** Runs the Node regression suite unless Maven explicitly skips the dashboard build. */
public class TestRequestLoginRecovery {

  @Test
  @DisabledIfSystemProperty(named = "skip.dashboard.build", matches = "true")
  public void testLoginRecovery(@TempDir Path temporaryDirectory) throws Exception {
    Path moduleDirectory = Paths.get(System.getProperty("basedir", ".")).toAbsolutePath();
    String executable = System.getProperty("os.name").startsWith("Windows") ? "node.exe" : "node";
    Path node = moduleDirectory.resolve("node").resolve(executable);
    Path output = temporaryDirectory.resolve("login-recovery.log");
    // Use the Node runtime and dependencies provisioned by frontend-maven-plugin.
    Process process =
        new ProcessBuilder(node.toString(), "scripts/request-login-recovery.test.mjs")
            .directory(moduleDirectory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      Assertions.assertTrue(
          process.waitFor(60, TimeUnit.SECONDS), "Login recovery regression timed out");
      Assertions.assertEquals(0, process.exitValue(), Files.readString(output));
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor(10, TimeUnit.SECONDS);
      }
    }
  }
}
