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

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

public class TestDateTimeExpressionEvaluator {

  private static final ZoneId LOS_ANGELES = ZoneId.of("America/Los_Angeles");

  private static DateTimeExpressionEvaluator at(String instant) {
    return new DateTimeExpressionEvaluator(Clock.fixed(Instant.parse(instant), LOS_ANGELES));
  }

  private final DateTimeExpressionEvaluator evaluator = at("2026-09-30T03:00:00Z");

  @Test
  public void testCurrentDate() throws Exception {
    Assertions.assertEquals(LocalDate.of(2026, 9, 29), evaluator.evaluate(parse("current_date")));
  }

  @Test
  public void testCurrentTime() throws Exception {
    Assertions.assertEquals(LocalTime.of(20, 0), evaluator.evaluate(parse("current_time")));
  }

  @Test
  public void testCurrentTimestamp() throws Exception {
    Assertions.assertEquals(
        OffsetDateTime.of(2026, 9, 29, 20, 0, 0, 0, ZoneOffset.ofHours(-7)),
        evaluator.evaluate(parse("current_timestamp")));
  }

  @Test
  public void testIntervals() throws Exception {
    assertInterval("interval '1' year", Period.ofYears(1));
    assertInterval("interval '1' month", Period.ofMonths(1));
    assertInterval("interval '1' week", Period.ofWeeks(1));
    assertInterval("interval '1' day", Period.ofDays(1));
    assertInterval("interval '1' hour", Duration.ofHours(1));
    assertInterval("interval '1' minute", Duration.ofMinutes(1));
    assertInterval("interval '1' second", Duration.ofSeconds(1));
  }

  @Test
  public void testDateArithmetic() throws Exception {
    assertDateExpression("current_date + interval '1' day", LocalDate.of(2026, 9, 30));
    assertDateExpression("current_date - interval 1 month", LocalDate.of(2026, 8, 29));
    assertDateExpression("current_date + interval '1' year", LocalDate.of(2027, 9, 29));
  }

  @Test
  public void testTimeArithmetic() throws Exception {
    Assertions.assertEquals(
        LocalTime.of(17, 0), evaluator.evaluate(parse("current_time - interval '3' hour")));
    Assertions.assertEquals(
        LocalTime.of(1, 0), evaluator.evaluate(parse("current_time + interval '5' hour")));
  }

  @Test
  public void testCurrentTimestampWithParentheses() throws Exception {
    Assertions.assertEquals(
        OffsetDateTime.of(2026, 9, 29, 17, 0, 0, 0, ZoneOffset.ofHours(-7)),
        evaluator.evaluate(parse("CURRENT_TIMESTAMP() - INTERVAL 3 HOUR")));
  }

  @Test
  public void testIntervalOverflow() {
    Assertions.assertThrows(
        ArithmeticException.class, () -> evaluator.evaluate(parse("interval '3000000000' day")));
  }

  @Test
  public void testIntervalForms() throws Exception {
    assertInterval("interval '3' hour", Duration.ofHours(3));
    assertInterval("interval 3 hour", Duration.ofHours(3));
    assertInterval("interval '3 hour'", Duration.ofHours(3));
  }

  @Test
  public void testPluralIntervalUnits() throws Exception {
    assertInterval("interval '2' years", Period.ofYears(2));
    assertInterval("interval '2' months", Period.ofMonths(2));
    assertInterval("interval '2' weeks", Period.ofWeeks(2));
    assertInterval("interval 3 days", Period.ofDays(3));
    assertInterval("interval '3 hours'", Duration.ofHours(3));
    assertInterval("interval 3 minutes", Duration.ofMinutes(3));
    assertInterval("interval 3 seconds", Duration.ofSeconds(3));
  }

