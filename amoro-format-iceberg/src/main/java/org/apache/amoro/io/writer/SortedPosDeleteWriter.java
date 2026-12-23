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

import org.apache.amoro.data.DataFileType;
import org.apache.amoro.data.DataTreeNode;
import org.apache.amoro.io.AuthenticatedFileIO;
import org.apache.amoro.shade.guava32.com.google.common.collect.Lists;
import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;
import org.apache.amoro.table.BaseTable;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.StructLike;
import org.apache.iceberg.deletes.DeleteGranularity;
import org.apache.iceberg.deletes.PositionDelete;
import org.apache.iceberg.deletes.PositionDeleteWriter;
import org.apache.iceberg.deletes.SortingPositionOnlyDeleteWriter;
import org.apache.iceberg.encryption.EncryptedOutputFile;
import org.apache.iceberg.io.DeleteWriteResult;
import org.apache.iceberg.io.FileAppenderFactory;
import org.apache.iceberg.types.Comparators;
import org.apache.iceberg.util.CharSequenceSet;
import org.apache.iceberg.util.CharSequenceWrapper;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Abstract implementation of positional delete writer for {@link BaseTable}.
 *
 * @param <T> to indicate the record data type.
 */
public class SortedPosDeleteWriter<T> implements Closeable {
  private static final long DEFAULT_RECORDS_NUM_THRESHOLD = Long.MAX_VALUE;

  private final Map<CharSequenceWrapper, List<PosRow<T>>> posDeletes = Maps.newHashMap();
  private final List<DeleteFile> completedFiles = Lists.newArrayList();
  private final CharSequenceSet referencedDataFiles = CharSequenceSet.empty();
  private final CharSequenceWrapper wrapper = CharSequenceWrapper.wrap(null);

  private final FileAppenderFactory<T> appenderFactory;
  private final OutputFileFactory fileFactory;
  private final AuthenticatedFileIO io;
  private final FileFormat format;
  private final TaskWriterKey writerKey;
  private final long recordsNumThreshold;
  private final boolean positionOnly;
  private final PositionDelete<T> positionOnlyDelete;

  private int records = 0;
  private SortingPositionOnlyDeleteWriter<T> positionOnlyWriter;

  public SortedPosDeleteWriter(
      FileAppenderFactory<T> appenderFactory,
      OutputFileFactory fileFactory,
      AuthenticatedFileIO io,
      FileFormat format,
      long mask,
      long index,
      StructLike partitionKey,
      long recordsNumThreshold) {
    this(
        appenderFactory,
        fileFactory,
        io,
        format,
        mask,
        index,
        partitionKey,
        recordsNumThreshold,
        false);
  }

  private SortedPosDeleteWriter(
      FileAppenderFactory<T> appenderFactory,
      OutputFileFactory fileFactory,
      AuthenticatedFileIO io,
      FileFormat format,
      long mask,
      long index,
      StructLike partitionKey,
      long recordsNumThreshold,
      boolean positionOnly) {
    this.appenderFactory = appenderFactory;
    this.fileFactory = fileFactory;
    this.io = io;
    this.format = format;
    this.writerKey =
        new TaskWriterKey(partitionKey, DataTreeNode.of(mask, index), DataFileType.POS_DELETE_FILE);
    this.recordsNumThreshold = recordsNumThreshold;
    this.positionOnly = positionOnly;
    this.positionOnlyDelete = positionOnly ? PositionDelete.create() : null;
  }

  /** Creates a writer that uses bitmaps to buffer positions and writes them on close. */
  public static <T> SortedPosDeleteWriter<T> newPositionOnlyWriter(
      FileAppenderFactory<T> appenderFactory,
      OutputFileFactory fileFactory,
      AuthenticatedFileIO io,
      FileFormat format,
      long mask,
      long index,
      StructLike partitionKey) {
    return new SortedPosDeleteWriter<>(
        appenderFactory,
        fileFactory,
        io,
        format,
        mask,
        index,
        partitionKey,
        DEFAULT_RECORDS_NUM_THRESHOLD,
        true);
  }

  public SortedPosDeleteWriter(
      FileAppenderFactory<T> appenderFactory,
      OutputFileFactory fileFactory,
      AuthenticatedFileIO io,
      FileFormat format,
      long mask,
      long index,
      StructLike partitionKey) {
    this(
        appenderFactory,
        fileFactory,
        io,
        format,
        mask,
        index,
        partitionKey,
        DEFAULT_RECORDS_NUM_THRESHOLD);
  }

