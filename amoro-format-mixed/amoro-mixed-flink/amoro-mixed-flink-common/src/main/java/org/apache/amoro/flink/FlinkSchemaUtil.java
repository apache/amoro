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

import static org.apache.flink.table.descriptors.DescriptorProperties.DATA_TYPE;
import static org.apache.flink.table.descriptors.DescriptorProperties.EXPR;
import static org.apache.flink.table.descriptors.DescriptorProperties.NAME;
import static org.apache.flink.table.descriptors.DescriptorProperties.WATERMARK_ROWTIME;
import static org.apache.flink.table.descriptors.DescriptorProperties.WATERMARK_STRATEGY_DATA_TYPE;
import static org.apache.flink.table.descriptors.DescriptorProperties.WATERMARK_STRATEGY_EXPR;
import static org.apache.flink.table.descriptors.Schema.SCHEMA_PROCTIME;

import org.apache.amoro.shade.guava32.com.google.common.collect.Maps;
import org.apache.amoro.table.MixedTable;
import org.apache.amoro.table.PrimaryKeySpec;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.flink.table.catalog.Column;
import org.apache.flink.table.catalog.Column.ComputedColumn;
import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.flink.table.catalog.WatermarkSpec;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.table.types.utils.TypeConversions;
import org.apache.iceberg.Schema;
import org.apache.iceberg.types.Types;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** An util that converts flink table schema. */
public class FlinkSchemaUtil {

  private static final Logger LOG = LoggerFactory.getLogger(FlinkSchemaUtil.class);
  public static final String FLINK_PREFIX = "flink";

  public static final String COMPUTED_COLUMNS = "computed-column";

  public static final String WATERMARK = "watermark";
  public static final String PROCTIME_FUNCTION = SCHEMA_PROCTIME + "()";
  public static final Pattern COMPUTE_PATTERN =
      Pattern.compile("flink\\.computed-column\\.(\\d+)\\.name");

