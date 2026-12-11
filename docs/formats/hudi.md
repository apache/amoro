---
title: "Hudi"
url: hudi-format
aliases:
    - "formats/hudi"
menu:
    main:
        parent: Formats
        weight: 600
---
<!--
 - Licensed to the Apache Software Foundation (ASF) under one or more
 - contributor license agreements.  See the NOTICE file distributed with
 - this work for additional information regarding copyright ownership.
 - The ASF licenses this file to You under the Apache License, Version 2.0
 - (the "License"); you may not use this file except in compliance with
 - the License.  You may obtain a copy of the License at
 -
 -   http://www.apache.org/licenses/LICENSE-2.0
 -
 - Unless required by applicable law or agreed to in writing, software
 - distributed under the License is distributed on an "AS IS" BASIS,
 - WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 - See the License for the specific language governing permissions and
 - limitations under the License.
 -->
# Hudi Format

Amoro can register existing [Apache Hudi](https://hudi.apache.org/) tables and display their metadata.

## Prerequisites

Use an AMS build that includes the Hudi format module. For source builds, enable `support-hudi-format` or `support-all-formats`. Check that the selected distribution includes the module.

Use a Hive metastore and Hadoop storage that AMS can reach. See [Managing Catalogs](../managing-catalogs/) for storage configuration.

## Registering Hudi Catalogs

In the console or REST API, select `hive` as the metastore type and set `table-formats=HUDI` in Catalog Properties. Filesystem metastore registration, including the legacy `hadoop` metastore type, is unsupported for Hudi.

Upload `hive-site.xml` with `hive.metastore.uris` in the Hadoop configuration, along with `core-site.xml` and `hdfs-site.xml` as needed for storage. Hudi reads the metastore URI from `hive-site.xml`.

A minimal `hive-site.xml`:

```xml
<configuration>
  <property>
    <name>hive.metastore.uris</name>
    <value>thrift://hive-metastore-host:9083</value>
  </property>
</configuration>
```

Catalog Properties:

```json
{
  "table-formats": "HUDI"
}
```

## Browsing Hudi Tables

After registering the catalog, AMS lists existing Hudi tables. The following metadata is available:

- Schema (from Avro schema)
- Table properties
- Files (latest base and log files)
- Timeline (commits)
- Native compaction and clustering metadata (display only; AMS does not schedule these)

Not available: DDL history, tags, consumer information, and AMS-managed optimizing processes.
