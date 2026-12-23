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

package org.apache.amoro.io.writer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.amoro.data.DataTreeNode;
import org.apache.amoro.data.FileNameRules;
import org.apache.amoro.io.AuthenticatedFileIO;
import org.apache.amoro.io.AuthenticatedFileIOAdapter;
import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.PartitionKey;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.TestHelpers;
import org.apache.iceberg.data.GenericAppenderFactory;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.data.parquet.GenericParquetReaders;
import org.apache.iceberg.encryption.PlaintextEncryptionManager;
import org.apache.iceberg.hadoop.HadoopFileIO;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.DeleteSchemaUtil;
import org.apache.iceberg.parquet.Parquet;
import org.apache.iceberg.types.Types;
import org.apache.iceberg.util.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

class TestSortedPosDeleteWriter {
  private static final Schema SCHEMA =
      new Schema(Types.NestedField.required(1, "id", Types.IntegerType.get()));
  private static final String FILE_A = "file:/table/data/a.parquet";
  private static final String FILE_B = "file:/table/data/b.parquet";

  @TempDir private Path temp;
  private final AuthenticatedFileIO io =
      new AuthenticatedFileIOAdapter(new HadoopFileIO(new Configuration(false)));

  @AfterEach
  void closeFileIo() {
    io.close();
  }

  @Test
  void testPositionOnlyWriterWritesSortedUniquePositionsOnClose() throws IOException {
    long largePosition = 1L << 33;
    try (SortedPosDeleteWriter<Record> writer = newPositionOnlyWriter()) {
      writer.delete(FILE_B, largePosition);
      writer.delete(FILE_A, 4L);
      writer.delete(new StringBuilder(FILE_A), 4L);
      writer.delete(FILE_A, 1L);
      writer.delete(FILE_B, 2L);

      assertNoOutputFiles();
      List<DeleteFile> files = writer.complete();
      assertEquals(1, files.size());
      DeleteFile file = files.get(0);
      assertEquals(4L, file.recordCount());
      assertEquals(
          List.of(
              Pair.of(FILE_A, 1L),
              Pair.of(FILE_A, 4L),
              Pair.of(FILE_B, 2L),
              Pair.of(FILE_B, largePosition)),
          readPositions(file));
      assertEquals(2, writer.referencedDataFiles().size());
      assertTrue(writer.referencedDataFiles().containsAll(Set.of(FILE_A, FILE_B)));
      assertEquals(1, writer.complete().size());
    }
  }

  @Test
  void testEmptyPositionOnlyWriterCreatesNoFiles() throws IOException {
    try (SortedPosDeleteWriter<Record> writer = newPositionOnlyWriter()) {
      assertTrue(writer.complete().isEmpty());
      assertTrue(writer.referencedDataFiles().isEmpty());
    }
    assertNoOutputFiles();
  }

  @Test
  void testPositionOnlyRewriteKeepsTreeNodeAndPartitionLayout() throws IOException {
    PartitionSpec spec = PartitionSpec.builderFor(SCHEMA).identity("id").build();
    PartitionKey partition = new PartitionKey(spec, SCHEMA);
    partition.partition(row(7));
    DataTreeNode first = DataTreeNode.ofId(4);
    DataTreeNode second = DataTreeNode.ofId(5);

    try (MixedTreeNodePosDeleteWriter<Record> writer =
        new MixedTreeNodePosDeleteWriter<>(
            new GenericAppenderFactory(SCHEMA, spec),
            FileFormat.PARQUET,
            partition,
            io,
            PlaintextEncryptionManager.instance(),
            1L,
            temp.toString(),
            spec)) {
      writer.setTreeNode(first);
      writer.delete(FILE_B, 2L);
      writer.setTreeNode(second);
      writer.delete(FILE_A, 7L);
      writer.setTreeNode(first);
      writer.delete(FILE_A, 1L);
      writer.delete(FILE_B, 2L);

      List<DeleteFile> files = writer.complete();
      assertEquals(2, files.size());
      Map<DataTreeNode, DeleteFile> filesByNode =
          files.stream()
              .collect(
                  Collectors.toMap(
                      file -> FileNameRules.parseFileNodeFromFileName(file.path().toString()),
                      file -> file));
      assertEquals(Set.of(first, second), filesByNode.keySet());
      for (DeleteFile file : files) {
        assertEquals(7, file.partition().get(0, Integer.class));
        assertTrue(file.path().toString().contains("/data/id=7/"));
      }
      assertEquals(
          List.of(Pair.of(FILE_A, 1L), Pair.of(FILE_B, 2L)), readPositions(filesByNode.get(first)));
      assertEquals(List.of(Pair.of(FILE_A, 7L)), readPositions(filesByNode.get(second)));
    }
  }

