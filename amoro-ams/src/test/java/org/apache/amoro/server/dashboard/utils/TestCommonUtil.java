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

package org.apache.amoro.server.dashboard.utils;

import org.apache.amoro.server.dashboard.model.KafkaClusterSimpleInfo;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

public class TestCommonUtil {

  @Test
  public void testTelnetIpv4Address() throws IOException {
    try (ServerSocket server = listen("127.0.0.1")) {
      int port = server.getLocalPort();
      Assertions.assertTrue(CommonUtil.telnetOrPing("127.0.0.1:" + port));
      Assertions.assertTrue(CommonUtil.telnetOrPing("127.0.0.1:" + port + "/service"));
    }
  }

  @Test
  public void testTelnetBracketedIpv6Address() throws IOException {
    try (ServerSocket server = listenIpv6Loopback()) {
      int port = server.getLocalPort();
      Assertions.assertTrue(CommonUtil.telnetOrPing("[::1]:" + port));
      Assertions.assertTrue(CommonUtil.telnetOrPing("[::1]:" + port + "/service"));
    }
  }

  @Test
  public void testTelnetFallsBackToNextIpv6Address() throws IOException {
    int closedPort;
    try (ServerSocket closed = listen("127.0.0.1")) {
      closedPort = closed.getLocalPort();
    }
    try (ServerSocket server = listenIpv6Loopback()) {
      int port = server.getLocalPort();
      Assertions.assertTrue(
          CommonUtil.telnetOrPing("127.0.0.1:" + closedPort + ",[::1]:" + port + "/service"));
    }
  }

  @Test
  public void testRejectMalformedPort() {
    Assertions.assertThrows(
        IllegalArgumentException.class, () -> CommonUtil.telnetOrPing("127.0.0.1:abc"));
    Assertions.assertThrows(
        IllegalArgumentException.class, () -> CommonUtil.telnetOrPing("[::1]:abc"));
    Assertions.assertThrows(
        IllegalArgumentException.class, () -> CommonUtil.telnetOrPing("[::1]:"));
  }

  @Test
  public void testValidateKafkaBrokerListWithIpv6Address() throws IOException {
    try (ServerSocket server = listenIpv6Loopback()) {
      KafkaClusterSimpleInfo info = new KafkaClusterSimpleInfo();
      info.setBrokerList("[::1]:" + server.getLocalPort());
      Assertions.assertDoesNotThrow(info::validate);
    }
  }

  private static ServerSocket listen(String host) throws IOException {
    return new ServerSocket(0, 50, InetAddress.getByName(host));
  }

  private static ServerSocket listenIpv6Loopback() {
    try {
      return listen("::1");
    } catch (IOException e) {
      Assumptions.abort("IPv6 loopback is not available: " + e.getMessage());
      return null;
    }
  }
}
