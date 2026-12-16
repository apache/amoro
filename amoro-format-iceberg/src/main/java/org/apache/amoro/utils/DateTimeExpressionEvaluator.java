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

import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.TimezoneExpression;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.List;
import java.util.Locale;

class DateTimeExpressionEvaluator {

  private final Instant now;
  private final ZoneId zone;

  public DateTimeExpressionEvaluator() {
    this(Clock.systemDefaultZone());
  }

  public DateTimeExpressionEvaluator(Clock clock) {
    this.now = clock.instant();
    this.zone = clock.getZone();
  }

  public Object evaluate(Expression expr) {
    if (expr instanceof StringValue) {
      StringValue value = (StringValue) expr;
      return value.getValue();
    } else if (expr instanceof DateTimeLiteralExpression) {
      DateTimeLiteralExpression literal = (DateTimeLiteralExpression) expr;
      return literal.getValue().replaceAll("^'(.*)'$", "$1");
    } else if (expr instanceof Parenthesis) {
      Parenthesis parenthesis = (Parenthesis) expr;
      return evaluate(parenthesis.getExpression());
    } else if (expr instanceof TimeKeyExpression) {
      return currentTime((TimeKeyExpression) expr);
    } else if (expr instanceof IntervalExpression) {
      return interval((IntervalExpression) expr);
    } else if (expr instanceof Addition) {
      Addition addition = (Addition) expr;
      return add(evaluate(addition.getLeftExpression()), evaluate(addition.getRightExpression()));
    } else if (expr instanceof Subtraction) {
      Subtraction subtraction = (Subtraction) expr;
      return subtract(
          evaluate(subtraction.getLeftExpression()), evaluate(subtraction.getRightExpression()));
    } else if (expr instanceof TimezoneExpression) {
      return atTimeZone((TimezoneExpression) expr);
    } else if (expr instanceof Function) {
      return function((Function) expr);
    }
    throw new UnsupportedOperationException("Unsupported expression: " + expr);
  }

  private Object currentTime(TimeKeyExpression expr) {
    String function = expr.getStringValue().toUpperCase(Locale.ROOT);
    if (function.endsWith("()")) {
      function = function.substring(0, function.length() - 2);
    }
    switch (function) {
      case "CURRENT_DATE":
        return now.atZone(zone).toLocalDate();
      case "CURRENT_TIME":
        return now.atZone(zone).toLocalTime();
      case "CURRENT_TIMESTAMP":
        return now.atZone(zone).toOffsetDateTime();
      default:
        throw new UnsupportedOperationException("Unsupported function: " + expr.getStringValue());
    }
  }

  private static Object interval(IntervalExpression expr) {
    if (expr.getParameter() == null) {
      throw new UnsupportedOperationException("Unsupported interval: " + expr);
    }
    String parameter = expr.getParameter().replace("'", "").trim();
    String unit = expr.getIntervalType();
    if (unit == null) {
      // INTERVAL '3 HOUR' form: the unit is part of the quoted parameter
      String[] parts = parameter.split("\\s+");
      if (parts.length != 2) {
        throw new UnsupportedOperationException("Unsupported interval: " + expr);
      }
      parameter = parts[0];
      unit = parts[1];
    }
    long value = Long.parseLong(parameter);

    switch (unit.toUpperCase(Locale.ROOT)) {
      case "YEAR":
      case "YEARS":
        return Period.ofYears(Math.toIntExact(value));
      case "MONTH":
      case "MONTHS":
        return Period.ofMonths(Math.toIntExact(value));
      case "WEEK":
      case "WEEKS":
        return Period.ofWeeks(Math.toIntExact(value));
      case "DAY":
      case "DAYS":
        return Period.ofDays(Math.toIntExact(value));
      case "HOUR":
      case "HOURS":
        return Duration.ofHours(value);
      case "MINUTE":
      case "MINUTES":
        return Duration.ofMinutes(value);
      case "SECOND":
      case "SECONDS":
        return Duration.ofSeconds(value);
      default:
        throw new UnsupportedOperationException("Unsupported interval type: " + unit);
    }
  }

