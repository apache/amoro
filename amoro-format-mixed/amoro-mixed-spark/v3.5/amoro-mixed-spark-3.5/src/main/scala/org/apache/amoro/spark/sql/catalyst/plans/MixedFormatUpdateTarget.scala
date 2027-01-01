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

package org.apache.amoro.spark.sql.catalyst.plans

import org.apache.spark.sql.catalyst.expressions.Attribute
import org.apache.spark.sql.catalyst.plans.logical.{LogicalPlan, UnaryNode}

/**
 * Marks the target of an UPDATE on a [[org.apache.amoro.spark.table.MixedSparkTable]] while the
 * plan is being resolved.
 *
 * The row lineage rule in the Iceberg extensions for Spark 3.5 throws a MatchError for an
 * UpdateTable whose target is a DataSourceV2Relation of a non-Iceberg table
 * (apache/iceberg#18449). The parser adds this node to keep the relation out of sight of that rule,
 * and RemoveMixedFormatUpdateTarget removes it after resolution.
 */
case class MixedFormatUpdateTarget(child: LogicalPlan) extends UnaryNode {

  override def output: Seq[Attribute] = child.output

  override protected def withNewChildInternal(newChild: LogicalPlan): MixedFormatUpdateTarget =
    copy(child = newChild)
}
