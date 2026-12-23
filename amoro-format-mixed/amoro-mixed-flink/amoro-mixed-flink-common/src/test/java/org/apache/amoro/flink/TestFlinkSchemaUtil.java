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

package org.apache.amoro.flink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.api.internal.TableEnvironmentInternal;
import org.apache.flink.table.catalog.Column;
import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.flink.table.catalog.UniqueConstraint;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

public class TestFlinkSchemaUtil {
  private static ResolvedSchema resolve(Schema schema) {
    TableEnvironmentInternal env =
        (TableEnvironmentInternal) TableEnvironment.create(EnvironmentSettings.inStreamingMode());
    return env.getCatalogManager().getSchemaResolver().resolve(schema);
  }

  @Test
  public void testFlinkSchemaToIcebergSchema() {
    ResolvedSchema flinkSchema =
        resolve(
            Schema.newBuilder()
                .column("id", DataTypes.INT().notNull())
                .withComment("record identifier")
                .column("name", DataTypes.STRING())
                .column("ts", DataTypes.TIMESTAMP(6))
                .columnByExpression("compute_id", "`id` + 5")
                .columnByExpression("proc", "PROCTIME()")
                .columnByExpression("ts3", "cast(`ts` as timestamp(3))")
                .watermark("ts3", "`ts3` - INTERVAL '5' SECOND")
                .primaryKeyNamed("pk", "id")
                .build());
    org.apache.iceberg.Schema icebergSchema =
        org.apache.iceberg.flink.FlinkSchemaUtil.convert(
            FlinkSchemaUtil.getPhysicalSchema(flinkSchema));
    Map<String, String> extraOptions = FlinkSchemaUtil.generateExtraOptionsFrom(flinkSchema);
    ResolvedSchema restored =
        resolve(
            FlinkSchemaUtil.toSchema(icebergSchema, Collections.singletonList("id"), extraOptions));
    assertEquals(flinkSchema.getColumns(), restored.getColumns());
    assertEquals(flinkSchema.getWatermarkSpecs(), restored.getWatermarkSpecs());
    assertEquals(
        flinkSchema.getPrimaryKey().get().getColumns(),
        restored.getPrimaryKey().get().getColumns());
    assertEquals(extraOptions, FlinkSchemaUtil.generateExtraOptionsFrom(restored));
    assertEquals("`id` + 5", extraOptions.get("flink.computed-column.1.expr"));
    assertEquals("TIMESTAMP(3)", extraOptions.get("flink.watermark.strategy.data-type"));
  }

  @Test
  public void testPhysicalSchemaRetainsCommentsAndPrimaryKey() {
    ResolvedSchema schema =
        new ResolvedSchema(
            Arrays.asList(
                Column.physical("id", DataTypes.INT().notNull()).withComment("identifier"),
                Column.metadata("offset", DataTypes.BIGINT(), "offset", true)),
            Collections.emptyList(),
            UniqueConstraint.primaryKey("pk", Collections.singletonList("id")));
    ResolvedSchema physical = FlinkSchemaUtil.getPhysicalSchema(schema);
    assertEquals(Collections.singletonList(schema.getColumns().get(0)), physical.getColumns());
    assertEquals(schema.getPrimaryKey(), physical.getPrimaryKey());
    assertFalse(
        FlinkSchemaUtil.filter(schema, c -> !c.getName().equals("id")).getPrimaryKey().isPresent());
  }

  @Test
  public void testDimensionTableWatermarkFiltering() {
    ResolvedSchema schema =
        resolve(
            Schema.newBuilder()
                .column("id", DataTypes.INT().notNull())
                .column("ts", DataTypes.TIMESTAMP(3))
                .columnByExpression("label", "`id` + 1")
                .watermark("ts", "`ts` - INTERVAL '5' SECOND")
                .primaryKey("id")
                .build());
    ResolvedSchema physical = FlinkSchemaUtil.getPhysicalSchema(schema);
    assertTrue(physical.getWatermarkSpecs().isEmpty());
    ResolvedSchema dimension = FlinkSchemaUtil.getPhysicalSchemaForDimTable(schema);
    assertEquals(schema.getWatermarkSpecs(), dimension.getWatermarkSpecs());
    assertEquals(Arrays.asList("id", "ts"), dimension.getColumnNames());
    ResolvedSchema filtered = FlinkSchemaUtil.filterWatermark(dimension);
    assertEquals(Collections.singletonList("id"), filtered.getColumnNames());
    assertTrue(filtered.getWatermarkSpecs().isEmpty());
    assertEquals(schema.getPrimaryKey(), filtered.getPrimaryKey());
  }

  @Test
  public void testProjectionRetainsIcebergIdsAndUuid() {
    org.apache.iceberg.Schema base =
        new org.apache.iceberg.Schema(
            Types.NestedField.required(7, "id", Types.IntegerType.get()),
            Types.NestedField.optional(19, "uuid", Types.UUIDType.get(), "uuid comment"));
    ResolvedSchema projection =
        ResolvedSchema.of(
            Column.physical("uuid", DataTypes.BINARY(16)),
            Column.physical("id", DataTypes.INT().notNull()));
    org.apache.iceberg.Schema projected =
        org.apache.iceberg.flink.ResolvedSchemaConverter.convert(base, projection);
    assertEquals(19, projected.columns().get(0).fieldId());
    assertEquals(Types.UUIDType.get(), projected.columns().get(0).type());
    assertEquals("uuid comment", projected.columns().get(0).doc());
    assertEquals(7, projected.columns().get(1).fieldId());
  }
}
