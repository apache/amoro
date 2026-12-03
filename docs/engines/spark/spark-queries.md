---
title: "Spark Queries"
url: spark-queries
aliases:
    - "spark/queries"
menu:
    main:
        parent: Spark
        weight: 400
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
# Spark Queries
## Querying with SQL

### Querying Mixed-Format table by merge on read

Using `Select` statement to query on Mixed-Format tables.

```sql 
SELECT * FROM mixed_catalog.db.sample
```

The Mixed-Format connector will merge the data from `BaseStore` and `ChangeStore`.

### Query on base store

Use `.base` to read the BaseStore of a Mixed-Format table without merging changes from the ChangeStore.
For a table without primary keys, `.base` reads the same data as the table itself.

```sql
SELECT * FROM mixed_catalog.db.sample.base;
```

The base store is read-only. Insert, overwrite, delete, update, merge and table changes must target the
parent table instead. Base-store results can be less recent than a merge-on-read query when changes
have not yet been optimized into the base store.

Use a retained base-store snapshot to query historical data and its schema:

```sql
-- Replace the snapshot ID with one retained by this base store.
SELECT * FROM mixed_catalog.db.sample.base VERSION AS OF 1234567890;
SELECT * FROM mixed_catalog.db.sample.base TIMESTAMP AS OF '2026-01-01 12:00:00';
```

`VERSION AS OF` accepts a numeric base-store snapshot ID. A timestamp selects the latest retained
base-store snapshot at or before that time. A missing snapshot or a timestamp before all retained
snapshots fails instead of reading current data. These queries describe the base store only; they do
not reconstruct a historical merge of the BaseStore and ChangeStore.

### Query on change store

For a Mixed-Format table with primary keys. you can query on `ChangeStore` by `.change`.

```sql
SELECT * FROM mixed_catalog.db.sample.change

+---+----+----+---------------+------------+--------------+
| id|name|data|_transaction_id|_file_offset|_change_action|
+---+----+----+---------------+------------+--------------+
|  1|dddd|abcd|              3|           1|        INSERT|
|  1|dddd|abcd|              3|           2|        DELETE|
+---+----+----+---------------+------------+--------------+
```

The addition columns are:

- _transaction_id: The transaction ID allocated by AMS during data write is assigned per SQL execution in batch mode and
  per checkpoint in streaming mode.
- _file_offset：The order of data written with the same `_transaction_id`.
- _change_action：The type of change record, `INSERT` or `DELETE`.

## Querying with DataFrames

You can read the Mixed-Format table by Spark DataFrames:

```scala
val df = spark.read.table("mixed_catalog.db.sample")
df.count
```

And visit the `ChangeStore` by `.change`.

```scala
val df = spark.read.table("mixed_catalog.db.sample.change")
df.count
```

You can also read the current BaseStore by `.base`:

```scala
val base = spark.read.table("mixed_catalog.db.sample.base")
base.count
```
