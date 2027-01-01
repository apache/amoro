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

package org.apache.amoro.server.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.amoro.CommonUnifiedCatalog;
import org.apache.amoro.FormatCatalog;
import org.apache.amoro.FormatCatalogFactory;
import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableRuntime;
import org.apache.amoro.UnifiedCatalog;
import org.apache.amoro.api.CatalogMeta;
import org.apache.amoro.catalog.CatalogTestHelpers;
import org.apache.amoro.config.Configurations;
import org.apache.amoro.properties.CatalogMetaProperties;
import org.apache.amoro.server.AmoroManagementConf;
import org.apache.amoro.server.persistence.PersistentBase;
import org.apache.amoro.server.persistence.mapper.CatalogMetaMapper;
import org.apache.amoro.server.persistence.mapper.TableMetaMapper;
import org.apache.amoro.server.table.DefaultTableService;
import org.apache.amoro.server.table.DerbyPersistence;
import org.apache.amoro.table.TableMetaStore;
import org.apache.amoro.table.TableRuntimeFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.PatternSyntaxException;

class TestCatalogDiscoveryReliability extends PersistentBase {
  @BeforeAll
  static void initializePersistence() {
    new DerbyPersistence();
  }

  @ParameterizedTest
  @CsvSource({
    "database-filter,true",
    "table-filter,true",
    "database-filter,false",
    "table-filter,false"
  })
  void rejectsInvalidNameFilterBeforePersisting(
      String key, boolean loaded, @TempDir java.nio.file.Path warehouse) {
    DefaultCatalogManager manager = new DefaultCatalogManager(new Configurations());
    CatalogMeta meta = metadata("invalid_filter_" + loaded + key.replace("-", "_"), warehouse);
    manager.createCatalog(meta);
    String name = meta.getCatalogName();
    try {
      CatalogMeta original = manager.getCatalogMeta(name);
      if (!loaded) {
        manager.removeServerCatalog(name);
      }
      CatalogMeta invalid = original.deepCopy();
      invalid.putToCatalogProperties(key, "[");
      assertThrows(PatternSyntaxException.class, () -> manager.updateCatalog(invalid));
      assertEquals(original, getAs(CatalogMetaMapper.class, mapper -> mapper.getCatalog(name)));
      assertEquals(original, manager.getServerCatalog(name).getMetadata());
    } finally {
      manager.dropCatalog(name);
    }
  }

  @Test
  void rejectsInvalidReloadWithoutReplacingMetadata(@TempDir java.nio.file.Path warehouse) {
    CatalogMeta original = metadata("invalid_reload", warehouse);
    ExternalCatalog catalog = new ExternalCatalog(original);
    CatalogMeta invalid = original.deepCopy();
    invalid.putToCatalogProperties(CatalogMetaProperties.KEY_DATABASE_FILTER, "[");
    assertThrows(PatternSyntaxException.class, () -> catalog.reload(invalid));
    assertEquals(original, catalog.getMetadata());
    catalog.reload(original);
    assertEquals(original, catalog.getMetadata());
  }

  @Test
  void failedRefreshFailsClosedAndSameMetadataReloadRetries(@TempDir java.nio.file.Path warehouse) {
    CatalogMeta original = metadata("failed_refresh", warehouse);
    CatalogMeta updated = original.deepCopy();
    updated.putToCatalogProperties("uri", "thrift://unused:9083");
    ExternalCatalog catalog = new ExternalCatalog(original);
    UnifiedCatalog unified = mock(UnifiedCatalog.class);
    catalog.unifiedCatalog = unified;
    when(unified.listDatabases()).thenReturn(List.of("shared"));
    doThrow(new IllegalStateException("refresh failed")).doNothing().when(unified).refresh();

    assertEquals(List.of("shared"), catalog.listDatabases());
    assertThrows(IllegalStateException.class, () -> catalog.reload(updated));
    assertThrows(IllegalStateException.class, catalog::listDatabases);
    assertThrows(IllegalStateException.class, catalog::listTables);
    assertThrows(IllegalStateException.class, () -> catalog.listTables("shared"));

    // The failed refresh has the same metadata as the retry. It must not be skipped
    // as an equal reload; a successful retry rebuilds the derived catalog state and opens reads.
    catalog.reload(updated);
    assertEquals(List.of("shared"), catalog.listDatabases());
    verify(unified, times(2)).refresh();
  }

