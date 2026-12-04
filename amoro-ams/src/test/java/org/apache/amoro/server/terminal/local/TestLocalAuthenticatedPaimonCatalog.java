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

package org.apache.amoro.server.terminal.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.amoro.config.Configurations;
import org.apache.amoro.server.terminal.SparkContextUtil;
import org.apache.amoro.server.terminal.TerminalSessionFactory.SessionConfigOptions;
import org.apache.amoro.table.TableMetaStore;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FSDataOutputStream;
import org.apache.hadoop.fs.RawLocalFileSystem;
import org.apache.hadoop.fs.permission.FsPermission;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.util.Progressable;
import org.apache.paimon.catalog.CatalogContext;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.fs.FileIO;
import org.apache.paimon.fs.Path;
import org.apache.paimon.options.Options;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.schema.SchemaManager;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.table.FileStoreTableFactory;
import org.apache.paimon.table.sink.BatchTableCommit;
import org.apache.paimon.table.sink.BatchTableWrite;
import org.apache.paimon.table.sink.BatchWriteBuilder;
import org.apache.paimon.types.DataField;
import org.apache.paimon.types.IntType;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import scala.Option;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class TestLocalAuthenticatedPaimonCatalog {
  @TempDir java.nio.file.Path temporaryDirectory;

  private String location(String name) {
    return "hdfs://catalog-test" + temporaryDirectory.resolve(name).toUri().getPath();
  }

  private TableMetaStore store(String user) {
    Configuration conf = new Configuration(false);
    conf.set("fs.hdfs.impl", RecordingHdfs.class.getName());
    conf.setBoolean("fs.hdfs.impl.disable.cache", true);
    conf.set("fs.defaultFS", "hdfs://catalog-test");
    return store(user, conf);
  }

  private static TableMetaStore store(String user, Configuration conf) {
    try {
      ByteArrayOutputStream xml = new ByteArrayOutputStream();
      conf.writeXml(xml);
      return TableMetaStore.builder()
          .withSimpleAuth(user)
          .withCoreSite(xml.toByteArray())
          .withHdfsSite(xml.toByteArray())
          .build();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private FileIO io(TableMetaStore store, Path path) throws IOException {
    CatalogContext original = CatalogContext.create(new Options(), store.getConfiguration());
    return FileIO.get(
        path,
        CatalogContext.create(
            original.options(),
            original.hadoopConf(),
            new CatalogBoundPaimonFileIOLoader(store, original),
            null));
  }

  @SuppressWarnings("unchecked")
  private static <T> T copy(T value) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
      output.writeObject(value);
    }
    try (ObjectInputStream input =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return (T) input.readObject();
    }
  }

  @Test
  void testSerializedTablesWriteAndCommitWithTheirCatalogIdentity() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      store("a")
          .doAs(
              () ->
                  worker
                      .submit(() -> UserGroupInformation.getCurrentUser().getUserName())
                      .get(30, TimeUnit.SECONDS));
      int index = 0;
      for (boolean primaryKey : new boolean[] {false, true}) {
        for (String user : new String[] {"a", "b", "a"}) {
          TableMetaStore store = store(user);
          Path path = new Path(location("table-" + index++));
          FileIO fileIO = io(store, path);
          Map<String, String> options = new HashMap<>();
          options.put("bucket", primaryKey ? "1" : "-1");
          options.put("file.format", "parquet");
          Schema schema =
              new Schema(
                  Collections.singletonList(new DataField(0, "id", new IntType(false))),
                  Collections.emptyList(),
                  primaryKey ? Collections.singletonList("id") : Collections.emptyList(),
                  options,
                  "");
          new SchemaManager(fileIO, path).createTable(schema);
          FileStoreTable original = FileStoreTableFactory.create(fileIO, path);
          FileStoreTable restored = copy(original);
          for (FileStoreTable table : new FileStoreTable[] {original, restored}) {
            for (boolean overwrite : new boolean[] {false, true}) {
              RecordingHdfs.OWNERS.clear();
              worker
                  .submit(
                      () -> {
                        BatchWriteBuilder builder = table.newBatchWriteBuilder();
                        if (overwrite) {
                          builder = builder.withOverwrite();
                        }
                        try (BatchTableWrite write = builder.newWrite();
                            BatchTableCommit commit = builder.newCommit()) {
                          write.write(GenericRow.of(1));
                          commit.commit(write.prepareCommit());
                        }
                        assertEquals("a", UserGroupInformation.getCurrentUser().getUserName());
                        return null;
                      })
                  .get(60, TimeUnit.SECONDS);
              assertTrue(
                  RecordingHdfs.OWNERS.keySet().stream().anyMatch(p -> p.endsWith(".parquet")));
              assertTrue(
                  RecordingHdfs.OWNERS.keySet().stream().anyMatch(p -> p.contains("/snapshot/")));
              assertTrue(
                  RecordingHdfs.OWNERS.values().stream().allMatch(user::equals),
                  RecordingHdfs.OWNERS.toString());
            }
          }
        }
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void testFilesystemOperationsAndConcurrentIdentityIsolation() throws Exception {
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> results = new ArrayList<>();
      for (String user : new String[] {"a", "b"}) {
        results.add(
            workers.submit(
                () -> {
                  Path path = new Path(location("operations-" + user));
                  FileIO fileIO = copy(io(store(user), path));
                  fileIO.mkdirs(path);
                  Path source = new Path(path, "source");
                  fileIO.overwriteFileUtf8(source, "hello");
                  assertEquals(user, RecordingHdfs.OWNERS.get(source.toString()));
                  assertEquals("hello", fileIO.readFileUtf8(source));
                  Path target = new Path(path, "target");
                  assertTrue(fileIO.rename(source, target));
                  assertEquals(5, fileIO.getFileStatus(target).getLen());
                  assertEquals(1, fileIO.listStatus(path).length);
                  assertTrue(fileIO.delete(path, true));
                  assertFalse(fileIO.exists(path));
                  return null;
                }));
      }
      for (Future<?> result : results) {
        result.get(60, TimeUnit.SECONDS);
      }
    } finally {
      workers.shutdownNow();
    }
  }

  @Test
  void testLoaderDoesNotFallbackOnAccessFailure() throws Exception {
    TableMetaStore store = store("denied");
    Configuration conf = new Configuration(store.getConfiguration());
    conf.set("fs.hdfs.impl", DeniedHdfs.class.getName());
    TableMetaStore denied = store("denied", conf);
    RecordingHdfs.INITIALIZATIONS.clear();
    UncheckedIOException error =
        assertThrows(UncheckedIOException.class, () -> io(denied, new Path(location("denied"))));
    assertTrue(error.getCause().getMessage().contains("denied"));
    assertEquals(Collections.singletonList("denied"), RecordingHdfs.INITIALIZATIONS);
    CatalogContext context = CatalogContext.create(new Options(), store.getConfiguration());
    Path local = new Path(temporaryDirectory.resolve("local").toUri());
    FileIO localIO = new CatalogBoundPaimonFileIOLoader(store, context).load(local);
    assertFalse(localIO instanceof CatalogBoundPaimonHadoopFileIO);
  }

  @Test
  void testUnavailableIdentityDoesNotFallback() {
    TableMetaStore missing = org.mockito.Mockito.mock(TableMetaStore.class);
    org.mockito.Mockito.when(missing.doAs(org.mockito.Mockito.any()))
        .thenThrow(new IllegalStateException("catalog credentials unavailable"));
    CatalogContext original =
        CatalogContext.create(new Options(), store("config-only").getConfiguration());
    CatalogContext bound =
        CatalogContext.create(
            original.options(),
            original.hadoopConf(),
            new CatalogBoundPaimonFileIOLoader(missing, original),
            null);
    RecordingHdfs.INITIALIZATIONS.clear();
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> FileIO.get(new Path(location("missing-credentials")), bound));
    assertEquals("catalog credentials unavailable", failure.getMessage());
    assertTrue(RecordingHdfs.INITIALIZATIONS.isEmpty());
  }

  @Test
  void testSelectionAndInitializationScope() {
    TableMetaStore store = store("scope");
    String prefix = "spark.sql.catalog.test";
    Map<String, String> conf = new HashMap<>();
    conf.put(prefix, SparkContextUtil.PAIMON_CATALOG);
    conf.put(prefix + ".warehouse", location("warehouse"));
    assertTrue(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    conf.put(prefix + ".warehouse", "/absolute-warehouse");
    assertTrue(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    conf.put(prefix + ".warehouse", "relative-warehouse");
    assertThrows(
        IllegalArgumentException.class,
        () -> LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    for (String warehouse : new String[] {"s3://bucket/warehouse", "file:///warehouse"}) {
      conf.put(prefix + ".warehouse", warehouse);
      assertFalse(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    }
    conf.put(prefix + ".warehouse", location("warehouse"));
    assertFalse(
        LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, TableMetaStore.EMPTY));
    conf.put(prefix + ".warehouse", "viewfs://cluster/warehouse");
    assertTrue(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    conf.put(prefix + ".metastore", "custom");
    assertFalse(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    conf.remove(prefix + ".metastore");
    conf.put(prefix, "custom.PaimonCatalog");
    assertFalse(LocalSessionFactory.useAuthenticatedPaimonCatalog("test", conf, store));
    assertThrows(
        IllegalStateException.class,
        () ->
            LocalAuthenticatedPaimonCatalog.withMetaStore(
                store,
                () -> {
                  throw new IllegalStateException("failed");
                }));
    assertThrows(
        NullPointerException.class,
        () ->
            new LocalAuthenticatedPaimonCatalog()
                .initialize("test", new CaseInsensitiveStringMap(Collections.emptyMap())));
  }

  @Test
  void testTerminalSqlUsesBoundCatalog() throws Exception {
    Option<SparkSession> active = SparkSession.getActiveSession();
    Option<SparkSession> defaultSession = SparkSession.getDefaultSession();
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    try (SparkSession root =
        SparkSession.builder()
            .master("local[1]")
            .appName("paimon-terminal-identity-test")
            .config("spark.ui.enabled", "false")
            .config("spark.driver.host", "127.0.0.1")
            .config("spark.driver.bindAddress", "127.0.0.1")
            .getOrCreate()) {
      LocalSessionFactory factory =
          new LocalSessionFactory() {
            @Override
            protected synchronized SparkSession lazyInitContext() {
              return root;
            }
          };
      factory.sensitiveConfKeys = Collections.emptyList();
      int index = 0;
      for (String user : new String[] {"a", "b", "a"}) {
        TableMetaStore store = store(user);
        Configurations conf = new Configurations();
        conf.set(SessionConfigOptions.CATALOGS, Collections.singletonList("paimon"));
        conf.set(SessionConfigOptions.catalogConnector("paimon"), "paimon");
        conf.set(
            SessionConfigOptions.catalogProperty("paimon", "warehouse"),
            location("sql-" + index++));
        conf.set(SessionConfigOptions.catalogProperty("paimon", "metastore"), "filesystem");
        LocalTerminalSession terminal = (LocalTerminalSession) factory.create(store, conf);
        assertInstanceOf(
            LocalAuthenticatedPaimonCatalog.class,
            terminal.session.sessionState().catalogManager().catalog("paimon"));
        store.doAs(
            () -> {
              terminal
                  .session
                  .sql(
                      "CREATE TABLE paimon.default.t (id INT) USING paimon "
                          + "TBLPROPERTIES ('bucket'='-1', 'file.format'='parquet')")
                  .collect();
              RecordingHdfs.OWNERS.clear();
              terminal.session.sql("INSERT INTO paimon.default.t VALUES (1), (2)").collect();
              assertTrue(
                  RecordingHdfs.OWNERS.keySet().stream().anyMatch(p -> p.endsWith(".parquet")));
              assertTrue(
                  RecordingHdfs.OWNERS.values().stream().allMatch(user::equals),
                  RecordingHdfs.OWNERS.toString());
              assertEquals(2, terminal.session.sql("SELECT * FROM paimon.default.t").count());
              terminal.session.sql("INSERT OVERWRITE paimon.default.t VALUES (3)").collect();
              assertEquals(1, terminal.session.sql("SELECT * FROM paimon.default.t").count());
              assertEquals(
                  3, terminal.session.sql("SELECT id FROM paimon.default.t").head().getInt(0));
              assertTrue(
                  RecordingHdfs.OWNERS.values().stream().allMatch(user::equals),
                  RecordingHdfs.OWNERS.toString());
              return null;
            });
        assertSame(root, SparkSession.getActiveSession().get());
        conf.set(
            SessionConfigOptions.catalogProperty("paimon", "hadoop.fs.hdfs.impl"),
            DeniedHdfs.class.getName());
        assertThrows(RuntimeException.class, () -> factory.create(store, conf));
        assertSame(root, SparkSession.getActiveSession().get());
        assertThrows(
            NullPointerException.class,
            () ->
                new LocalAuthenticatedPaimonCatalog()
                    .initialize("outside", new CaseInsensitiveStringMap(Collections.emptyMap())));
      }
    } finally {
      SparkSession.clearActiveSession();
      SparkSession.clearDefaultSession();
      if (active.isDefined()) {
        SparkSession.setActiveSession(active.get());
      }
      if (defaultSession.isDefined()) {
        SparkSession.setDefaultSession(defaultSession.get());
      }
    }
  }

  /** A local disk implementation using HDFS URIs, recording the client identity at creation. */
  public static class RecordingHdfs extends RawLocalFileSystem {
    static final Map<String, String> OWNERS = new ConcurrentHashMap<>();
    static final List<String> INITIALIZATIONS = new CopyOnWriteArrayList<>();
    private String owner;

    @Override
    public URI getUri() {
      return URI.create("hdfs://catalog-test");
    }

    @Override
    public String getScheme() {
      return "hdfs";
    }

    @Override
    public File pathToFile(org.apache.hadoop.fs.Path path) {
      return new File(path.toUri().getPath().replaceFirst("^/([A-Za-z]:/)", "$1"));
    }

    @Override
    public void initialize(URI uri, Configuration conf) throws IOException {
      super.initialize(uri, conf);
      owner = UserGroupInformation.getCurrentUser().getUserName();
      INITIALIZATIONS.add(owner);
    }

    @Override
    public FSDataOutputStream create(
        org.apache.hadoop.fs.Path path,
        boolean overwrite,
        int bufferSize,
        short replication,
        long blockSize,
        Progressable progress)
        throws IOException {
      OWNERS.put(path.toString(), owner);
      return super.create(path, overwrite, bufferSize, replication, blockSize, progress);
    }

    @Override
    public FSDataOutputStream create(
        org.apache.hadoop.fs.Path path,
        FsPermission permission,
        boolean overwrite,
        int bufferSize,
        short replication,
        long blockSize,
        Progressable progress)
        throws IOException {
      OWNERS.put(path.toString(), owner);
      return super.create(
          path, permission, overwrite, bufferSize, replication, blockSize, progress);
    }
  }

  /** Filesystem whose access check fails without reporting a missing path. */
  public static class DeniedHdfs extends RecordingHdfs {
    @Override
    public boolean exists(org.apache.hadoop.fs.Path path) throws IOException {
      throw new IOException("access denied by test");
    }

    @Override
    public org.apache.hadoop.fs.FileStatus getFileStatus(org.apache.hadoop.fs.Path path)
        throws IOException {
      throw new IOException("access denied by test");
    }
  }
}
