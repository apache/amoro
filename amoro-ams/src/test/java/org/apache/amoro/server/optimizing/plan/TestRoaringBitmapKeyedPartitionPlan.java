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

package org.apache.amoro.server.optimizing.plan;

import org.apache.amoro.BasicTableTestHelper;
import org.apache.amoro.TableFormat;
import org.apache.amoro.TableTestHelper;
import org.apache.amoro.catalog.BasicCatalogTestHelper;
import org.apache.amoro.catalog.CatalogTestHelper;
import org.apache.amoro.data.ChangeAction;
import org.apache.amoro.optimizing.RewriteStageTask;
import org.apache.amoro.server.optimizing.OptimizingTestHelpers;
import org.apache.amoro.shade.guava32.com.google.common.collect.Lists;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.data.Record;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Collections;
import java.util.List;

@RunWith(Parameterized.class)
public class TestRoaringBitmapKeyedPartitionPlan extends TestKeyedPartitionPlan {

  public TestRoaringBitmapKeyedPartitionPlan(
      CatalogTestHelper catalogTestHelper, TableTestHelper tableTestHelper) {
    super(catalogTestHelper, tableTestHelper);
  }

  @Parameterized.Parameters(name = "{0}, {1}")
  public static Object[][] parameters() {
    return new Object[][] {
      {new BasicCatalogTestHelper(TableFormat.MIXED_ICEBERG), new BasicTableTestHelper(true, true)},
      {new BasicCatalogTestHelper(TableFormat.MIXED_ICEBERG), new BasicTableTestHelper(true, false)}
    };
  }

  @Before
  @Override
  public void mock() {
    super.mock();
    enableRoaringBitmapInPlanning();
  }

  /**
   * Writes a fragment base file that ends up referencing more delete files than the bitmap-track
   * threshold, so the plan stores its deletes as {@link org.roaringbitmap.RoaringBitmap} indices.
   * The produced task must still carry the rewritten data file and every delete file, proving the
   * indices round-trip back to delete files when the plan is consumed. With fewer delete files this
   * case silently takes the list track and the round-trip path is not exercised.
   */
  @Test
  public void testFragmentWithMassiveEqDeletesTakesBitmapTrack() {
    updateBaseHashBucket(1);
    closeFullOptimizingInterval();
    closeMinorOptimizingInterval();

    List<Record> newRecords =
        OptimizingTestHelpers.generateRecord(tableTestHelper(), 1, 4, "2022-01-01T12:00:00");
    long transactionId = beginTransaction();
    List<DataFile> fragmentFiles =
        OptimizingTestHelpers.appendBase(
            getMixedTable(),
            tableTestHelper().writeBaseStore(getMixedTable(), transactionId, newRecords, false));

    // each transaction writes one small equality-delete file, and all of them apply to the
    // fragment file above, which therefore references 65 delete files at planning time
    int deleteFileCount = 65;
    List<DataFile> eqDeleteFiles = Lists.newArrayList();
    for (int i = 0; i < deleteFileCount; i++) {
      transactionId = beginTransaction();
      List<Record> deletes =
          OptimizingTestHelpers.generateRecord(
              tableTestHelper(), 1000 + i, 1001 + i, "2022-01-01T12:00:00");
      eqDeleteFiles.addAll(
          OptimizingTestHelpers.appendChange(
              getMixedTable(),
              tableTestHelper()
                  .writeChangeStore(
                      getMixedTable(), transactionId, ChangeAction.DELETE, deletes, false)));
    }

    List<RewriteStageTask> taskDescriptors = planWithCurrentFiles();
    Assert.assertEquals(1, taskDescriptors.size());
    assertTask(
        taskDescriptors.get(0),
        fragmentFiles,
        Collections.emptyList(),
        Collections.emptyList(),
        eqDeleteFiles);
  }
}
