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

package org.apache.amoro.utils;

import static org.apache.amoro.utils.ExpressionUtil.convertSqlFilterToIcebergExpression;

import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;
import org.junit.Assert;
import org.junit.Test;

import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.List;

public class TestExpressionUtil {

  private static final ZoneId LOS_ANGELES = ZoneId.of("America/Los_Angeles");

  private static DateTimeExpressionEvaluator at(String instant) {
    return new DateTimeExpressionEvaluator(Clock.fixed(Instant.parse(instant), LOS_ANGELES));
  }

  @Test
  public void testConvertSqlToIcebergExpression() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "column_a", Types.IntegerType.get()));
    assertEqualExpressions(
        Expressions.isNull("column_a"),
        convertSqlFilterToIcebergExpression("column_a IS NULL", fields));
    assertEqualExpressions(
        Expressions.notNull("column_a"),
        convertSqlFilterToIcebergExpression("column_a IS NOT NULL", fields));

    assertEqualExpressions(
        Expressions.alwaysTrue(), convertSqlFilterToIcebergExpression("", fields));

    testConvertSqlToIcebergExpressionByType("1", "'1'", Types.StringType.get());
    testConvertSqlToIcebergExpressionByType(1, "1", Types.IntegerType.get());
    testConvertSqlToIcebergExpressionByType(1L, "1", Types.LongType.get());
    testConvertSqlToIcebergExpressionByType(1.15f, "1.15", Types.FloatType.get());
    testConvertSqlToIcebergExpressionByType(1.15, "1.15", Types.DoubleType.get());
    testConvertSqlToIcebergExpressionByType(true, "true", Types.BooleanType.get());
    testConvertSqlToIcebergExpressionByType(false, "false", Types.BooleanType.get());

    long epochDay = Date.valueOf("2022-01-01").toLocalDate().toEpochDay();
    testConvertSqlToIcebergExpressionByType(epochDay, "DATE '2022-01-01'", Types.DateType.get());
    testConvertSqlToIcebergExpressionByType(epochDay, "'2022-01-01'", Types.DateType.get());

    long microOfDay = Time.valueOf("12:12:12").toLocalTime().getLong(ChronoField.MICRO_OF_DAY);
    testConvertSqlToIcebergExpressionByType(microOfDay, "TIME '12:12:12'", Types.TimeType.get());
    testConvertSqlToIcebergExpressionByType(microOfDay, "'12:12:12'", Types.TimeType.get());

    long epochMicroSecond =
        Timestamp.valueOf("2022-01-01 12:12:12")
                .toLocalDateTime()
                .toEpochSecond(ZoneOffset.ofHours(0))
            * 1_000_000L;
    testConvertSqlToIcebergExpressionByType(
        epochMicroSecond, "TIMESTAMP '2022-01-01T12:12:12'", Types.TimestampType.withoutZone());
    testConvertSqlToIcebergExpressionByType(
        epochMicroSecond, "'2022-01-01T12:12:12'", Types.TimestampType.withoutZone());
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithBetween() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "column_a", Types.IntegerType.get()));

    assertEqualExpressions(
        Expressions.and(
            Expressions.greaterThanOrEqual("column_a", 1),
            Expressions.lessThanOrEqual("column_a", 10)),
        convertSqlFilterToIcebergExpression("column_a BETWEEN 1 AND 10", fields));
    assertEqualExpressions(
        Expressions.not(
            Expressions.and(
                Expressions.greaterThanOrEqual("column_a", 1),
                Expressions.lessThanOrEqual("column_a", 10))),
        convertSqlFilterToIcebergExpression("column_a NOT BETWEEN 1 AND 10", fields));
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithLiteralOnLeftComparison() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "column_a", Types.IntegerType.get()));

    assertEqualExpressions(
        Expressions.lessThan("column_a", 1),
        convertSqlFilterToIcebergExpression("1 > column_a", fields));
    assertEqualExpressions(
        Expressions.lessThanOrEqual("column_a", 1),
        convertSqlFilterToIcebergExpression("1 >= column_a", fields));
    assertEqualExpressions(
        Expressions.greaterThan("column_a", 1),
        convertSqlFilterToIcebergExpression("1 < column_a", fields));
    assertEqualExpressions(
        Expressions.greaterThanOrEqual("column_a", 1),
        convertSqlFilterToIcebergExpression("1 <= column_a", fields));
    assertEqualExpressions(
        Expressions.equal("column_a", 1),
        convertSqlFilterToIcebergExpression("1 = column_a", fields));
    assertEqualExpressions(
        Expressions.notEqual("column_a", 1),
        convertSqlFilterToIcebergExpression("1 != column_a", fields));
  }

  public <T> void testConvertSqlToIcebergExpressionByType(T exprValue, String sqlValue, Type type) {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "column_a", type));
    fields.add(Types.NestedField.optional(2, "column_b", type));

    assertEqualExpressions(
        Expressions.equal("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a = " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.notEqual("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a != " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.greaterThan("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a > " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.greaterThanOrEqual("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a >= " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.lessThan("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a < " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.lessThanOrEqual("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a <= " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.in("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a IN (" + sqlValue + ")", fields));
    assertEqualExpressions(
        Expressions.notIn("column_a", exprValue),
        convertSqlFilterToIcebergExpression("column_a NOT IN (" + sqlValue + ")", fields));
    assertEqualExpressions(
        Expressions.not(Expressions.equal("column_a", exprValue)),
        convertSqlFilterToIcebergExpression("NOT column_a = " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.and(
            Expressions.equal("column_a", exprValue), Expressions.equal("column_b", exprValue)),
        convertSqlFilterToIcebergExpression(
            "column_a = " + sqlValue + " AND column_b = " + sqlValue, fields));
    assertEqualExpressions(
        Expressions.or(
            Expressions.equal("column_a", exprValue), Expressions.equal("column_b", exprValue)),
        convertSqlFilterToIcebergExpression(
            "column_a = " + sqlValue + " OR column_b = " + sqlValue, fields));
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithParentheses() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "column_a", Types.IntegerType.get()));
    fields.add(Types.NestedField.optional(2, "column_b", Types.IntegerType.get()));
    assertEqualExpressions(
        Expressions.or(
            Expressions.lessThan("column_a", 1),
            Expressions.and(Expressions.equal("column_a", 1), Expressions.lessThan("column_b", 2))),
        convertSqlFilterToIcebergExpression(
            "column_a < 1 OR (column_a = 1 AND column_b < 2)", fields));
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithTimeFunctions() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "d", Types.DateType.get()));
    fields.add(Types.NestedField.optional(2, "t", Types.TimeType.get()));
    fields.add(Types.NestedField.optional(3, "ts", Types.TimestampType.withoutZone()));
    fields.add(Types.NestedField.optional(4, "tstz", Types.TimestampType.withZone()));
    Instant now = Instant.parse("2026-09-30T03:00:00Z");
    DateTimeExpressionEvaluator evaluator =
        new DateTimeExpressionEvaluator(Clock.fixed(now, LOS_ANGELES));
    long yesterday = LocalDate.of(2026, 9, 28).toEpochDay();
    long threeHoursAgo = now.minus(Duration.ofHours(3)).getEpochSecond() * 1_000_000L;

    assertEqualExpressions(
        Expressions.lessThan("d", yesterday),
        convertSqlFilterToIcebergExpression(
            "d < CURRENT_DATE - INTERVAL '1' DAY", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThanOrEqual("d", yesterday),
        convertSqlFilterToIcebergExpression(
            "d <= CURRENT_TIMESTAMP - INTERVAL '1' DAY", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("t", LocalTime.of(17, 0).getLong(ChronoField.MICRO_OF_DAY)),
        convertSqlFilterToIcebergExpression(
            "t < CURRENT_TIME - INTERVAL '3' HOUR", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("t", LocalTime.of(1, 0).getLong(ChronoField.MICRO_OF_DAY)),
        convertSqlFilterToIcebergExpression(
            "t < CURRENT_TIME + INTERVAL '5' HOUR", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("tstz", threeHoursAgo),
        convertSqlFilterToIcebergExpression(
            "tstz < CURRENT_TIMESTAMP - INTERVAL '3' HOUR", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("ts", threeHoursAgo),
        convertSqlFilterToIcebergExpression(
            "ts < CURRENT_TIMESTAMP - INTERVAL '3' HOUR", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("ts", threeHoursAgo),
        convertSqlFilterToIcebergExpression(
            "CURRENT_TIMESTAMP - INTERVAL '3' HOUR > ts", fields, evaluator));
    assertEqualExpressions(
        Expressions.and(
            Expressions.greaterThanOrEqual("d", LocalDate.of(2026, 9, 22).toEpochDay()),
            Expressions.lessThanOrEqual("d", LocalDate.of(2026, 9, 29).toEpochDay())),
        convertSqlFilterToIcebergExpression(
            "d BETWEEN CURRENT_DATE - INTERVAL '7' DAY AND CURRENT_DATE", fields, evaluator));
    assertEqualExpressions(
        Expressions.not(Expressions.greaterThan("ts", threeHoursAgo)),
        convertSqlFilterToIcebergExpression(
            "NOT (ts > CURRENT_TIMESTAMP - INTERVAL '3' HOUR)", fields, evaluator));

    assertRejected(
        "ts < NOW()", fields, UnsupportedOperationException.class, "Unsupported function");
    assertRejected(
        "ts < CURRENT_DATE - 1",
        fields,
        UnsupportedOperationException.class,
        "Unsupported expression");
    assertRejected(
        "ts < CURRENT_TIMESTAMP + -INTERVAL '3' HOUR",
        fields,
        UnsupportedOperationException.class,
        "Unsupported expression");
    assertRejected(
        "ts < CURRENT_DATE",
        fields,
        IllegalArgumentException.class,
        "can not be converted to column type");
  }

  @Test
  public void testTimeFunctionsShareOneCurrentTime() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "ts", Types.TimestampType.withZone()));
    Instant now = Instant.parse("2026-09-30T03:00:00Z");
    DateTimeExpressionEvaluator evaluator =
        new DateTimeExpressionEvaluator(Clock.fixed(now, LOS_ANGELES));
    long nowMicros = now.getEpochSecond() * 1_000_000L;

    assertEqualExpressions(
        Expressions.and(
            Expressions.greaterThan("ts", nowMicros - 3_600_000_000L),
            Expressions.lessThan("ts", nowMicros)),
        convertSqlFilterToIcebergExpression(
            "ts > CURRENT_TIMESTAMP - INTERVAL '1' HOUR AND ts < CURRENT_TIMESTAMP",
            fields,
            evaluator));
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithDateFormat() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "dt", Types.StringType.get()));
    fields.add(Types.NestedField.optional(2, "hr", Types.StringType.get()));
    DateTimeExpressionEvaluator evaluator = at("2026-09-30T03:00:00Z");
    String seoul = "CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Seoul'";

    assertEqualExpressions(
        Expressions.lessThan("dt", "20260929"),
        convertSqlFilterToIcebergExpression(
            "dt < DATE_FORMAT(" + seoul + " - INTERVAL '1' DAY, 'yyyyMMdd')", fields, evaluator));

    assertEqualExpressions(
        Expressions.or(
            Expressions.lessThan("dt", "2026-09-30"),
            Expressions.and(
                Expressions.equal("dt", "2026-09-30"), Expressions.lessThan("hr", "10"))),
        convertSqlFilterToIcebergExpression(
            "dt < DATE_FORMAT("
                + seoul
                + " - INTERVAL '2' HOUR, 'yyyy-MM-dd')"
                + " OR (dt = DATE_FORMAT("
                + seoul
                + " - INTERVAL '2' HOUR, 'yyyy-MM-dd')"
                + " AND hr < DATE_FORMAT("
                + seoul
                + " - INTERVAL '2' HOUR, 'HH'))",
            fields,
            evaluator));

    assertEqualExpressions(
        Expressions.in("dt", "20260929", "20260928"),
        convertSqlFilterToIcebergExpression(
            "dt IN (DATE_FORMAT("
                + seoul
                + " - INTERVAL '1' DAY, 'yyyyMMdd'),"
                + " DATE_FORMAT("
                + seoul
                + " - INTERVAL '2' DAY, 'yyyyMMdd'))",
            fields,
            evaluator));
    Assert.assertThrows(
        IllegalArgumentException.class,
        () -> convertSqlFilterToIcebergExpression("dt < CURRENT_DATE", fields, evaluator));
  }

  @Test
  public void testConvertSqlToIcebergExpressionWithAtTimeZone() {
    List<Types.NestedField> fields = new ArrayList<>();
    fields.add(Types.NestedField.optional(1, "ts", Types.TimestampType.withoutZone()));
    fields.add(Types.NestedField.optional(2, "tstz", Types.TimestampType.withZone()));
    fields.add(Types.NestedField.optional(3, "t", Types.TimeType.get()));
    fields.add(Types.NestedField.optional(4, "d", Types.DateType.get()));
    DateTimeExpressionEvaluator evaluator = at("2026-09-30T03:00:00Z");
    String seoul = "CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Seoul'";

    assertEqualExpressions(
        Expressions.lessThan(
            "ts", LocalDateTime.of(2026, 9, 30, 9, 0).toEpochSecond(ZoneOffset.UTC) * 1_000_000L),
        convertSqlFilterToIcebergExpression(
            "ts < " + seoul + " - INTERVAL '3' HOUR", fields, evaluator));
    assertEqualExpressions(
        Expressions.lessThan("t", LocalTime.of(12, 0).getLong(ChronoField.MICRO_OF_DAY)),
        convertSqlFilterToIcebergExpression("t < " + seoul, fields, evaluator));
    assertRejected("tstz < " + seoul, fields, IllegalArgumentException.class, "wall-clock time");

    DateTimeExpressionEvaluator utcEvening = at("2026-09-29T20:00:00Z");
    assertEqualExpressions(
        Expressions.lessThan("d", LocalDate.of(2026, 9, 30).toEpochDay()),
        convertSqlFilterToIcebergExpression("d < " + seoul, fields, utcEvening));
    assertEqualExpressions(
        Expressions.lessThan("d", LocalDate.of(2026, 9, 29).toEpochDay()),
        convertSqlFilterToIcebergExpression(
            "d < CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", fields, utcEvening));
  }

  private void assertRejected(
      String sqlFilter,
      List<Types.NestedField> fields,
      Class<? extends Throwable> rootCause,
      String message) {
    IllegalArgumentException e =
        Assert.assertThrows(
            IllegalArgumentException.class,
            () -> convertSqlFilterToIcebergExpression(sqlFilter, fields));
    Throwable cause = e;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    Assert.assertTrue(cause.toString(), rootCause.isInstance(cause));
    Assert.assertTrue(cause.getMessage(), cause.getMessage().contains(message));
  }

  private void assertEqualExpressions(Expression exp1, Expression exp2) {
    Assert.assertEquals(exp1.toString(), exp2.toString());
  }
}
