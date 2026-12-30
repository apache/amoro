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

package org.apache.amoro.table;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

/** Tests table identifier normalization and preservation of the original identifier. */
class TestTableIdentifier {

  @ParameterizedTest
  @ValueSource(strings = {"en-US", "tr-TR", "az-AZ"})
  @ResourceLock(Resources.LOCALE)
  void testToLowCaseIdentifierIsLocaleIndependent(String languageTag) {
    Locale originalLocale = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag(languageTag));
      TableIdentifier identifier = TableIdentifier.of("catalog", "INVENTORY", "ITEMS");

      Assertions.assertEquals(
          "catalog.inventory.items", identifier.toLowCaseIdentifier().toString());
    } finally {
      Locale.setDefault(originalLocale);
    }
  }

  @Test
  void testToLowCaseIdentifierPreservesCatalogAndOriginal() {
    TableIdentifier identifier = TableIdentifier.of("CatalogI", "InVentory", "Items");

    TableIdentifier normalized = identifier.toLowCaseIdentifier();

    Assertions.assertEquals(TableIdentifier.of("CatalogI", "inventory", "items"), normalized);
    Assertions.assertEquals(TableIdentifier.of("CatalogI", "InVentory", "Items"), identifier);
    Assertions.assertNotSame(identifier, normalized);
    Assertions.assertEquals(normalized, normalized.toLowCaseIdentifier());
  }
}
