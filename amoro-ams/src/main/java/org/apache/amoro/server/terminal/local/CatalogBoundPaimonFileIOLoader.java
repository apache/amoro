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
import org.apache.paimon.catalog.CatalogContext;
import org.apache.paimon.fs.FileIO;
import org.apache.paimon.fs.FileIOLoader;
import org.apache.paimon.fs.Path;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Per-catalog loader; deliberately not registered as a global Paimon filesystem provider. */
class CatalogBoundPaimonFileIOLoader implements FileIOLoader {
  private final TableMetaStore metaStore;
  private final CatalogContext originalContext;

  CatalogBoundPaimonFileIOLoader(TableMetaStore metaStore, CatalogContext originalContext) {
    this.metaStore = metaStore;
    this.originalContext = originalContext;
  }

  static boolean supports(String scheme) {
    return "hdfs".equalsIgnoreCase(scheme) || "viewfs".equalsIgnoreCase(scheme);
  }

  static boolean usesDefaultHadoopLoader(String scheme) {
    FileIOLoader loader = FileIO.discoverLoaders().get(scheme);
    return loader == null
        || loader.getClass().equals(org.apache.paimon.fs.hadoop.HadoopFileIOLoader.class)
        || loader.getClass().equals(org.apache.paimon.fs.hadoop.HadoopViewFsFileIOLoader.class);
  }

  @Override
  public String getScheme() {
    return "hdfs";
  }

  @Override
  public FileIO load(Path path) {
    // Paimon's preferred-loader probe does not check getScheme().
    if (supports(path.toUri().getScheme()) && usesDefaultHadoopLoader(path.toUri().getScheme())) {
      return new CatalogBoundPaimonHadoopFileIO(metaStore);
    }
    try {
      // This context has no preferred loader, so delegation cannot recurse into this instance.
      return FileIO.get(path, originalContext);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
