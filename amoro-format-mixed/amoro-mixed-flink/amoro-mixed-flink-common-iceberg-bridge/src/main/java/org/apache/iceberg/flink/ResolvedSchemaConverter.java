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

package org.apache.iceberg.flink;

import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.iceberg.Schema;
import org.apache.iceberg.types.TypeUtil;

import java.util.Set;
import java.util.stream.Collectors;

/** Schema conversion retaining Iceberg field IDs, documentation and types such as UUID. */
public final class ResolvedSchemaConverter {
  private ResolvedSchemaConverter() {}

  /** Equivalent to Iceberg's base-schema conversion, using the resolved Flink schema API. */
  public static Schema convert(Schema baseSchema, ResolvedSchema flinkSchema) {
    Schema converted = FlinkSchemaUtil.convert(flinkSchema);
    Schema reassigned = TypeUtil.reassignIds(new Schema(converted.asStruct().fields()), baseSchema);
    Schema fixed = FlinkFixupTypes.fixup(TypeUtil.reassignDoc(reassigned, baseSchema), baseSchema);
    if (!flinkSchema.getPrimaryKey().isPresent()) {
      return fixed;
    }
    Set<Integer> identifiers =
        flinkSchema.getPrimaryKey().get().getColumns().stream()
            .map(name -> fixed.findField(name).fieldId())
            .collect(Collectors.toSet());
    return new Schema(fixed.schemaId(), fixed.asStruct().fields(), identifiers);
  }
}