  @Test
  void commonCatalogRetriesAFormatFactoryFailureForTheSameMetadata(
      @TempDir java.nio.file.Path temporaryDirectory) throws Exception {
    CatalogMeta original = metadata("common_refresh_retry", temporaryDirectory);
    original.putToCatalogProperties(
        CatalogMetaProperties.TABLE_FORMATS, FailingFormatCatalogFactory.FORMAT.name());
    CatalogMeta updated = original.deepCopy();
    updated.putToCatalogProperties("refresh-retry-version", "1");
    AtomicBoolean useUpdated = new AtomicBoolean();
    Supplier<CatalogMeta> metadataSupplier =
        () -> (useUpdated.get() ? updated : original).deepCopy();
    FailingFormatCatalogFactory.reset();

    java.nio.file.Path servicesDirectory = temporaryDirectory.resolve("META-INF/services");
    Files.createDirectories(servicesDirectory);
    Files.writeString(
        servicesDirectory.resolve(FormatCatalogFactory.class.getName()),
        FailingFormatCatalogFactory.class.getName() + "\n",
        StandardCharsets.UTF_8);
    ClassLoader previous = Thread.currentThread().getContextClassLoader();
    try (URLClassLoader serviceClassLoader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      Thread.currentThread().setContextClassLoader(serviceClassLoader);
      CommonUnifiedCatalog catalog = new CommonUnifiedCatalog(metadataSupplier, Map.of());
      useUpdated.set(true);
      FailingFormatCatalogFactory.failNext();

      assertThrows(IllegalStateException.class, catalog::refresh);
      catalog.refresh();

      assertEquals(3, FailingFormatCatalogFactory.createCalls());
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void rejectsDiscoveryCycleWhenDatabaseListingSubmissionIsRejected() throws Exception {
    String catalogName = "rejected_listing";
    ServerTableIdentifier registered =
        ServerTableIdentifier.of(catalogName, "shared", "events", TableFormat.ICEBERG);
    doAs(TableMetaMapper.class, mapper -> mapper.insertTable(registered));
    ExternalCatalog catalog = mock(ExternalCatalog.class, CALLS_REAL_METHODS);
    doReturn(catalogName).when(catalog).name();
    doReturn(List.of("available", "shared")).when(catalog).listDatabases();
    doReturn(List.of()).when(catalog).listTables(any());
    DefaultTableService service =
        new DefaultTableService(
            new Configurations(), mock(CatalogManager.class), mock(TableRuntimeFactory.class));
    ExecutorService executor = mock(ExecutorService.class);
    AtomicInteger submissions = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (submissions.incrementAndGet() == 2) {
                throw new RejectedExecutionException("reject second submission");
              }
              ((Runnable) invocation.getArgument(0)).run();
              return null;
            })
        .when(executor)
        .execute(any(Runnable.class));
    set(service, DefaultTableService.class, "tableExplorerExecutors", executor);
    try {
      assertThrows(RuntimeException.class, () -> service.exploreExternalCatalog(catalog));
      verify(catalog).listTables("available");
      assertEquals(2, submissions.get());
      assertEquals(
          registered,
          getAs(
              TableMetaMapper.class,
              mapper -> mapper.selectTableIdentifier(catalogName, "shared", "events")));
    } finally {
      doAs(TableMetaMapper.class, mapper -> mapper.deleteTableIdById(registered.getId()));
      service.dispose();
    }
  }

  @Test
  void cleanupFailureDoesNotCancelPeriodicDiscovery() throws Exception {
    CatalogManager manager = mock(CatalogManager.class);
    when(manager.getServerCatalogs()).thenReturn(List.of());
    AtomicInteger cleanupAttempts = new AtomicInteger();
    CountDownLatch recovered = new CountDownLatch(1);
    when(manager.listCatalogMetas())
        .thenAnswer(
            invocation -> {
              if (cleanupAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("catalog cleanup read failed");
              }
              recovered.countDown();
              return List.of();
            });
    Configurations configuration = new Configurations();
    configuration.set(
        AmoroManagementConf.REFRESH_EXTERNAL_CATALOGS_INTERVAL, Duration.ofMillis(20));
    TableRuntimeFactory factory = mock(TableRuntimeFactory.class);
    when(factory.accept(any(), any())).thenReturn(Optional.empty());
    DefaultTableService service = new DefaultTableService(configuration, manager, factory);
    try {
      service.initialize();
      // Periodic discovery is a leader-exclusive task started explicitly by the service container.
      service.startLeaderTasks();
      assertTrue(
          recovered.await(5, TimeUnit.SECONDS), "periodic discovery must resume after failure");
    } finally {
      service.dispose();
    }
  }

  @Test
  void catalogListingFailureDoesNotStopTheNextDiscoveryCycle() throws Exception {
    CatalogManager manager = mock(CatalogManager.class);
    AtomicInteger listingAttempts = new AtomicInteger();
    CompletableFuture<Integer> firstCleanupAttempt = new CompletableFuture<>();
    when(manager.getServerCatalogs())
        .thenAnswer(
            invocation -> {
              if (listingAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("catalog metadata refresh failed");
              }
              return List.of();
            });
    when(manager.listCatalogMetas())
        .thenAnswer(
            invocation -> {
              firstCleanupAttempt.complete(listingAttempts.get());
              return List.of();
            });
    Configurations configuration = new Configurations();
    configuration.set(
        AmoroManagementConf.REFRESH_EXTERNAL_CATALOGS_INTERVAL, Duration.ofMillis(20));
    DefaultTableService service =
        new DefaultTableService(configuration, manager, mock(TableRuntimeFactory.class));
    try {
      service.initialize();
      service.startLeaderTasks();
      assertEquals(2, firstCleanupAttempt.get(5, TimeUnit.SECONDS).intValue());
    } finally {
      service.dispose();
    }
  }

