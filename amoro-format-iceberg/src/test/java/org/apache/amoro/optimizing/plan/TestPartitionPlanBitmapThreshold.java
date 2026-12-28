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

package org.apache.amoro.optimizing.plan;

import org.apache.amoro.ServerTableIdentifier;
import org.apache.amoro.TableFormat;
import org.apache.amoro.config.OptimizingConfig;
import org.apache.iceberg.ContentFile;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.util.Pair;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests that entries keep the explicit delete-file list until they reference enough delete files to
 * make the {@link org.roaringbitmap.RoaringBitmap} representation worthwhile, that both tracks are
 * merged when the plan is consumed, and that shared delete files share a single index.
 */
public class TestPartitionPlanBitmapThreshold {

  private static final int THRESHOLD = 64;

  private static TestablePartitionPlan newPlan(boolean bitmapEnabled) {
    return new TestablePartitionPlan(
        new OptimizingConfig().setEnabled(true).setUseRoaringBitmapInPlanning(bitmapEnabled));
  }

  private static DataFile mockDataFile() {
    return Mockito.mock(DataFile.class);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static ContentFile<?> mockDeleteFile() {
    return Mockito.mock(ContentFile.class);
  }

  private static List<ContentFile<?>> deletes(int count) {
    List<ContentFile<?>> deletes = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      deletes.add(mockDeleteFile());
    }
    return deletes;
  }

  @Test
  public void fewDeletesKeepListWhenBitmapEnabled() {
    TestablePartitionPlan plan = newPlan(true);
    DataFile fileA = mockDataFile();
    List<ContentFile<?>> deletesA = deletes(2);
    plan.putRewriteDataFile(fileA, deletesA);
    plan.putUndersizedSegmentFile(mockDataFile(), deletes(3));

    Assert.assertTrue(plan.rewriteDataFiles.containsKey(fileA));
    Assert.assertEquals(1, plan.rewriteDataFiles.size());
    Assert.assertEquals(1, plan.undersizedSegmentFiles.size());
    Assert.assertTrue(plan.rewriteDataFilesBitmap.isEmpty());
    Assert.assertTrue(plan.undersizedSegmentFilesBitmap.isEmpty());
    Assert.assertTrue(plan.deleteFileIndex.isEmpty());

    Set<DataFile> seen = collectKeys(plan);
    Assert.assertEquals(Collections.singleton(fileA), seen);
  }

  @Test
  public void thresholdBoundaryRoutesStorage() {
    TestablePartitionPlan plan = newPlan(true);
    List<ContentFile<?>> below = deletes(THRESHOLD - 1);
    List<ContentFile<?>> atThreshold = deletes(THRESHOLD);
    DataFile fileBelow = mockDataFile();
    DataFile fileAt = mockDataFile();
    plan.putRewriteDataFile(fileBelow, below);
    plan.putRewriteDataFile(fileAt, atThreshold);

    Assert.assertTrue(plan.rewriteDataFiles.containsKey(fileBelow));
    Assert.assertTrue(plan.rewriteDataFilesBitmap.containsKey(fileAt));
    // only the delete files of the bitmap-track entry are indexed; the list-track entry keeps
    // its references as-is and never touches the index map
    Assert.assertEquals(THRESHOLD, plan.deleteFileIndex.size());
  }

  @Test
  public void manyDeletesUseBitmapAndRoundTrip() {
    TestablePartitionPlan plan = newPlan(true);
    List<ContentFile<?>> deletes = deletes(THRESHOLD + 1);
    DataFile file = mockDataFile();
    plan.putRewriteDataFile(file, deletes);
    plan.putRewritePosDataFile(mockDataFile(), deletes(THRESHOLD + 2));

    Assert.assertTrue(plan.rewriteDataFiles.isEmpty());
    Assert.assertTrue(plan.rewriteDataFilesBitmap.containsKey(file));
    Assert.assertEquals(1, plan.rewritePosDataFilesBitmap.size());
    Assert.assertEquals(THRESHOLD + 1, plan.rewriteDataFilesBitmap.get(file).getCardinality());

    Map<DataFile, List<ContentFile<?>>> restored = collectEntries(plan);
    Assert.assertEquals(1, restored.size());
    Assert.assertEquals(new HashSet<>(deletes), new HashSet<>(restored.get(file)));
  }