  @Test
  public void testAtTimeZone() throws Exception {
    DateTimeExpressionEvaluator evaluator = at("2026-09-29T20:00:00Z");
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    Assertions.assertEquals(
        ZonedDateTime.of(2026, 9, 30, 5, 0, 0, 0, seoul),
        evaluator.evaluate(parse("current_timestamp at time zone 'Asia/Seoul'")));
    Assertions.assertEquals(
        ZonedDateTime.of(2026, 9, 29, 5, 0, 0, 0, seoul),
        evaluator.evaluate(
            parse("current_timestamp at time zone 'Asia/Seoul' - interval '1' day")));
    Assertions.assertEquals(
        ZonedDateTime.of(2026, 9, 30, 8, 0, 0, 0, seoul),
        evaluator.evaluate(
            parse("current_timestamp at time zone 'Asia/Seoul' + interval '3' hour")));
    Assertions.assertEquals(
        ZonedDateTime.of(2026, 9, 29, 5, 0, 0, 0, seoul),
        evaluator.evaluate(
            parse("(current_timestamp - interval '1' day) at time zone 'Asia/Seoul'")));
    Assertions.assertEquals(
        ZonedDateTime.of(2026, 9, 29, 20, 0, 0, 0, ZoneId.of("UTC")),
        evaluator.evaluate(parse("current_timestamp at time zone 'UTC'")));

    assertUnsupported("current_date at time zone 'Asia/Seoul'");
    assertUnsupported("current_timestamp at time zone current_date");
  }

  @Test
  public void testAtTimeZoneAcrossDaylightSavingTime() throws Exception {
    String twoHoursAgo =
        "date_format(current_timestamp at time zone 'America/Los_Angeles' - interval '2' hour,"
            + " 'yyyy-MM-dd HH:mm')";
    Assertions.assertEquals(
        "2026-03-08 00:30", at("2026-03-08T10:30:00Z").evaluate(parse(twoHoursAgo)));
    Assertions.assertEquals(
        "2026-11-01 00:30", at("2026-11-01T09:30:00Z").evaluate(parse(twoHoursAgo)));
  }

  @Test
  public void testDateFormat() throws Exception {
    DateTimeExpressionEvaluator evaluator = at("2026-09-30T03:00:00Z");
    Assertions.assertEquals(
        "20260929",
        evaluator.evaluate(
            parse(
                "date_format(current_timestamp at time zone 'Asia/Seoul' - interval '1' day,"
                    + " 'yyyyMMdd')")));
    Assertions.assertEquals(
        "2026-09-30 00",
        evaluator.evaluate(
            parse(
                "DATE_FORMAT(CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '3' HOUR,"
                    + " 'yyyy-MM-dd HH')")));
    Assertions.assertEquals(
        "2026-09-29 20",
        evaluator.evaluate(parse("date_format(current_timestamp, 'yyyy-MM-dd HH')")));
    Assertions.assertEquals(
        "20260929", evaluator.evaluate(parse("date_format(current_date, 'yyyyMMdd')")));
    Assertions.assertEquals(
        "2026-09-29T20",
        evaluator.evaluate(parse("date_format(current_timestamp, 'yyyy-MM-dd''T''HH')")));
  }

  @Test
  public void testUnsupportedFunctions() {
    assertUnsupported("upper('x')");
    assertUnsupported("date_format(current_date)");
    assertUnsupported("date_format(current_date, 'yyyy', 'Asia/Seoul')");
    assertUnsupported("date_format(interval '1' day, 'yyyy')");
    assertUnsupported("date_format('2026-01-01', 'yyyy')");
    assertUnsupported("date_format(current_date, current_date)");
    assertUnsupported("date_format(current_date, '%Y%m%d')");
  }

  @Test
  public void testUnsupportedExpressions() {
    assertUnsupported("now()");
    assertUnsupported("some_column");
    assertUnsupported("current_date - 1");
    assertUnsupported("current_date - interval '3' hour");
    assertUnsupported("current_timestamp - interval '3'");
    assertUnsupported("current_timestamp - interval x hour");
    assertUnsupported("current_timestamp - interval (1 + 2) hour");
    assertUnsupported("current_timestamp + -interval '3' hour");
    assertUnsupported("current_timestamp - interval '1' hour * 3");
    assertUnsupported("cast(current_timestamp as date)");
    assertUnsupported("(cast(current_timestamp as date))");
    assertUnsupported("extract(hour from current_timestamp)");
    assertUnsupported("case when 1 = 1 then current_date else current_timestamp end");
  }

  private static Expression parse(String sql) throws Exception {
    return CCJSqlParserUtil.parseExpression(sql);
  }

  private void assertUnsupported(String sql) {
    Assertions.assertThrows(
        UnsupportedOperationException.class, () -> evaluator.evaluate(parse(sql)));
  }

  private void assertInterval(String sql, Object expected) throws Exception {
    Assertions.assertEquals(expected, evaluator.evaluate(parse(sql)));
  }

  private void assertDateExpression(String sql, Object expected) throws Exception {
    Assertions.assertEquals(expected, evaluator.evaluate(parse(sql)));
  }
}
