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

package org.apache.amoro.op;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.amoro.table.MixedTable;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DeleteFile;
import org.apache.iceberg.OverwriteFiles;
import org.apache.iceberg.Table;
import org.apache.iceberg.Transaction;
import org.apache.iceberg.util.DataFileSet;
import org.apache.iceberg.util.DeleteFileSet;
import org.junit.jupiter.api.Test;

import java.util.List;

class TestMixedOverwriteFiles {

  @Test
  void testDeleteFilesDelegatesDataAndDeleteFiles() {
    MixedTable mixedTable = mock(MixedTable.class);
    Table tableStore = mock(Table.class);
    Transaction transaction = mock(Transaction.class);
    OverwriteFiles delegate = mock(OverwriteFiles.class);
    when(transaction.newOverwrite()).thenReturn(delegate);

    DataFile dataFile = mock(DataFile.class);
    when(dataFile.location()).thenReturn("data.parquet");
    DeleteFile deleteFile = mock(DeleteFile.class);
    when(deleteFile.location()).thenReturn("deletes.parquet");
    DataFileSet dataFiles = DataFileSet.of(List.of(dataFile));
    DeleteFileSet deleteFiles = DeleteFileSet.of(List.of(deleteFile));

    MixedOverwriteFiles overwrite =
        MixedOverwriteFiles.buildFor(mixedTable)
            .onTableStore(tableStore)
            .inTransaction(transaction)
            .build();

    assertSame(overwrite, overwrite.deleteFiles(dataFiles, deleteFiles));
    verify(delegate).deleteFiles(dataFiles, deleteFiles);
    verify(dataFile).upperBounds();
    verify(deleteFile).upperBounds();
  }
}
