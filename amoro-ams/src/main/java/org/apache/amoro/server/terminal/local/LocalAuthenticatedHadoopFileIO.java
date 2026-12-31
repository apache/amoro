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

import org.apache.amoro.io.AuthenticatedHadoopFileIO;
import org.apache.amoro.table.TableMetaStore;
import org.apache.iceberg.encryption.NativeFileCryptoParameters;
import org.apache.iceberg.encryption.NativelyEncryptedFile;
import org.apache.iceberg.hadoop.HadoopOutputFile;
import org.apache.iceberg.io.InputFile;
import org.apache.iceberg.io.OutputFile;
import org.apache.iceberg.io.PositionOutputStream;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Catalog-bound Hadoop FileIO for the local Terminal.
 *
 * <p>The initialization scope only bridges Iceberg's no-argument constructor. The superclass owns
 * the serializable TableMetaStore, so worker threads and deserialized tables do not depend on this
 * thread-local. Keeping HadoopFileIO and native HadoopInputFile types also preserves block
 * locality.
 */
public class LocalAuthenticatedHadoopFileIO extends AuthenticatedHadoopFileIO {
  // Keep compatibility with previously broadcast local Terminal tables.
  private static final long serialVersionUID = -2002536618692529964L;

  private static final ThreadLocal<TableMetaStore> INITIALIZING_META_STORE = new ThreadLocal<>();

  /** Called reflectively by Iceberg while the local catalog is initialized. */
  public LocalAuthenticatedHadoopFileIO() {
    super(
        Objects.requireNonNull(
            INITIALIZING_META_STORE.get(),
            "Local authenticated FileIO must be initialized with a catalog TableMetaStore"));
  }

  @Override
  public OutputFile newOutputFile(String path) {
    return new CatalogOutputFile((HadoopOutputFile) super.newOutputFile(path), getTableMetaStore());
  }

  /**
   * Keep format adapters on the OutputFile API. Parquet unwraps HadoopOutputFile into a path and
   * configuration and obtains another FileSystem outside the catalog's doAs scope.
   */
  private static class CatalogOutputFile implements OutputFile, NativelyEncryptedFile {
    private final HadoopOutputFile delegate;
    private final TableMetaStore metaStore;

    private CatalogOutputFile(HadoopOutputFile delegate, TableMetaStore metaStore) {
      this.delegate = delegate;
      this.metaStore = metaStore;
    }

    @Override
    public PositionOutputStream create() {
      return new RetainedOutputStream(metaStore.doAs(delegate::create));
    }

    @Override
    public PositionOutputStream createOrOverwrite() {
      return new RetainedOutputStream(metaStore.doAs(delegate::createOrOverwrite));
    }

    @Override
    public String location() {
      return delegate.location();
    }

    @Override
    public InputFile toInputFile() {
      return metaStore.doAs(delegate::toInputFile);
    }

    @Override
    public NativeFileCryptoParameters nativeCryptoParameters() {
      return delegate.nativeCryptoParameters();
    }

    @Override
    public void setNativeCryptoParameters(NativeFileCryptoParameters parameters) {
      delegate.setNativeCryptoParameters(parameters);
    }

    @Override
    public String toString() {
      return location();
    }
  }

  /**
   * Do not implement DelegatingOutputStream: Parquet would unwrap the Hadoop stream and discard
   * Iceberg's wrapper, whose finalizer can then close the underlying stream while it is in use.
   */
  private static class RetainedOutputStream extends PositionOutputStream {
    private final PositionOutputStream delegate;

    private RetainedOutputStream(PositionOutputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public long getPos() throws IOException {
      return delegate.getPos();
    }

    @Override
    public void write(int value) throws IOException {
      delegate.write(value);
    }

    @Override
    public void write(byte[] bytes) throws IOException {
      delegate.write(bytes);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      delegate.write(bytes, offset, length);
    }

    @Override
    public void flush() throws IOException {
      delegate.flush();
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }

  static <T> T withMetaStore(TableMetaStore metaStore, Supplier<T> initializeCatalog) {
    TableMetaStore previous = INITIALIZING_META_STORE.get();
    INITIALIZING_META_STORE.set(Objects.requireNonNull(metaStore, "metaStore"));
    try {
      // Spark initialization may reset Hadoop security configuration. Re-enter the catalog's
      // doAs here, after Spark has initialized, before constructing any catalog filesystem clients.
      return metaStore.doAs(initializeCatalog::get);
    } finally {
      if (previous == null) {
        INITIALIZING_META_STORE.remove();
      } else {
        INITIALIZING_META_STORE.set(previous);
      }
    }
  }
}
