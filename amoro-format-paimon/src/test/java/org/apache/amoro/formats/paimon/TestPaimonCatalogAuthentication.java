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

package org.apache.amoro.formats.paimon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.amoro.table.TableMetaStore;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.RawLocalFileSystem;
import org.apache.hadoop.security.UserGroupInformation;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

class TestPaimonCatalogAuthentication {
  @Test
  void initializesHiveWarehouseWithEachCatalogIdentityAndRestoresCaller() throws Exception {
    String caller = UserGroupInformation.getCurrentUser().getUserName();
    for (String user : new String[] {"catalog-a", "catalog-b", "catalog-a"}) {
      Configuration conf = new Configuration(false);
      conf.set("fs.hdfs.impl", RejectingFileSystem.class.getName());
      conf.setBoolean("fs.hdfs.impl.disable.cache", true);
      ByteArrayOutputStream xml = new ByteArrayOutputStream();
      conf.writeXml(xml);
      TableMetaStore store =
          TableMetaStore.builder()
              .withSimpleAuth(user)
              .withCoreSite(xml.toByteArray())
              .withHdfsSite(xml.toByteArray())
              .build();
      Map<String, String> properties = new HashMap<>();
      properties.put("metastore", "hive");
      properties.put("uri", "thrift://127.0.0.1:1");
      properties.put("warehouse", "hdfs://authentication-test/warehouse");
      RejectingFileSystem.observedUser = null;
      // Fail at the first filesystem initialization, before opening an HMS connection.
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> new PaimonCatalogFactory().create("test", "hive", properties, store));
      Throwable cause = failure;
      while (!(cause instanceof WarehouseProbeException) && cause.getCause() != null) {
        cause = cause.getCause();
      }
      if (!(cause instanceof WarehouseProbeException)) {
        throw new AssertionError(
            "Paimon failed before the warehouse identity probe: " + cause, failure);
      }
      assertEquals(user, RejectingFileSystem.observedUser);
      assertEquals(caller, UserGroupInformation.getCurrentUser().getUserName());
    }
  }

  public static class RejectingFileSystem extends RawLocalFileSystem {
    static String observedUser;

    @Override
    public void initialize(URI uri, Configuration conf) throws IOException {
      observedUser = UserGroupInformation.getCurrentUser().getUserName();
      throw new WarehouseProbeException();
    }
  }

  private static class WarehouseProbeException extends IOException {
    private WarehouseProbeException() {
      super("Injected warehouse initialization failure");
    }
  }
}