  private static Object add(Object left, Object right) {
    if (left instanceof LocalDate && right instanceof Period) {
      return ((LocalDate) left).plus((Period) right);
    } else if (right instanceof LocalDate && left instanceof Period) {
      return ((LocalDate) right).plus((Period) left);
    } else if (left instanceof LocalTime && right instanceof Duration) {
      return ((LocalTime) left).plus((Duration) right);
    } else if (right instanceof LocalTime && left instanceof Duration) {
      return ((LocalTime) right).plus((Duration) left);
    } else if (left instanceof ZonedDateTime && right instanceof Period) {
      return ((ZonedDateTime) left).plus((Period) right);
    } else if (right instanceof ZonedDateTime && left instanceof Period) {
      return ((ZonedDateTime) right).plus((Period) left);
    } else if (left instanceof ZonedDateTime && right instanceof Duration) {
      return ((ZonedDateTime) left).plus((Duration) right);
    } else if (right instanceof ZonedDateTime && left instanceof Duration) {
      return ((ZonedDateTime) right).plus((Duration) left);
    } else if (left instanceof OffsetDateTime && right instanceof Period) {
      return ((OffsetDateTime) left).plus((Period) right);
    } else if (right instanceof OffsetDateTime && left instanceof Period) {
      return ((OffsetDateTime) right).plus((Period) left);
    } else if (left instanceof OffsetDateTime && right instanceof Duration) {
      return ((OffsetDateTime) left).plus((Duration) right);
    } else if (right instanceof OffsetDateTime && left instanceof Duration) {
      return ((OffsetDateTime) right).plus((Duration) left);
    }
    throw new UnsupportedOperationException(
        "Unsupported addition: " + left.getClass() + " and " + right.getClass());
  }

  private static Object subtract(Object left, Object right) {
    if (left instanceof LocalDate && right instanceof Period) {
      return ((LocalDate) left).minus((Period) right);
    } else if (left instanceof LocalTime && right instanceof Duration) {
      return ((LocalTime) left).minus((Duration) right);
    } else if (left instanceof ZonedDateTime && right instanceof Period) {
      return ((ZonedDateTime) left).minus((Period) right);
    } else if (left instanceof ZonedDateTime && right instanceof Duration) {
      return ((ZonedDateTime) left).minus((Duration) right);
    } else if (left instanceof OffsetDateTime && right instanceof Period) {
      return ((OffsetDateTime) left).minus((Period) right);
    } else if (left instanceof OffsetDateTime && right instanceof Duration) {
      return ((OffsetDateTime) left).minus((Duration) right);
    }
    throw new UnsupportedOperationException(
        "Unsupported subtraction: " + left.getClass() + " and " + right.getClass());
  }

  private Object atTimeZone(TimezoneExpression expr) {
    Object value = evaluate(expr.getLeftExpression());
    List<Expression> zones = expr.getTimezoneExpressions();
    if (!(value instanceof OffsetDateTime) || zones.size() != 1) {
      throw new UnsupportedOperationException(
          "AT TIME ZONE expects a timestamp and one zone: " + expr);
    }
    ZoneId zone = ZoneId.of(stringLiteral(zones.get(0), expr));
    return ((OffsetDateTime) value).atZoneSameInstant(zone);
  }

  private Object function(Function function) {
    switch (function.getName().toUpperCase(Locale.ROOT)) {
      case "DATE_FORMAT":
        return dateFormat(function);
      default:
        throw new UnsupportedOperationException("Unsupported function: " + function);
    }
  }

  private String dateFormat(Function function) {
    ExpressionList<?> parameters = function.getParameters();
    if (parameters == null || parameters.size() != 2) {
      throw new UnsupportedOperationException(
          "DATE_FORMAT expects (expression, pattern): " + function);
    }
    Object value = evaluate(parameters.get(0));
    if (!(value instanceof TemporalAccessor)) {
      throw new UnsupportedOperationException(
          "DATE_FORMAT expects a date-time expression: " + function);
    }
    String pattern = stringLiteral(parameters.get(1), function);
    if (pattern.contains("%")) {
      throw new UnsupportedOperationException(
          "DATE_FORMAT expects a Java DateTimeFormatter pattern: " + function);
    }
    return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format((TemporalAccessor) value);
  }

  private static String stringLiteral(Expression argument, Expression context) {
    if (!(argument instanceof StringValue)) {
      throw new UnsupportedOperationException(
          "Expected a string literal instead of " + argument + " in " + context);
    }
    return ((StringValue) argument).getNotExcapedValue();
  }
}
