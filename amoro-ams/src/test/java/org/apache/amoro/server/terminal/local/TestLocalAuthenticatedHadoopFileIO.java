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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.amoro.config.Configurations;
import org.apache.amoro.io.AuthenticatedHadoopFileIO;
import org.apache.amoro.server.terminal.SparkContextUtil;
import org.apache.amoro.server.terminal.TerminalSessionFactory.SessionConfigOptions;
import org.apache.amoro.table.TableMetaStore;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.BlockLocation;
import org.apache.hadoop.fs.FSDataOutputStream;
import org.apache.hadoop.fs.RawLocalFileSystem;
import org.apache.hadoop.fs.permission.FsPermission;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.util.Progressable;
import org.apache.iceberg.CatalogUtil;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DataFiles;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.ManifestFile;
import org.apache.iceberg.ManifestFiles;
import org.apache.iceberg.ManifestReader;
import org.apache.iceberg.ManifestWriter;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.ScanTaskGroup;
import org.apache.iceberg.Schema;
import org.apache.iceberg.SerializableTable;
import org.apache.iceberg.SortOrder;
import org.apache.iceberg.Table;
import org.apache.iceberg.encryption.NativeFileCryptoParameters;
import org.apache.iceberg.encryption.NativelyEncryptedFile;
import org.apache.iceberg.hadoop.HadoopFileIO;
import org.apache.iceberg.hadoop.HadoopInputFile;
import org.apache.iceberg.hadoop.Util;
import org.apache.iceberg.io.FileAppender;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.OutputFile;
import org.apache.iceberg.io.PositionOutputStream;
import org.apache.iceberg.io.SeekableInputStream;
import org.apache.iceberg.parquet.Parquet;
import org.apache.iceberg.spark.SparkSchemaUtil;
import org.apache.iceberg.spark.data.SparkParquetWriters;
import org.apache.iceberg.types.Types;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.connector.catalog.CatalogPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import scala.Option;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

class TestLocalAuthenticatedHadoopFileIO {
  @TempDir Path temporaryDirectory;

  @Test
  void testLegacyOptimizerSerializationVersion() {
    assertEquals(
        7826112849333541024L,
        ObjectStreamClass.lookup(AuthenticatedHadoopFileIO.class).getSerialVersionUID());
  }

