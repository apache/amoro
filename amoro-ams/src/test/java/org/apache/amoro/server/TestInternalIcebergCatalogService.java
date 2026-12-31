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

import org.apache.amoro.TableFormat;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.io.IcebergDataTestHelpers;
import org.apache.amoro.io.MixedDataTestHelpers;
import org.apache.amoro.io.reader.GenericUnkeyedDataReader;
import org.apache.amoro.properties.CatalogMetaProperties;
import org.apache.amoro.server.persistence.SqlSessionFactoryProvider;
import org.apache.amoro.shade.guava32.com.google.common.collect.Lists;
import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;
import org.apache.amoro.shade.guava32.com.google.common.collect.Sets;
import org.apache.amoro.shade.guava32.com.google.common.collect.Streams;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.databind.JsonNode;
import org.apache.amoro.shade.jackson2.com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.amoro.table.MixedTable;
import org.apache.ibatis.session.SqlSession;
import org.apache.iceberg.AppendFiles;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableProperties;
import org.apache.iceberg.Transaction;
import org.apache.iceberg.UpdateProperties;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.data.IdentityPartitionConverters;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.exceptions.NamespaceNotEmptyException;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.io.WriteResult;
import org.apache.iceberg.rest.RESTCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public class TestInternalIcebergCatalogService extends RestCatalogServiceTestBase {
  private static final Logger LOG =
      LoggerFactory.getLogger(TestInternalIcebergCatalogService.class);

  private final Namespace ns = Namespace.of(database);
  private final TableIdentifier identifier = TableIdentifier.of(ns, table);

  @Override
  protected String catalogName() {
    return AmsEnvironment.INTERNAL_ICEBERG_CATALOG;
  }

  @Nested
  public class CatalogPropertiesTest {
    @Test
    public void testCatalogProperties() {
      CatalogMeta meta = serverCatalog.getMetadata();
      CatalogMeta oldMeta = meta.deepCopy();
      meta.putToCatalogProperties("cache-enabled", "false");
      meta.putToCatalogProperties("cache.expiration-interval-ms", "10000");

      Map<String, String> clientSideConfiguration = Maps.newHashMap();
      clientSideConfiguration.put("cache-enabled", "true");

      try {
        Map<String, String> finallyConfigs = Maps.newHashMap();
        for (int attempt = 0; attempt < 3; attempt++) {
          catalogManager.updateCatalog(meta.deepCopy());
          // A concurrent catalog scan may have read the old metadata before this update and reload
          // it afterward. Reload through REST and reapply the update if that race occurred.
          try (RESTCatalog catalog = loadIcebergCatalog(clientSideConfiguration)) {
            finallyConfigs = catalog.properties();
          }
          if ("10000".equals(finallyConfigs.get("cache.expiration-interval-ms"))) {
            break;
          }
        }
        String warehouseInAMS =
            catalogManager
                .getCatalogMeta(catalogName())
                .getCatalogProperties()
                .get(CatalogMetaProperties.KEY_WAREHOUSE);
        // overwrites properties using value from ams
        Assertions.assertEquals(warehouseInAMS, finallyConfigs.get("warehouse"));
        // default properties using value from client then properties.
        Assertions.assertEquals("true", finallyConfigs.get("cache-enabled"));
        Assertions.assertEquals("10000", finallyConfigs.get("cache.expiration-interval-ms"));
      } catch (IOException e) {
        throw new RuntimeException(e);
      } finally {
        catalogManager.updateCatalog(oldMeta);
      }
    }
  }

  @Nested
  public class NamespaceTests {
    @AfterEach
    public void clean() {
      if (serverCatalog.databaseExists(database)) {
        serverCatalog.dropDatabase(database);
      }
    }

    @Test
    public void testNamespaceOperations() throws IOException {
      Assertions.assertTrue(nsCatalog.listNamespaces().isEmpty());
      nsCatalog.createNamespace(Namespace.of(database));
      Assertions.assertEquals(1, nsCatalog.listNamespaces().size());
      Assertions.assertEquals(0, nsCatalog.listNamespaces(Namespace.of(database)).size());
      Assertions.assertTrue(nsCatalog.loadNamespaceMetadata(ns).isEmpty());
      nsCatalog.dropNamespace(Namespace.of(database));
      Assertions.assertTrue(nsCatalog.listNamespaces().isEmpty());
    }

    @Test
    public void testNamespaceExists() throws IOException, InterruptedException {
      HttpClient client = HttpClient.newHttpClient();
      String existsUrl =
          ams.getHttpUrl()
              + restCatalogUri
              + "/v1/catalogs/"
              + catalogName()
              + "/namespaces/"
              + database;
      String notExistsUrl =
          ams.getHttpUrl()
              + restCatalogUri
              + "/v1/catalogs/"
              + catalogName()
              + "/namespaces/non_existent_db";

      // 1. Verify non-existent namespace returns 404
      HttpRequest notFoundReq =
          HttpRequest.newBuilder(URI.create(notExistsUrl))
              .timeout(Duration.ofSeconds(5))
              .method("HEAD", HttpRequest.BodyPublishers.noBody())
              .build();
      HttpResponse<Void> notFoundResp =
          client.send(notFoundReq, HttpResponse.BodyHandlers.discarding());
      Assertions.assertEquals(404, notFoundResp.statusCode());
      // Note: Iceberg RESTSessionCatalog uses GET fallback unless Endpoint.V1_NAMESPACE_EXISTS is
      // advertised in /v1/config
      Assertions.assertFalse(nsCatalog.namespaceExists(Namespace.of("non_existent_db")));

      // 2. Create namespace and verify HEAD returns 204 No Content
      nsCatalog.createNamespace(ns);
      HttpRequest existsReq =
          HttpRequest.newBuilder(URI.create(existsUrl))
              .timeout(Duration.ofSeconds(5))
              .method("HEAD", HttpRequest.BodyPublishers.noBody())
              .build();
      HttpResponse<Void> existsResp =
          client.send(existsReq, HttpResponse.BodyHandlers.discarding());
      Assertions.assertEquals(204, existsResp.statusCode());
      Assertions.assertTrue(nsCatalog.namespaceExists(ns));

      // 3. Drop namespace and verify HEAD returns 404 again (full lifecycle verification)
      nsCatalog.dropNamespace(ns);
      HttpResponse<Void> postDropResp =
          client.send(existsReq, HttpResponse.BodyHandlers.discarding());
      Assertions.assertEquals(404, postDropResp.statusCode());
      Assertions.assertFalse(nsCatalog.namespaceExists(ns));
    }

    @Test
    public void testNamespaceProperties() {
      Map<String, String> properties = Maps.newHashMap();
      properties.put("location", "s3://warehouse/test_ns");
      properties.put("owner", "analytics");

      nsCatalog.createNamespace(ns, properties);

      Assertions.assertEquals(properties, nsCatalog.loadNamespaceMetadata(ns));
      Assertions.assertEquals(properties, serverCatalog.getDatabaseProperties(database));
    }

    @Test
    public void testUpdateNamespaceProperties() {
      Map<String, String> properties = Maps.newHashMap();
      properties.put("location", "s3://warehouse/test_ns");
      properties.put("owner", "analytics");
      nsCatalog.createNamespace(ns, properties);

      Map<String, String> updates = Maps.newHashMap();
      updates.put("owner", "platform");
      updates.put("retention-days", "30");
      nsCatalog.setProperties(ns, updates);
      nsCatalog.removeProperties(ns, Sets.newHashSet("owner", "missing"));

      Map<String, String> expected = Maps.newHashMap();
      expected.put("location", "s3://warehouse/test_ns");
      expected.put("retention-days", "30");
      Assertions.assertEquals(expected, nsCatalog.loadNamespaceMetadata(ns));
    }

    @Test
    public void testUpdateNamespacePropertiesResponse() throws IOException, InterruptedException {
      Map<String, String> properties = Maps.newHashMap();
      properties.put("location", "s3://warehouse/test_ns");
      properties.put("owner", "analytics");
      nsCatalog.createNamespace(ns, properties);

      String requestBody =
          "{\"updates\":{\"retention-days\":\"30\"}," + "\"removals\":[\"owner\",\"missing\"]}";
      HttpRequest request =
          HttpRequest.newBuilder(
                  URI.create(
                      ams.getHttpUrl()
                          + restCatalogUri
                          + "/v1/catalogs/"
                          + catalogName()
                          + "/namespaces/"
                          + database
                          + "/properties"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(requestBody))
              .build();
      HttpResponse<String> response =
          HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

      Assertions.assertEquals(200, response.statusCode());
      JsonNode responseBody = new ObjectMapper().readTree(response.body());
      Assertions.assertEquals(
          Sets.newHashSet("retention-days"), stringSet(responseBody.get("updated")));
      Assertions.assertEquals(Sets.newHashSet("owner"), stringSet(responseBody.get("removed")));
      Assertions.assertEquals(Sets.newHashSet("missing"), stringSet(responseBody.get("missing")));
    }

    @Test
    public void testNullNamespaceProperties() throws SQLException {
      nsCatalog.createNamespace(ns);
      try (SqlSession session = SqlSessionFactoryProvider.getInstance().get().openSession(true);
          PreparedStatement statement =
              session
                  .getConnection()
                  .prepareStatement(
                      "UPDATE database_metadata SET properties = NULL"
                          + " WHERE catalog_name = ? AND db_name = ?")) {
        statement.setString(1, catalogName());
        statement.setString(2, database);
        Assertions.assertEquals(1, statement.executeUpdate());
      }

      Assertions.assertTrue(serverCatalog.getDatabaseProperties(database).isEmpty());
      Assertions.assertTrue(nsCatalog.loadNamespaceMetadata(ns).isEmpty());
    }

    private Set<String> stringSet(JsonNode values) {
      Set<String> result = Sets.newHashSet();
      values.forEach(value -> result.add(value.asText()));
      return result;
    }
  }

  @Nested
  public class TableTests {
    List<Record> newRecords =
        Lists.newArrayList(
            MixedDataTestHelpers.createRecord(7, "777", 0, "2022-01-01T12:00:00"),
            MixedDataTestHelpers.createRecord(8, "888", 0, "2022-01-02T12:00:00"),
            MixedDataTestHelpers.createRecord(9, "999", 0, "2022-01-03T12:00:00"));

    @BeforeEach
    public void setup() {
      serverCatalog.createDatabase(database);
    }

    @AfterEach
    public void clean() {
      if (nsCatalog.tableExists(identifier)) {
        nsCatalog.dropTable(identifier);
      }
      if (serverCatalog.tableExists(database, table)) {
        serverCatalog.dropTable(database, table);
      }
      serverCatalog.dropDatabase(database);
    }

    @Test
    public void testCreateTableAndListing() throws IOException {
      Assertions.assertTrue(nsCatalog.listTables(ns).isEmpty());

      LOG.info("Assert create iceberg table");
      nsCatalog.createTable(identifier, schema);
      Assertions.assertEquals(1, nsCatalog.listTables(ns).size());
      Assertions.assertEquals(identifier, nsCatalog.listTables(ns).get(0));
      // assert table runtime exits
      assertTableRuntime(tableIdentifier, TableFormat.ICEBERG);

      LOG.info("Assert load iceberg table");
      Table tbl = nsCatalog.loadTable(identifier);
      Assertions.assertNotNull(tbl);
      Assertions.assertEquals(schema.asStruct(), tbl.schema().asStruct());
      Assertions.assertEquals(location, tbl.location());

      LOG.info("Assert table exists");
      Assertions.assertTrue(nsCatalog.tableExists(identifier));
      nsCatalog.dropTable(identifier);
      Assertions.assertFalse(nsCatalog.tableExists(identifier));
    }

    @Test
    public void testDropNonEmptyNamespace() {
      nsCatalog.createTable(identifier, schema);

      Assertions.assertThrows(NamespaceNotEmptyException.class, () -> nsCatalog.dropNamespace(ns));
      Assertions.assertTrue(nsCatalog.namespaceExists(ns));
      Assertions.assertTrue(nsCatalog.tableExists(identifier));
    }

    @Test
    public void testCreateTableInNamespaceLocation() {
      String namespaceLocation =
          serverCatalog
                  .getMetadata()
                  .getCatalogProperties()
                  .get(CatalogMetaProperties.KEY_WAREHOUSE)
              + "/namespace-location";
      Map<String, String> properties = Maps.newHashMap();
      properties.put("location", namespaceLocation);
      nsCatalog.setProperties(ns, properties);

      Table created = nsCatalog.createTable(identifier, schema);

      Assertions.assertEquals(namespaceLocation + "/" + table, created.location());
    }

    @Test
    public void testStagedCreate(@TempDir Path tempDir) {
      Path tablePath = tempDir.resolve("staged-table");
      String tableLocation = tablePath.toUri().toString();
      Transaction transaction =
          nsCatalog
              .buildTable(identifier, schema)
              .withLocation(tableLocation)
              .withProperty("owner", "analytics")
              .createTransaction();

      Assertions.assertFalse(serverCatalog.tableExists(database, table));
      Assertions.assertFalse(Files.exists(tablePath));

      transaction.commitTransaction();

      Assertions.assertTrue(serverCatalog.tableExists(database, table));
      Assertions.assertTrue(Files.exists(tablePath.resolve("metadata")));
      Table loaded = nsCatalog.loadTable(identifier);
      Assertions.assertEquals(2, formatVersion(loaded));
      Assertions.assertEquals(tableLocation, loaded.location());
      Assertions.assertEquals("analytics", loaded.properties().get("owner"));
    }

    @Test
    public void testStagedCreateWithFormatVersionOne(@TempDir Path tempDir) {
      Path tablePath = tempDir.resolve("staged-v1-table");
      Transaction transaction =
          nsCatalog
              .buildTable(identifier, schema)
              .withLocation(tablePath.toUri().toString())
              .withProperty(TableProperties.FORMAT_VERSION, "1")
              .createTransaction();

      Assertions.assertEquals(1, formatVersion(transaction.table()));

      transaction.commitTransaction();

      Assertions.assertEquals(1, formatVersion(nsCatalog.loadTable(identifier)));
    }

    @Test
    public void testStagedCreateWithAppendFiles(@TempDir Path tempDir) throws IOException {
      Path tablePath = tempDir.resolve("staged-ctas-table");
      Transaction transaction =
          nsCatalog
              .buildTable(identifier, schema)
              .withLocation(tablePath.toUri().toString())
              .createTransaction();

      Assertions.assertFalse(serverCatalog.tableExists(database, table));
      Assertions.assertFalse(Files.exists(tablePath));

      DataFile[] files = IcebergDataTestHelpers.insert(transaction.table(), newRecords).dataFiles();
      AppendFiles appendFiles = transaction.newAppend();
      Arrays.stream(files).forEach(appendFiles::appendFile);
      appendFiles.commit();

      Assertions.assertFalse(serverCatalog.tableExists(database, table));

      transaction.commitTransaction();

      Assertions.assertTrue(serverCatalog.tableExists(database, table));
      Table loaded = nsCatalog.loadTable(identifier);
      Assertions.assertNotNull(loaded.currentSnapshot());
      Set<String> expectedPaths =
          Arrays.stream(files)
              .map(dataFile -> dataFile.path().toString())
              .collect(Collectors.toSet());
      Set<String> actualPaths =
          Streams.stream(loaded.newScan().planFiles())
              .map(scanTask -> scanTask.file().path().toString())
              .collect(Collectors.toSet());
      Assertions.assertEquals(expectedPaths, actualPaths);
    }

    @Test
    public void testTableWriteAndCommit() throws IOException {
      Table tbl = nsCatalog.createTable(identifier, schema);
      WriteResult insert = IcebergDataTestHelpers.insert(tbl, newRecords);
      DataFile[] files = insert.dataFiles();
      AppendFiles appendFiles = tbl.newAppend();
      Arrays.stream(files).forEach(appendFiles::appendFile);
      appendFiles.commit();

      tbl = nsCatalog.loadTable(identifier);
      List<FileScanTask> tasks =
          Streams.stream(tbl.newScan().planFiles()).collect(Collectors.toList());
      Assertions.assertEquals(files.length, tasks.size());
    }

    @Test
    public void testTableTransaction() throws IOException {
      Table tbl = nsCatalog.createTable(identifier, schema, spec);
      WriteResult insert = IcebergDataTestHelpers.insert(tbl, newRecords);
      DataFile[] files = insert.dataFiles();

      Transaction tx = tbl.newTransaction();
      AppendFiles appendFiles = tx.newAppend();
      Arrays.stream(files).forEach(appendFiles::appendFile);
      appendFiles.commit();

      UpdateProperties properties = tx.updateProperties();
      properties.set("k1", "v1");
      properties.commit();

      Table loadedTable = nsCatalog.loadTable(identifier);
      Assertions.assertNull(loadedTable.currentSnapshot());
      List<FileScanTask> tasks =
          Streams.stream(tbl.newScan().planFiles()).collect(Collectors.toList());
      Assertions.assertEquals(0, tasks.size());

      tx.commitTransaction();
      loadedTable.refresh();

      Assertions.assertNotNull(loadedTable.currentSnapshot());
      Assertions.assertEquals("v1", loadedTable.properties().get("k1"));
      tasks = Streams.stream(tbl.newScan().planFiles()).collect(Collectors.toList());
      Assertions.assertEquals(files.length, tasks.size());
    }

    @Test
    public void testServerCatalogLoadTable() throws IOException {
      Table tbl = nsCatalog.createTable(identifier, schema, spec);
      DataFile[] files = IcebergDataTestHelpers.insert(tbl, newRecords).dataFiles();
      AppendFiles appendFiles = tbl.newAppend();
      Arrays.stream(files).forEach(appendFiles::appendFile);
      appendFiles.commit();

      MixedTable mixedTable = (MixedTable) serverCatalog.loadTable(database, table).originalTable();

      Assertions.assertEquals(TableFormat.ICEBERG, mixedTable.format());
      GenericUnkeyedDataReader reader =
          new GenericUnkeyedDataReader(
              mixedTable.io(),
              mixedTable.schema(),
              mixedTable.schema(),
              null,
              false,
              IdentityPartitionConverters::convertConstant,
              false);
      List<Record> records =
          MixedDataTestHelpers.readBaseStore(mixedTable, reader, Expressions.alwaysTrue());
      Assertions.assertEquals(newRecords.size(), records.size());
    }

    private int formatVersion(Table icebergTable) {
      return ((HasTableOperations) icebergTable).operations().current().formatVersion();
    }
  }
}