  @Test
  public void mixedTracksAreIteratedTogether() {
    TestablePartitionPlan plan = newPlan(true);
    DataFile small = mockDataFile();
    DataFile large = mockDataFile();
    List<ContentFile<?>> smallDeletes = deletes(2);
    List<ContentFile<?>> largeDeletes = deletes(THRESHOLD);
    plan.putRewriteDataFile(small, smallDeletes);
    plan.putRewriteDataFile(large, largeDeletes);

    Map<DataFile, List<ContentFile<?>>> entries = collectEntries(plan);
    Assert.assertEquals(2, entries.size());
    Assert.assertEquals(smallDeletes, entries.get(small));
    Assert.assertEquals(new HashSet<>(largeDeletes), new HashSet<>(entries.get(large)));
    Assert.assertEquals(THRESHOLD, plan.deleteFileIndex.size());
  }

  @Test
  public void removeIfSpansBothTracks() {
    TestablePartitionPlan plan = newPlan(true);
    DataFile small = mockDataFile();
    DataFile large = mockDataFile();
    List<ContentFile<?>> smallDeletes = deletes(1);
    List<ContentFile<?>> largeDeletes = deletes(THRESHOLD);
    plan.putRewriteDataFile(small, smallDeletes);
    plan.putRewriteDataFile(large, largeDeletes);

    plan.removeRewriteDataFilesIf(f -> f != small);

    Assert.assertTrue(plan.rewriteDataFilesBitmap.isEmpty());
    Assert.assertTrue(plan.rewriteDataFiles.containsKey(small));
    Assert.assertEquals(Collections.singleton(small), collectKeys(plan));
  }

  @Test
  public void sharedDeleteFilesShareASingleIndex() {
    TestablePartitionPlan plan = newPlan(true);
    List<ContentFile<?>> shared = deletes(THRESHOLD);
    List<ContentFile<?>> extra = deletes(35);
    List<ContentFile<?>> second = new ArrayList<>(shared);
    second.addAll(extra);
    plan.putRewriteDataFile(mockDataFile(), shared);
    plan.putRewriteDataFile(mockDataFile(), second);

    Assert.assertEquals(THRESHOLD + 35, plan.deleteFileIndex.size());
  }

  @Test
  public void disabledBitmapAlwaysKeepsList() {
    TestablePartitionPlan plan = newPlan(false);
    List<ContentFile<?>> deletes = deletes(THRESHOLD + 1);
    DataFile file = mockDataFile();
    plan.putRewriteDataFile(file, deletes);

    Assert.assertTrue(plan.rewriteDataFiles.containsKey(file));
    Assert.assertTrue(plan.rewriteDataFilesBitmap.isEmpty());
    Assert.assertTrue(plan.deleteFileIndex.isEmpty());
    Assert.assertEquals(deletes, collectEntries(plan).get(file));
  }

  private static Map<DataFile, List<ContentFile<?>>> collectEntries(TestablePartitionPlan plan) {
    Map<DataFile, List<ContentFile<?>>> entries = new HashMap<>();
    plan.forEachRewriteDataFile(entries::put);
    return entries;
  }

  private static Set<DataFile> collectKeys(TestablePartitionPlan plan) {
    return collectEntries(plan).keySet();
  }

  private static class TestablePartitionPlan extends AbstractPartitionPlan {
    TestablePartitionPlan(OptimizingConfig config) {
      super(
          ServerTableIdentifier.of(1L, "catalog", "database", "table", TableFormat.ICEBERG),
          null,
          config,
          Pair.of(0, null),
          0L,
          0L,
          0L,
          0L);
    }

    @Override
    protected TaskSplitter buildTaskSplitter() {
      return null;
    }

    @Override
    protected Map<String, String> buildTaskProperties() {
      return Collections.emptyMap();
    }
  }
}
