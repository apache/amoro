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

package org.apache.amoro.metrics.promethues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.prometheus.client.Collector;
import org.apache.amoro.metrics.Counter;
import org.apache.amoro.metrics.Gauge;
import org.apache.amoro.metrics.Metric;
import org.apache.amoro.metrics.MetricDefine;
import org.apache.amoro.metrics.MetricKey;
import org.apache.amoro.metrics.MetricType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tests Prometheus sample label associations and validation. */
public class MetricsCollectorTest {

  @ParameterizedTest
  @CsvSource({"Gauge,false", "Gauge,true", "Counter,false", "Counter,true"})
  void testCollectLabelValues(MetricType type, boolean reorderTags) {
    MetricDefine first = define(type).withTags("host", "region").build();
    MetricDefine second =
        define(type)
            .withTags(
                reorderTags ? new String[] {"region", "host"} : new String[] {"host", "region"})
            .build();
    Map<MetricKey, Metric> metrics = new LinkedHashMap<>();
    metrics.put(new MetricKey(first, Map.of("host", "server1", "region", "west")), metric(type, 1));
    metrics.put(
        new MetricKey(second, Map.of("host", "server2", "region", "east")), metric(type, 2));

    List<Collector.MetricFamilySamples> families = new MetricsCollector(() -> metrics).collect();

    assertEquals(1, families.size());
    Collector.MetricFamilySamples family = families.get(0);
    assertEquals("amoro_sample", family.name);
    assertEquals(
        type == MetricType.Gauge ? Collector.Type.GAUGE : Collector.Type.COUNTER, family.type);
    assertEquals("Sample metric", family.help);
    assertEquals(2, family.samples.size());
    for (int i = 0; i < family.samples.size(); i++) {
      Collector.MetricFamilySamples.Sample sample = family.samples.get(i);
      assertEquals(type == MetricType.Gauge ? "amoro_sample" : "amoro_sample_total", sample.name);
      assertEquals(i + 1, sample.value);
      assertEquals(List.of("host", "region"), sample.labelNames);
      assertEquals(
          i == 0 ? List.of("server1", "west") : List.of("server2", "east"), sample.labelValues);
    }
  }

  @ParameterizedTest
  @EnumSource(MetricType.class)
  void testCollectWithoutTags(MetricType type) {
    MetricKey key = new MetricKey(define(type).build(), Map.of());
    Map<MetricKey, Metric> metrics = Map.of(key, metric(type, 3));

    List<Collector.MetricFamilySamples> families = new MetricsCollector(() -> metrics).collect();

    assertEquals(1, families.size());
    assertEquals(1, families.get(0).samples.size());
    Collector.MetricFamilySamples.Sample sample = families.get(0).samples.get(0);
    assertEquals(3, sample.value);
    assertTrue(sample.labelNames.isEmpty());
    assertTrue(sample.labelValues.isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"invalid-label", "1invalid"})
  void testCollectRejectsInvalidLabels(String invalidLabel) {
    MetricDefine first = define(MetricType.Gauge).withTags("host", invalidLabel).build();
    MetricDefine second = define(MetricType.Gauge).withTags(invalidLabel, "host").build();
    Map<MetricKey, Metric> metrics = new LinkedHashMap<>();
    metrics.put(
        new MetricKey(first, Map.of("host", "server1", invalidLabel, "west")),
        metric(MetricType.Gauge, 1));
    metrics.put(
        new MetricKey(second, Map.of("host", "server2", invalidLabel, "east")),
        metric(MetricType.Gauge, 2));

    assertTrue(new MetricsCollector(() -> metrics).collect().isEmpty());
  }

  private MetricDefine.Builder define(MetricType type) {
    return (type == MetricType.Gauge
            ? MetricDefine.defineGauge("sample")
            : MetricDefine.defineCounter("sample"))
        .withDescription("Sample metric");
  }

  private Metric metric(MetricType type, int value) {
    if (type == MetricType.Gauge) {
      return (Gauge<Integer>) () -> value;
    }
    Counter counter = new Counter();
    counter.inc(value);
    return counter;
  }
}
