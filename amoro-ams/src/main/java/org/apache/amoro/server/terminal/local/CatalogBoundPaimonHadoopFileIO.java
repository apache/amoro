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

import org.apache.amoro.table.TableMetaStore;
import org.apache.hadoop.fs.FileSystem;
import org.apache.paimon.fs.FileStatus;
import org.apache.paimon.fs.Path;
import org.apache.paimon.fs.PositionOutputStream;
import org.apache.paimon.fs.SeekableInputStream;
import org.apache.paimon.fs.hadoop.HadoopFileIO;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Paimon Hadoop IO whose filesystem clients belong to one catalog, including after serialization.
 */
public class CatalogBoundPaimonHadoopFileIO extends HadoopFileIO {
  private static final long serialVersionUID = 1L;
  private final TableMetaStore metaStore;

  public CatalogBoundPaimonHadoopFileIO(TableMetaStore metaStore) {
    this.metaStore = Objects.requireNonNull(metaStore, "metaStore");
  }

  private <T> T withIdentity(Callable<T> action) throws IOException {
    try {
      return metaStore.doAs(action);
    } catch (RuntimeException e) {
      if (e.getCause() instanceof IOException) {
        throw (IOException) e.getCause();
      }
      throw e;
    }
  }

  @Override
  protected FileSystem createFileSystem(org.apache.hadoop.fs.Path path) throws IOException {
    return withIdentity(() -> super.createFileSystem(path));
  }

  @Override
  public SeekableInputStream newInputStream(Path path) throws IOException {
    return withIdentity(() -> super.newInputStream(path));
  }

  @Override
  public PositionOutputStream newOutputStream(Path path, boolean overwrite) throws IOException {
    return withIdentity(() -> super.newOutputStream(path, overwrite));
  }

  @Override
  public FileStatus getFileStatus(Path path) throws IOException {
    return withIdentity(() -> super.getFileStatus(path));
  }

  @Override
  public FileStatus[] listStatus(Path path) throws IOException {
    return withIdentity(() -> super.listStatus(path));
  }

  @Override
  public boolean exists(Path path) throws IOException {
    try {
      return withIdentity(() -> super.exists(path));
    } catch (IOException e) {
      // Paimon treats IOException from its preferred loader's exists probe as permission to
      // fall back to an unbound loader. Authentication/access errors must stop initialization.
      throw new UncheckedIOException("Cannot access path with the catalog identity: " + path, e);
    }
  }

  @Override
  public boolean delete(Path path, boolean recursive) throws IOException {
    return withIdentity(() -> super.delete(path, recursive));
  }

  @Override
  public boolean mkdirs(Path path) throws IOException {
    return withIdentity(() -> super.mkdirs(path));
  }

  @Override
  public boolean rename(Path source, Path destination) throws IOException {
    return withIdentity(() -> super.rename(source, destination));
  }

  @Override
  public void overwriteFileUtf8(Path path, String content) throws IOException {
    withIdentity(
        () -> {
          super.overwriteFileUtf8(path, content);
          return null;
        });
  }
}