  @Test
  void testLegacyWriterPreservesRowsAndRecordLimit() throws IOException {
    PartitionSpec spec = PartitionSpec.unpartitioned();
    try (SortedPosDeleteWriter<Record> writer =
        new SortedPosDeleteWriter<>(
            new GenericAppenderFactory(SCHEMA, spec, null, null, SCHEMA),
            outputFileFactory(spec),
            io,
            FileFormat.PARQUET,
            0L,
            0L,
            TestHelpers.Row.of(),
            2L)) {
      writer.delete(FILE_A, 2L, row(20));
      writer.delete(FILE_A, 1L, row(10));
      writer.delete(FILE_A, 3L, row(30));
      List<DeleteFile> files = writer.complete();

      assertEquals(2, files.size());
      Schema deleteSchema = DeleteSchemaUtil.posDeleteSchema(SCHEMA);
      List<Record> firstFile = readDeletes(files.get(0), deleteSchema);
      List<Record> secondFile = readDeletes(files.get(1), deleteSchema);
      assertEquals(2, firstFile.size());
      assertEquals(1, secondFile.size());
      assertEquals(1L, firstFile.get(0).get(1));
      assertEquals(10, ((Record) firstFile.get(0).get(2)).getField("id"));
      assertEquals(2L, firstFile.get(1).get(1));
      assertEquals(20, ((Record) firstFile.get(1).get(2)).getField("id"));
      assertEquals(3L, secondFile.get(0).get(1));
      assertEquals(30, ((Record) secondFile.get(0).get(2)).getField("id"));
    }
  }

  private SortedPosDeleteWriter<Record> newPositionOnlyWriter() {
    PartitionSpec spec = PartitionSpec.unpartitioned();
    return SortedPosDeleteWriter.newPositionOnlyWriter(
        new GenericAppenderFactory(SCHEMA, spec),
        outputFileFactory(spec),
        io,
        FileFormat.PARQUET,
        0L,
        0L,
        TestHelpers.Row.of());
  }

  private CommonOutputFileFactory outputFileFactory(PartitionSpec spec) {
    return new CommonOutputFileFactory(
        temp.toString(),
        spec,
        FileFormat.PARQUET,
        io,
        PlaintextEncryptionManager.instance(),
        0,
        0L,
        1L);
  }

  private void assertNoOutputFiles() throws IOException {
    try (Stream<Path> paths = Files.walk(temp)) {
      assertTrue(paths.noneMatch(Files::isRegularFile));
    }
  }

  private List<Pair<String, Long>> readPositions(DeleteFile file) throws IOException {
    return readDeletes(file, DeleteSchemaUtil.pathPosSchema()).stream()
        .map(record -> Pair.of(record.get(0).toString(), (Long) record.get(1)))
        .collect(Collectors.toList());
  }

  private List<Record> readDeletes(DeleteFile file, Schema schema) throws IOException {
    List<Record> result = new ArrayList<>();
    try (CloseableIterable<Record> records =
        Parquet.read(io.newInputFile(file.path().toString()))
            .project(schema)
            .createReaderFunc(fileSchema -> GenericParquetReaders.buildReader(schema, fileSchema))
            .build()) {
      records.forEach(result::add);
    }
    return result;
  }

  private static Record row(int id) {
    return GenericRecord.create(SCHEMA).copy("id", id);
  }
}