  @ParameterizedTest(name = "previously loaded: {0}")
  @ValueSource(booleans = {false, true})
  void persistentlyFailingCatalogDoesNotBlockHealthyDiscovery(
      boolean loaded, @TempDir java.nio.file.Path warehouse) throws Exception {
    CatalogMeta original = metadata("broken_catalog", warehouse);
    CatalogMeta invalid = original.deepCopy();
    invalid.putToCatalogProperties(CatalogMetaProperties.KEY_DATABASE_FILTER, "[");
    CatalogMeta healthyMeta = metadata("healthy_catalog", warehouse);

    Configurations configuration = new Configurations();
    configuration.set(
        AmoroManagementConf.REFRESH_EXTERNAL_CATALOGS_INTERVAL, Duration.ofMillis(100));
    DefaultCatalogManager manager = spy(new DefaultCatalogManager(configuration));
    ExternalCatalog failed = loaded ? spy(new ExternalCatalog(original)) : null;
    if (failed != null) {
      manager.setServerCatalog(failed);
    }
    ExternalCatalog healthy = mock(ExternalCatalog.class);
    when(healthy.name()).thenReturn(healthyMeta.getCatalogName());
    when(healthy.listDatabases()).thenReturn(List.of("shared"));
    CountDownLatch healthyScans = new CountDownLatch(3);
    when(healthy.listTables("shared"))
        .thenAnswer(
            invocation -> {
              healthyScans.countDown();
              return List.of();
            });
    manager.setServerCatalog(healthy);

    // Hold the first scheduled round until the existing table runtime is installed.
    CompletableFuture<Void> runtimeInstalled = new CompletableFuture<>();
    doAnswer(
            invocation -> {
              runtimeInstalled.get(5, TimeUnit.SECONDS);
              return List.of(invalid, healthyMeta);
            })
        .when(manager)
        .listCatalogMetas();
    ServerTableIdentifier registered =
        ServerTableIdentifier.of(
            original.getCatalogName(), "shared", "events", TableFormat.ICEBERG);
    TableRuntime runtime = mock(TableRuntime.class);
    doAs(TableMetaMapper.class, mapper -> mapper.insertTable(registered));
    when(runtime.getTableIdentifier()).thenReturn(registered);
    DefaultTableService service =
        new DefaultTableService(configuration, manager, mock(TableRuntimeFactory.class));
    try {
      service.initialize();
      service.setRuntime(runtime);
      service.startLeaderTasks();
      runtimeInstalled.complete(null);
      // The third scan guarantees the preceding two rounds reached post-scan cleanup.
      assertTrue(healthyScans.await(5, TimeUnit.SECONDS), "healthy catalog must keep scanning");
      if (failed != null) {
        verify(failed, never()).listDatabases();
      }
      assertSame(runtime, service.getRuntime(registered.getId()));
      assertEquals(
          registered,
          getAs(
              TableMetaMapper.class,
              mapper ->
                  mapper.selectTableIdentifier(original.getCatalogName(), "shared", "events")));
    } finally {
      service.dispose();
      doAs(TableMetaMapper.class, mapper -> mapper.deleteTableIdById(registered.getId()));
    }
  }

  private static CatalogMeta metadata(String name, java.nio.file.Path warehouse) {
    return CatalogTestHelpers.buildCatalogMeta(
        name,
        CatalogMetaProperties.CATALOG_TYPE_HIVE,
        new HashMap<>(Map.of(CatalogMetaProperties.KEY_WAREHOUSE, warehouse.toUri().toString())),
        TableFormat.ICEBERG);
  }

  private static void set(Object target, Class<?> type, String name, Object value)
      throws Exception {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  public static class FailingFormatCatalogFactory implements FormatCatalogFactory {
    private static final TableFormat FORMAT = TableFormat.register("TEST_REFRESH_RETRY");
    private static final AtomicBoolean FAIL_NEXT = new AtomicBoolean();
    private static final AtomicInteger CREATE_CALLS = new AtomicInteger();

    public FailingFormatCatalogFactory() {}

    static void reset() {
      FAIL_NEXT.set(false);
      CREATE_CALLS.set(0);
    }

    static void failNext() {
      FAIL_NEXT.set(true);
    }

    static int createCalls() {
      return CREATE_CALLS.get();
    }

    @Override
    public FormatCatalog create(
        String catalogName,
        String metastoreType,
        Map<String, String> properties,
        TableMetaStore metaStore) {
      CREATE_CALLS.incrementAndGet();
      if (FAIL_NEXT.compareAndSet(true, false)) {
        throw new IllegalStateException("format catalog initialization failed");
      }
      return mock(FormatCatalog.class);
    }

    @Override
    public TableFormat format() {
      return FORMAT;
    }

    @Override
    public Map<String, String> convertCatalogProperties(
        String catalogName, String metastoreType, Map<String, String> unifiedCatalogProperties) {
      return unifiedCatalogProperties;
    }
  }
}