  public SortedPosDeleteWriter(
      FileAppenderFactory<T> appenderFactory,
      OutputFileFactory fileFactory,
      AuthenticatedFileIO io,
      FileFormat format,
      StructLike partitionKey) {
    this(
        appenderFactory,
        fileFactory,
        io,
        format,
        0,
        0,
        partitionKey,
        DEFAULT_RECORDS_NUM_THRESHOLD);
  }

  public void delete(CharSequence path, long pos) {
    delete(path, pos, null);
  }

  public void delete(CharSequence path, long pos, T row) {
    if (positionOnly) {
      if (row != null) {
        throw new IllegalArgumentException("Position-only delete writer cannot write row data");
      }
      if (positionOnlyWriter == null) {
        positionOnlyWriter =
            new SortingPositionOnlyDeleteWriter<>(
                () ->
                    appenderFactory.newPosDeleteWriter(
                        fileFactory.newOutputFile(writerKey), format, writerKey.getPartitionKey()),
                DeleteGranularity.PARTITION);
      }
      positionOnlyWriter.write(positionOnlyDelete.set(path.toString(), pos));
      return;
    }

    List<PosRow<T>> posRows = posDeletes.get(wrapper.set(path));
    if (posRows != null) {
      posRows.add(PosRow.of(pos, row));
    } else {
      posDeletes.put(CharSequenceWrapper.wrap(path), Lists.newArrayList(PosRow.of(pos, row)));
    }

    records += 1;

    if (records >= recordsNumThreshold) {
      flushDeletes();
    }
  }

  public List<DeleteFile> complete() throws IOException {
    close();

    return completedFiles;
  }

  public CharSequenceSet referencedDataFiles() {
    return referencedDataFiles;
  }

  public boolean isEmpty() {
    return positionOnlyWriter == null && posDeletes.isEmpty();
  }

  @Override
  public void close() throws IOException {
    io.doAs(
        () -> {
          if (positionOnlyWriter != null) {
            positionOnlyWriter.close();
            DeleteWriteResult result = positionOnlyWriter.result();
            completedFiles.addAll(result.deleteFiles());
            referencedDataFiles.addAll(result.referencedDataFiles());
            positionOnlyWriter = null;
          } else {
            flushDeletes();
          }
          return null;
        });
  }

  private void flushDeletes() {
    if (posDeletes.isEmpty()) {
      return;
    }

    EncryptedOutputFile outputFile = fileFactory.newOutputFile(writerKey);
    PositionDeleteWriter<T> writer =
        io.doAs(
            () ->
                appenderFactory.newPosDeleteWriter(
                    outputFile, format, writerKey.getPartitionKey()));
    try (PositionDeleteWriter<T> closeableWriter = writer) {
      // Sort all the paths.
      List<CharSequence> paths = Lists.newArrayListWithCapacity(posDeletes.keySet().size());
      for (CharSequenceWrapper charSequenceWrapper : posDeletes.keySet()) {
        paths.add(charSequenceWrapper.get());
      }
      paths.sort(Comparators.charSequences());

      // Write all the sorted <path, pos, row> triples.
      PositionDelete<T> positionDelete = PositionDelete.create();
      for (CharSequence path : paths) {
        List<PosRow<T>> positions = posDeletes.get(wrapper.set(path));
        positions.sort(Comparator.comparingLong(PosRow::pos));

        positions.forEach(
            posRow -> closeableWriter.write(positionDelete.set(path, posRow.pos(), posRow.row())));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(
          "Failed to write the sorted path/pos pairs to pos-delete file: "
              + outputFile.encryptingOutputFile().location(),
          e);
    }

    // Clear the buffered pos-deletions.
    posDeletes.clear();
    records = 0;

    // Add the referenced data files.
    referencedDataFiles.addAll(writer.referencedDataFiles());

    // Add the completed delete files.
    completedFiles.add(writer.toDeleteFile());
  }

  private static class PosRow<R> {
    private final long pos;
    private final R row;

    static <R> PosRow<R> of(long pos, R row) {
      return new PosRow<>(pos, row);
    }

    private PosRow(long pos, R row) {
      this.pos = pos;
      this.row = row;
    }

    long pos() {
      return pos;
    }

    R row() {
      return row;
    }
  }
}