  @Test
  void testWorkerIdentityAndSerialization() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      // Start the worker before entering any catalog doAs scope.
      String workerUser =
          worker.submit(() -> UserGroupInformation.getCurrentUser().getUserName()).get();
      Path data = temporaryDirectory.resolve("data");
      Files.write(data, new byte[] {42});
      for (String user : new String[] {"catalog-a", "catalog-b", "catalog-a"}) {
        TableMetaStore metaStore = metaStore(user);
        try (FileIO original = load(metaStore);
            FileIO restored = roundTrip(original)) {
          for (FileIO io : new FileIO[] {original, restored}) {
            worker
                .submit(
                    () -> {
                      RecordingFileSystem.OWNER.remove();
                      try (SeekableInputStream stream =
                          io.newInputFile(data.toUri().toString()).newStream()) {
                        assertEquals(42, stream.read());
                      }
                      assertEquals(user, RecordingFileSystem.OWNER.get());
                      RecordingFileSystem.OWNER.remove();
                      io.newInputFile(data.toUri().toString(), 1);
                      assertEquals(user, RecordingFileSystem.OWNER.get());
                      RecordingFileSystem.OWNER.remove();
                      io.newOutputFile(data.toUri().toString());
                      assertEquals(user, RecordingFileSystem.OWNER.get());
                      assertEquals(workerUser, UserGroupInformation.getCurrentUser().getUserName());
                      return null;
                    })
                .get();
          }
        }
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void testInitializationScopeIsRestoredOnFailure() {
    TableMetaStore first = metaStore("catalog-a");
    TableMetaStore second = metaStore("catalog-b");
    LocalAuthenticatedHadoopFileIO.withMetaStore(
        first,
        () -> {
          assertThrows(
              IllegalStateException.class,
              () ->
                  LocalAuthenticatedHadoopFileIO.withMetaStore(
                      second,
                      () -> {
                        throw new IllegalStateException("initialization failed");
                      }));
          try (LocalAuthenticatedHadoopFileIO io = new LocalAuthenticatedHadoopFileIO()) {
            assertSame(first, io.getTableMetaStore());
          }
          return null;
        });
    assertThrows(NullPointerException.class, LocalAuthenticatedHadoopFileIO::new);
  }

  @Test
  void testOnlyDefaultHadoopIOIsReplaced() {
    Map<String, String> conf = new HashMap<>();
    String prefix = "spark.sql.catalog.test";
    conf.put(prefix, SparkContextUtil.ICEBERG_CATALOG);
    conf.put(prefix + ".type", "hive");
    TableMetaStore kerberos =
        TableMetaStore.builder()
            .withKrbAuth(new byte[0], new byte[0], "catalog@REALM")
            .buildForTest();
    assertTrue(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    assertFalse(LocalSessionFactory.useAuthenticatedFileIO("test", conf, TableMetaStore.EMPTY));
    conf.put(prefix + ".io-impl", HadoopFileIO.class.getName());
    assertTrue(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    conf.put(prefix + ".io-impl", "custom.FileIO");
    assertFalse(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    conf.remove(prefix + ".io-impl");
    conf.put(prefix + ".type", "rest");
    assertFalse(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    conf.put(prefix + ".type", "hadoop");
    assertTrue(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    conf.put(prefix + ".catalog-impl", "custom.Catalog");
    assertFalse(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
    conf.remove(prefix + ".catalog-impl");
    conf.put(prefix, SparkContextUtil.PAIMON_CATALOG);
    assertFalse(LocalSessionFactory.useAuthenticatedFileIO("test", conf, kerberos));
  }

  @Test
  void testFactoryInitializesCatalogWithBoundIdentity() {
    SparkSession baseSession = mock(SparkSession.class);
    SparkSession session = mock(SparkSession.class, RETURNS_DEEP_STUBS);
    when(baseSession.cloneSession()).thenReturn(session);
    doCallRealMethod().when(session).withActive(any());
    TableMetaStore metaStore = metaStore("catalog-factory");
    when(session.sessionState().catalogManager().catalog("test"))
        .thenAnswer(
            invocation -> {
              assertSame(session, SparkSession.getActiveSession().get());
              verify(session.conf())
                  .set(
                      "spark.sql.catalog.test.io-impl",
                      LocalAuthenticatedHadoopFileIO.class.getName());
              try (FileIO io =
                  CatalogUtil.loadFileIO(
                      LocalAuthenticatedHadoopFileIO.class.getName(),
                      Collections.emptyMap(),
                      metaStore.getConfiguration())) {
                assertSame(metaStore, ((LocalAuthenticatedHadoopFileIO) io).getTableMetaStore());
                assertEquals(
                    "catalog-factory", UserGroupInformation.getCurrentUser().getUserName());
              }
              return null;
            });
    LocalSessionFactory factory =
        new LocalSessionFactory() {
          @Override
          protected synchronized SparkSession lazyInitContext() {
            return baseSession;
          }
        };
    factory.sensitiveConfKeys = Collections.emptyList();
    Configurations conf = new Configurations();
    conf.set(SessionConfigOptions.CATALOGS, Collections.singletonList("test"));
    conf.set(SessionConfigOptions.catalogConnector("test"), "iceberg");
    conf.set(SessionConfigOptions.catalogProperty("test", "type"), "hive");
    factory.create(metaStore, conf);
    verify(session.sessionState().catalogManager()).catalog("test");
    assertThrows(NullPointerException.class, LocalAuthenticatedHadoopFileIO::new);
  }

  @Test
  @SuppressWarnings("unchecked")
  void testBlockLocationsAfterTableSerialization() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      String workerUser =
          worker.submit(() -> UserGroupInformation.getCurrentUser().getUserName()).get();
      for (String user : new String[] {"locality-a", "locality-b", "locality-a"}) {
        try (FileIO io = load(metaStore(user))) {
          Table table = mock(Table.class);
          when(table.name()).thenReturn("test");
          when(table.location()).thenReturn(temporaryDirectory.toUri().toString());
          when(table.schema()).thenReturn(new Schema());
          when(table.spec()).thenReturn(PartitionSpec.unpartitioned());
          when(table.specs())
              .thenReturn(Collections.singletonMap(0, PartitionSpec.unpartitioned()));
          when(table.sortOrder()).thenReturn(SortOrder.unsorted());
          when(table.io()).thenReturn(io);
          // Exercise the table serialization path, including serializeConfWith, used for
          // broadcasting.
          Table restored = roundTrip(SerializableTable.copyOf(table));
          try (FileIO restoredIO = restored.io()) {
            assertTrue(restoredIO instanceof LocalAuthenticatedHadoopFileIO);
            FileScanTask task = mock(FileScanTask.class, RETURNS_DEEP_STUBS);
            String location = temporaryDirectory.resolve("data.parquet").toUri().toString();
            when(task.file().location()).thenReturn(location);
            when(task.length()).thenReturn(1L);
            ScanTaskGroup<FileScanTask> group = mock(ScanTaskGroup.class);
            when(group.tasks()).thenReturn(Collections.singletonList(task));
            worker
                .submit(
                    () -> {
                      assertTrue(restored.io().newInputFile(location) instanceof HadoopInputFile);
                      assertTrue(Util.mayHaveBlockLocations(restored.io(), location));
                      // The synthetic host is the filesystem client's captured identity. Empty
                      // locality
                      // must
                      // fail this assertion rather than hide an authentication failure by skipping
                      // the
                      // RPC.
                      assertArrayEquals(
                          new String[] {user}, Util.blockLocations(restored.io(), group));
                      assertEquals(workerUser, UserGroupInformation.getCurrentUser().getUserName());
                      return null;
                    })
                .get();
          }
        }
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void testManifestReadOnExistingWorker() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      String workerUser =
          worker.submit(() -> UserGroupInformation.getCurrentUser().getUserName()).get();
      Path path = temporaryDirectory.resolve("manifest.avro");
      DataFile data =
          DataFiles.builder(PartitionSpec.unpartitioned())
              .withPath(temporaryDirectory.resolve("data.parquet").toUri().toString())
              .withFileSizeInBytes(1)
              .withRecordCount(1)
              .build();
      ManifestWriter<DataFile> writer =
          ManifestFiles.write(
              1,
              PartitionSpec.unpartitioned(),
              org.apache.iceberg.Files.localOutput(path.toFile()),
              1L);
      try (ManifestWriter<DataFile> closeableWriter = writer) {
        closeableWriter.add(data);
      }
      ManifestFile manifest = writer.toManifestFile();
      for (String user : new String[] {"manifest-a", "manifest-b", "manifest-a"}) {
        try (FileIO original = load(metaStore(user));
            FileIO io = roundTrip(original)) {
          worker
              .submit(
                  () -> {
                    RecordingFileSystem.OWNER.remove();
                    try (ManifestReader<DataFile> reader = ManifestFiles.read(manifest, io)) {
                      assertEquals(
                          data.path().toString(), reader.iterator().next().path().toString());
                    }
                    assertEquals(user, RecordingFileSystem.OWNER.get());
                    assertEquals(workerUser, UserGroupInformation.getCurrentUser().getUserName());
                    return null;
                  })
              .get();
        }
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void testCatalogInitializationWithRealSparkSession() {
    Option<SparkSession> oldActive = SparkSession.getActiveSession();
    Option<SparkSession> oldDefault = SparkSession.getDefaultSession();
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    try (SparkSession baseSession =
        SparkSession.builder()
            .master("local[1]")
            .appName("terminal-catalog-auth-test")
            .config("spark.ui.enabled", "false")
            .config("spark.driver.host", "127.0.0.1")
            .config("spark.driver.bindAddress", "127.0.0.1")
            .getOrCreate()) {
      // Cloned sessions share this SparkContext; only the owning base session closes it.
      SparkSession rootSession = baseSession;
      LocalSessionFactory factory =
          new LocalSessionFactory() {
            @Override
            protected synchronized SparkSession lazyInitContext() {
              return rootSession;
            }
          };
      factory.sensitiveConfKeys = Collections.emptyList();
      Configurations conf = new Configurations();
      conf.set(SessionConfigOptions.CATALOGS, Collections.singletonList("testHive1"));
      conf.set(SessionConfigOptions.catalogConnector("testHive1"), "iceberg");
      conf.set(SessionConfigOptions.catalogProperty("testHive1", "type"), "hive");
      // Initialize a real HiveCatalog without issuing HMS requests. Only the cloned session is
      // configured with this catalog; the root session is deliberately still active.
      for (String user : new String[] {"session-a", "session-b"}) {
        SparkSession.setActiveSession(rootSession);
        assertFalse(rootSession.conf().getOption("spark.sql.catalog.testHive1").isDefined());
        LocalTerminalSession terminal =
            (LocalTerminalSession) factory.create(metaStore(user), conf);
        CatalogPlugin catalog =
            terminal.session.sessionState().catalogManager().catalog("testHive1");
        assertEquals("testHive1", catalog.name());
        assertSame(rootSession, SparkSession.getActiveSession().get());
        assertThrows(NullPointerException.class, LocalAuthenticatedHadoopFileIO::new);
      }
      // Exercise the exceptional path after withActive has switched to the cloned session.
      conf.set(SessionConfigOptions.catalogProperty("testHive1", "type"), "hadoop");
      // HadoopCatalog requires warehouse; leaving it unset makes initialization fail.
      assertThrows(
          RuntimeException.class, () -> factory.create(metaStore("session-failure"), conf));
      assertSame(rootSession, SparkSession.getActiveSession().get());
      assertThrows(NullPointerException.class, LocalAuthenticatedHadoopFileIO::new);
    } finally {
      SparkSession.clearActiveSession();
      SparkSession.clearDefaultSession();
      if (oldActive.isDefined()) {
        SparkSession.setActiveSession(oldActive.get());
      }
      if (oldDefault.isDefined()) {
        SparkSession.setDefaultSession(oldDefault.get());
      }
    }
  }

  @Test
  void testParquetWritesUseCatalogIdentityOnExistingWorker() throws Exception {
    TableMetaStore catalogA = metaStore("writer-a");
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      catalogA.doAs(
          () -> worker.submit(() -> UserGroupInformation.getCurrentUser().getUserName()).get());
      Schema schema = new Schema(Types.NestedField.required(1, "id", Types.IntegerType.get()));
      int index = 0;
      for (String user : new String[] {"writer-a", "writer-b", "writer-a"}) {
        try (FileIO original = load(metaStore(user));
            FileIO restored = roundTrip(original)) {
          for (FileIO io : new FileIO[] {original, restored}) {
            Path path = temporaryDirectory.resolve("write-" + index++ + ".parquet");
            OutputFile output = io.newOutputFile(path.toUri().toString());
            for (boolean overwrite : new boolean[] {false, true}) {
              worker
                  .submit(
                      () -> {
                        assertEquals(
                            "writer-a", UserGroupInformation.getCurrentUser().getUserName());
                        RecordingFileSystem.CREATED_BY.remove();
                        try (FileAppender<InternalRow> appender =
                            Parquet.write(output)
                                .schema(schema)
                                .overwrite(overwrite)
                                .createWriterFunc(
                                    type ->
                                        SparkParquetWriters.buildWriter(
                                            SparkSchemaUtil.convert(schema), type))
                                .build()) {
                          appender.add(new GenericInternalRow(new Object[] {1}));
                        }
                        assertEquals(user, RecordingFileSystem.CREATED_BY.get());
                        assertEquals(
                            "writer-a", UserGroupInformation.getCurrentUser().getUserName());
                        return null;
                      })
                  .get();
              byte[] bytes = Files.readAllBytes(path);
              assertTrue(bytes.length > 8);
              assertArrayEquals(
                  new byte[] {'P', 'A', 'R', '1'},
                  Arrays.copyOfRange(bytes, bytes.length - 4, bytes.length));
            }
          }
        }
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void testOutputFilePreservesNativeEncryptionAndInputContract() {
    try (FileIO io = load(metaStore("output-contract"))) {
      OutputFile output =
          io.newOutputFile(temporaryDirectory.resolve("contract.parquet").toUri().toString());
      NativeFileCryptoParameters parameters = mock(NativeFileCryptoParameters.class);
      NativelyEncryptedFile encrypted = (NativelyEncryptedFile) output;
      encrypted.setNativeCryptoParameters(parameters);
      assertSame(parameters, encrypted.nativeCryptoParameters());
      assertTrue(output.toInputFile() instanceof HadoopInputFile);
      assertEquals(output.location(), output.toInputFile().location());
      assertEquals(
          -2002536618692529964L,
          ObjectStreamClass.lookup(LocalAuthenticatedHadoopFileIO.class).getSerialVersionUID());
    }
  }

  @Test
  void testParquetClosesTheOriginalOutputStream() throws Exception {
    Schema schema = new Schema(Types.NestedField.required(1, "id", Types.IntegerType.get()));
    try (FileIO io = load(metaStore("stream-owner"))) {
      OutputFile output =
          io.newOutputFile(temporaryDirectory.resolve("stream.parquet").toUri().toString());
      for (boolean overwrite : new boolean[] {false, true}) {
        // Keep a spy alive so this verifies ownership deterministically, without relying on GC.
        try (PositionOutputStream stream =
            spy(overwrite ? output.createOrOverwrite() : output.create())) {
          OutputFile trackedOutput = mock(OutputFile.class);
          when(trackedOutput.location()).thenReturn(output.location());
          when(trackedOutput.create()).thenReturn(stream);
          when(trackedOutput.createOrOverwrite()).thenReturn(stream);
          try (FileAppender<InternalRow> appender =
              Parquet.write(trackedOutput)
                  .schema(schema)
                  .overwrite(overwrite)
                  .createWriterFunc(
                      type ->
                          SparkParquetWriters.buildWriter(SparkSchemaUtil.convert(schema), type))
                  .build()) {
            appender.add(new GenericInternalRow(new Object[] {1}));
          }
          // Parquet must close the original Iceberg wrapper, not only its Hadoop delegate.
          verify(stream).close();
        }
      }
    }
  }

  private static TableMetaStore metaStore(String user) {
    Configuration conf = new Configuration(false);
    conf.set("fs.file.impl", RecordingFileSystem.class.getName());
    conf.setBoolean("fs.file.impl.disable.cache", true);
    return TableMetaStore.builder().withSimpleAuth(user).withConfiguration(conf).buildForTest();
  }

  private static FileIO load(TableMetaStore metaStore) {
    return LocalAuthenticatedHadoopFileIO.withMetaStore(
        metaStore,
        () ->
            CatalogUtil.loadFileIO(
                LocalAuthenticatedHadoopFileIO.class.getName(),
                Collections.emptyMap(),
                metaStore.getConfiguration()));
  }

  @SuppressWarnings("unchecked")
  private static <T> T roundTrip(T io) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(io);
    }
    try (ObjectInputStream in =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return (T) in.readObject();
    }
  }

  public static class RecordingFileSystem extends RawLocalFileSystem {
    static final ThreadLocal<String> OWNER = new ThreadLocal<>();
    static final ThreadLocal<String> CREATED_BY = new ThreadLocal<>();
    private String clientUser;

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
      CREATED_BY.set(clientUser);
      return super.create(
          path, permission, overwrite, bufferSize, replication, blockSize, progress);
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
      CREATED_BY.set(clientUser);
      return super.create(path, overwrite, bufferSize, replication, blockSize, progress);
    }

    // Emulate HDFS locality eligibility and client identity without requiring a live HDFS cluster.
    @Override
    public String getScheme() {
      return "hdfs";
    }

    @Override
    public BlockLocation[] getFileBlockLocations(
        org.apache.hadoop.fs.Path path, long start, long len) throws IOException {
      return new BlockLocation[] {
        new BlockLocation(new String[] {clientUser}, new String[] {clientUser}, start, len)
      };
    }

    @Override
    public void initialize(URI uri, Configuration conf) throws IOException {
      super.initialize(uri, conf);
      clientUser = UserGroupInformation.getCurrentUser().getUserName();
      OWNER.set(clientUser);
    }
  }
}
