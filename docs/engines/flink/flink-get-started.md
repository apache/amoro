---
title: "Flink Getting Started"
url: flink-getting-started
aliases:
    - "flink/getting-started"
menu:
    main:
        parent: Flink
        weight: 100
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
# Flink Getting Started

## Iceberg format

The Iceberg Format can be accessed using the Connector provided by Iceberg.
Refer to the documentation at [Iceberg Flink user manual](https://iceberg.apache.org/docs/latest/flink-connector/)
for more information.

## Paimon format

The Paimon Format can be accessed using the Connector provided by Paimon.
Refer to the documentation at [Paimon Flink user manual](https://paimon.apache.org/docs/master/engines/flink/)
for more information.

## Mixed format
The Apache Flink engine can process Amoro table data in batch and streaming mode. The Flink on Amoro connector provides the ability to read and write to the Amoro data lake while ensuring data consistency. To meet the high real-time data requirements of businesses, the Amoro data lake's underlying storage structure is designed with LogStore, which stores the latest changelog or append-only real-time data.

Amoro integrates the DataStream API and Table API of [Apache Flink](https://flink.apache.org/) to facilitate the use of Flink to read data from Amoro tables or write data to Amoro tables.

Flink Connector includes:

- `Flink SQL Select` reads Amoro table data through Apache Flink SQL.
- `Flink SQL Insert` writes data to Amoro tables through Apache Flink SQL.
- `Flink SQL DDL` creates/modifies/deletes libraries and tables through Apache Flink DDL statements.
- `FlinkSource` reads Amoro table data through Apache Flink DS API.
- `FlinkSink` writes data to Amoro tables through Apache Flink DS API.
- `Flink Lookup Join` performs real-time read of Amoro table data for association calculation through Apache Flink Temporal Join grammar.

The Amoro project can be self-compiled to obtain the runtime jar.

`./mvnw clean package -pl amoro-format-mixed/amoro-mixed-flink/v1.20/amoro-mixed-flink-runtime-1.20 -am -DskipTests`

The Flink Runtime Jar is located in the `amoro-format-mixed/amoro-mixed-flink/v1.20/amoro-mixed-flink-runtime-1.20/target` directory.

## Environment preparation
Use Hadoop 3 client libraries; Hadoop 2 is no longer supported. Remove any existing Hadoop 2 uber JAR from Flink's `lib` directory before adding the Hadoop 3 JARs.

Download Flink 1.19 or 1.20 and its dependencies. The example uses Flink 1.20:
```shell
# Replace version value with the latest Amoro version if needed
AMORO_VERSION=0.9.0-incubating
FLINK_VERSION=1.20.3
FLINK_MAJOR_VERSION=1.20
HADOOP_VERSION=3.4.3
APACHE_FLINK_URL=https://archive.apache.org/dist/flink
MAVEN_URL=https://repo1.maven.org/maven2
HADOOP_URL=${MAVEN_URL}/org/apache/hadoop
AMORO_CONNECTOR_URL=${MAVEN_URL}/org/apache/amoro
AMORO_CONNECTOR_ARTIFACT=amoro-format-mixed-flink-runtime-${FLINK_MAJOR_VERSION}

# Download FLink binary package
wget ${APACHE_FLINK_URL}/flink-${FLINK_VERSION}/flink-${FLINK_VERSION}-bin-scala_2.12.tgz
# Unzip Flink binary package
tar -zxvf flink-${FLINK_VERSION}-bin-scala_2.12.tgz

cd flink-${FLINK_VERSION}
# Download Flink Hadoop dependency
wget ${HADOOP_URL}/hadoop-client-api/${HADOOP_VERSION}/hadoop-client-api-${HADOOP_VERSION}.jar
wget ${HADOOP_URL}/hadoop-client-runtime/${HADOOP_VERSION}/hadoop-client-runtime-${HADOOP_VERSION}.jar
# Download Flink Amoro Connector
wget ${AMORO_CONNECTOR_URL}/${AMORO_CONNECTOR_ARTIFACT}/${AMORO_VERSION}/${AMORO_CONNECTOR_ARTIFACT}-${AMORO_VERSION}.jar

# Copy the necessary JAR files to the lib directory
mv hadoop-client-api-${HADOOP_VERSION}.jar hadoop-client-runtime-${HADOOP_VERSION}.jar lib
mv ${AMORO_CONNECTOR_ARTIFACT}-${AMORO_VERSION}.jar lib
```

From the Flink directory, open the configuration file:

```shell
vim conf/config.yaml
```
Modify the following settings:

```yaml
# Increase the number of slots to run two streaming tasks simultaneously
taskmanager.numberOfTaskSlots: 4
# Enable Checkpoint. Only when Checkpoint is enabled, the data written to the file is visible
execution.checkpointing.interval: 10s
```

Move the dependencies to the lib directory of Flink:

```shell
# Used to create a socket connector for inputting CDC data via sockets. Not necessary for non-quickstart examples.
cp examples/table/ChangelogSocketExample.jar lib

cp ../amoro-mixed-flink-runtime-${FLINK_MAJOR_VERSION}-${AMORO_VERSION}.jar lib
```

### Mixed-Hive format
Starting from Amoro version 0.3.1, Mixed-Hive format is supported, and data in Amoro  Mixed-Hive format tables can be read/written through Flink. When operating on Mixed-Hive format tables through Flink, the following points should be noted:

1. Flink Runtime Jar does not include the content of the Jar packages that Hive depends on. You need to manually put the [Hive-dependent Jar package](https://repo1.maven.org/maven2/org/apache/hive/hive-exec/2.1.1/hive-exec-2.1.1.jar) in the flink/lib directory;
2. When creating partitioned tables, the partition field needs to be placed in the last column; when there are multiple partition fields, they need to be placed at the end;

## Frequently Asked Questions

**1. Data written to Amoro table is not visible**

You need to enable Flink checkpointing and set the [checkpoint interval](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/deployment/config/#execution-checkpointing-interval) in the Flink configuration. Data is committed during checkpoints.

**2. When using Flink SQL-Client to read Amoro tables with write.upsert feature enabled, there are still duplicate primary key data**

The query results obtained through Flink SQL-Client cannot provide MOR semantics based on primary keys. If you need to obtain merged results through Flink engine queries, you can write the content of Amoro tables to a MySQL table through JDBC connector for viewing.

**3. When writing to Amoro tables with write.upsert enabled through SQL-Client, duplicate primary key data may appear**

You need to execute the command `set table.exec.sink.upsert-materialize = none` in SQL-Client to turn off the upsert materialize operator generated upsert view. This operator will affect the AmoroWriter's generation of delete data when the write.upsert feature is enabled, causing duplicate primary key data to not be merged.

## Upgrading mixed-format streaming jobs

The Iceberg 1.10.2 upgrade may change the Java-serialized `DataFile` and `PartitionSpec` objects in
mixed-format source state. Do not assume that checkpoints or savepoints from an older connector can
be restored. Test the restore before upgrading production jobs. If restore fails, keep the old
connector and savepoint available, and plan a restart from a verified source position to avoid
skipping or replaying records.
