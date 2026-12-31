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

package org.apache.amoro.server;

import org.apache.amoro.exception.AlreadyExistsException;
import org.apache.amoro.exception.ForbiddenException;
import org.apache.iceberg.exceptions.BadRequestException;
import org.apache.iceberg.exceptions.NamespaceNotEmptyException;
import org.apache.iceberg.exceptions.UnprocessableEntityException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class TestRestCatalogService {

  @Test
  public void testRequestErrorCodes() {
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.BadRequest,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new BadRequestException("invalid request")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.BadRequest,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new IllegalArgumentException("invalid argument")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.UnprocessableEntity,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new UnprocessableEntityException("conflicting property changes")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.Conflict,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new org.apache.iceberg.exceptions.AlreadyExistsException("table already exists")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.Conflict,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new AlreadyExistsException("table already exists")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.Conflict,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new NamespaceNotEmptyException("namespace is not empty")));
    Assertions.assertEquals(
        RestCatalogService.IcebergRestErrorCode.Forbidden,
        RestCatalogService.IcebergRestErrorCode.exceptionToCode(
            new ForbiddenException("forbidden")));
  }
}