  /**
   * Convert iceberg Schema to Flink Schema.
   *
   * @param icebergSchema
   * @param tableProperties
   * @return Flink Schema
   */
  public static org.apache.flink.table.api.Schema toSchema(
      Schema icebergSchema, List<String> primaryKeys, Map<String, String> tableProperties) {
    org.apache.flink.table.api.Schema.Builder builder =
        org.apache.flink.table.api.Schema.newBuilder();
    RowType rowType = org.apache.iceberg.flink.FlinkSchemaUtil.convert(icebergSchema);
    for (RowType.RowField field : rowType.getFields()) {
      builder.column(field.getName(), TypeConversions.fromLogicalToDataType(field.getType()));
      field.getDescription().ifPresent(builder::withComment);
    }
    if (CollectionUtils.isNotEmpty(primaryKeys)) {
      builder.primaryKey(primaryKeys.toArray(new String[0]));
    }
    List<String> fieldNames = new ArrayList<>(rowType.getFieldNames());
    for (int index : getComputeIndex(tableProperties)) {
      String name = tableProperties.get(compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, index, NAME));
      String expr = tableProperties.get(compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, index, EXPR));
      if (!isExprContainField(expr, fieldNames)) {
        throw new IllegalStateException(
            "expression " + expr + " does not match any columns in the table. ");
      }
      builder.columnByExpression(name, expr);
      fieldNames.add(name);
    }
    if (isWatermarkValid(tableProperties)) {
      String rowtime = tableProperties.get(compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_ROWTIME));
      if (!fieldNames.contains(rowtime)) {
        throw new IllegalStateException(
            "Watermark rowtime attribute '"
                + rowtime
                + " does not match any columns in the table. ");
      }
      builder.watermark(
          rowtime,
          tableProperties.get(compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_STRATEGY_EXPR)));
    }
    return builder.build();
  }

  /** Retain watermark information for mixed-format dimension table readers. */
  public static ResolvedSchema getPhysicalSchemaForDimTable(ResolvedSchema tableSchema) {
    ResolvedSchema physical = getPhysicalSchema(tableSchema);
    return new ResolvedSchema(
        physical.getColumns(),
        tableSchema.getWatermarkSpecs(),
        physical.getPrimaryKey().orElse(null));
  }

  /** Remove the virtual rowtime column before accessing the physical mixed-format table. */
  public static ResolvedSchema filterWatermark(ResolvedSchema tableSchema) {
    if (tableSchema.getWatermarkSpecs().isEmpty()) {
      return tableSchema;
    }
    Set<String> rowtimeColumns =
        tableSchema.getWatermarkSpecs().stream()
            .map(WatermarkSpec::getRowtimeAttribute)
            .collect(Collectors.toSet());
    return filter(tableSchema, column -> !rowtimeColumns.contains(column.getName()));
  }

  /** Retain matching columns, including their kinds and comments, and any complete primary key. */
  public static ResolvedSchema filter(ResolvedSchema tableSchema, Predicate<Column> predicate) {
    List<Column> columns =
        tableSchema.getColumns().stream().filter(predicate).collect(Collectors.toList());
    Set<String> names = columns.stream().map(Column::getName).collect(Collectors.toSet());
    return new ResolvedSchema(
        columns,
        Collections.emptyList(),
        tableSchema.getPrimaryKey().filter(pk -> names.containsAll(pk.getColumns())).orElse(null));
  }

  public static RowType toRowType(ResolvedSchema tableSchema) {
    return (RowType) tableSchema.toSourceRowDataType().getLogicalType();
  }

  /**
   * Primary keys are the required fields to guarantee that readers can read keyed table in right
   * order, due to the automatic scaling in/out of nodes. The required fields should be added even
   * though projection push down
   */
  @Deprecated
  public static List<Types.NestedField> addPrimaryKey(
      List<Types.NestedField> projectedColumns, MixedTable table) {
    List<String> primaryKeys =
        table.isUnkeyedTable()
            ? Collections.EMPTY_LIST
            : table.asKeyedTable().primaryKeySpec().fields().stream()
                .map(PrimaryKeySpec.PrimaryKeyField::fieldName)
                .collect(Collectors.toList());

    List<Types.NestedField> columns = new ArrayList<>(projectedColumns);
    Set<String> projectedNames = new HashSet<>();

    projectedColumns.forEach(c -> projectedNames.add(c.name()));

    primaryKeys.forEach(
        pk -> {
          if (!projectedNames.contains(pk)) {
            columns.add(table.schema().findField(pk));
          }
        });

    LOG.info("Projected Columns after addPrimaryKey, columns:{}", columns);
    return columns;
  }

  /**
   * Generate table properties for watermark and computed columns from Flink Schema.
   *
   * @param schema Flink Schema.
   * @return tableProperties.
   */
  public static Map<String, String> generateExtraOptionsFrom(ResolvedSchema schema) {
    Map<String, String> properties = Maps.newHashMap();

    // add properties for computeColumns
    Map<String, String> computeColumnProperties = serializeComputeColumn(schema);
    properties.putAll(computeColumnProperties);

    // add properties for watermark,only support one watermark now
    List<WatermarkSpec> watermarkSpecs = schema.getWatermarkSpecs();
    if (!watermarkSpecs.isEmpty()) {
      if (watermarkSpecs.size() > 1) {
        throw new IllegalStateException("Multiple watermark definition is not supported yet.");
      }
      properties.putAll(serializeWatermarkSpec(watermarkSpecs.get(0)));
    }

    return properties;
  }

  /** Serialize compute columns into properties. */
  private static Map<String, String> serializeComputeColumn(ResolvedSchema schema) {
    Map<String, String> serialized = new HashMap<>();
    List<Column> tableColumns = schema.getColumns();
    // index in compute Column, starting from 1
    int computeIndex = 1;
    for (Column column : tableColumns) {
      if (column instanceof ComputedColumn) {
        serialized.put(
            compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, computeIndex, NAME), column.getName());
        serialized.put(
            compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, computeIndex, DATA_TYPE),
            column.getDataType().getLogicalType().asSerializableString());
        serialized.put(
            compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, computeIndex, EXPR),
            ((ComputedColumn) column).getExpression().asSerializableString());
        computeIndex++;
      }
    }
    return serialized;
  }

  private static boolean isExprContainField(String expr, List<String> fieldNames) {
    if (expr.equalsIgnoreCase(PROCTIME_FUNCTION)) {
      return true;
    }
    for (String fieldName : fieldNames) {
      if (expr.contains("`" + fieldName + "`")) {
        return true;
      }
    }
    return false;
  }

  private static boolean isComputeValid(Map<String, String> tableProperties, int index) {
    // check if properties for computeColumn is valid and complete
    if (StringUtils.isNotBlank(
            tableProperties.get(compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, index, NAME)))
        && StringUtils.isNotBlank(
            tableProperties.get(compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, index, DATA_TYPE)))
        && StringUtils.isNotBlank(
            tableProperties.get(compoundKey(FLINK_PREFIX, COMPUTED_COLUMNS, index, EXPR)))) {
      return true;
    }
    LOG.warn(
        "properties for computeColumn {} is incomplete, It should contain {}, {}, {}. skip to convert it into computeColumn ",
        index,
        NAME,
        DATA_TYPE,
        EXPR);
    return false;
  }

  private static Set<Integer> getComputeIndex(Map<String, String> tableProperties) {
    Set<Integer> computedIndex = new TreeSet<>();
    tableProperties
        .keySet()
        .forEach(
            k -> {
              Matcher matcher = COMPUTE_PATTERN.matcher(k);
              if (matcher.find()) {
                int indexId = NumberUtils.toInt(matcher.group(1));
                if (indexId > 0 && isComputeValid(tableProperties, indexId)) {
                  computedIndex.add(indexId);
                }
              }
            });
    return computedIndex;
  }

  /** Serialize watermarkSpec into properties. */
  private static Map<String, String> serializeWatermarkSpec(WatermarkSpec watermarkSpec) {
    Map<String, String> serializedWatermarkSpec = new HashMap<>();
    serializedWatermarkSpec.put(
        compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_ROWTIME),
        watermarkSpec.getRowtimeAttribute());
    serializedWatermarkSpec.put(
        compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_STRATEGY_EXPR),
        watermarkSpec.getWatermarkExpression().asSerializableString());
    serializedWatermarkSpec.put(
        compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_STRATEGY_DATA_TYPE),
        watermarkSpec
            .getWatermarkExpression()
            .getOutputDataType()
            .getLogicalType()
            .asSerializableString());

    return serializedWatermarkSpec;
  }

  private static boolean isWatermarkValid(Map<String, String> tableProperties) {
    // check if properties for watermark is valid and complete
    if (StringUtils.isNotBlank(
            tableProperties.get(compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_ROWTIME)))
        && StringUtils.isNotBlank(
            tableProperties.get(compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_STRATEGY_EXPR)))
        && StringUtils.isNotBlank(
            tableProperties.get(
                compoundKey(FLINK_PREFIX, WATERMARK, WATERMARK_STRATEGY_DATA_TYPE)))) {
      return true;
    }
    LOG.warn(
        "properties for watermark is incomplete, It should contain {}, {}, {}. skip to convert it into watermark strategy ",
        WATERMARK_ROWTIME,
        WATERMARK_STRATEGY_EXPR,
        WATERMARK_STRATEGY_DATA_TYPE);
    return false;
  }

  private static String compoundKey(Object... components) {
    return Stream.of(components).map(Object::toString).collect(Collectors.joining("."));
  }

  /**
   * get physical tableSchema
   *
   * @param tableSchema Flink Schema
   * @return Flink tableSchema
   */
  public static ResolvedSchema getPhysicalSchema(ResolvedSchema tableSchema) {
    return filter(tableSchema, Column::isPhysical);
  }
}
