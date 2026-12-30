-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements.  See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License.  You may obtain a copy of the License at
--
--     http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.

ALTER TABLE database_metadata ADD COLUMN properties CLOB(64m);

-- Recompute table_count of database_metadata, which tables of other catalogs could change
UPDATE database_metadata SET table_count = (
    SELECT COUNT(*) FROM table_identifier
    WHERE table_identifier.catalog_name = database_metadata.catalog_name
    AND table_identifier.db_name = database_metadata.db_name);
