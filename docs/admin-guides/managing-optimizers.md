---
title: "Managing Optimizers"
url: managing-optimizers
aliases:
    - "admin-guides/managing-optimizers"
menu:
    main:
        parent: Admin Guides
        weight: 300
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
# Managing Optimizers

The optimizer is the execution unit for performing self-optimizing tasks on a table. To isolate optimizing tasks on different tables and support the deployment of optimizers in different environments, Amoro has proposed the concepts of optimizer containers and optimizer groups:

* Optimizer container: Encapsulate the deployment method of optimizers, there are four implementations for now: `flink container` based on Flink streaming job, `spark container` based on Spark job, `local container` based on Java Application, and `external container` based on manually started by users.
* Optimizer group: A collection of optimizers, where each table must select an optimizer group to perform optimizing tasks on it. Tables under the same optimizer group contribute resources to each other, and tables under different optimizer groups can be isolated in terms of optimizer resources.
* Optimizer: The specific unit that performs optimizing tasks, usually with multiple concurrent units.

## Optimizer container
Before start exploring self-optimizing, you need to configure the container information in the configuration file. Optimizer container represents a specific set of runtime environment configuration. The supported container types include: local, kubernetes, flink, spark, and external.

### Local container
Local container is a way to start Optimizer by local process and supports multi-threaded execution of Optimizer tasks. It is recommended to be used only in demo or local deployment scenarios. If the environment variable for jdk is not configured, the user can configure java_home to point to the jdk root directory. If already configured, this configuration item can be ignored.

Local container support the following properties:

| Property Name         | Required | Default Value | Description                                                                                                   |
|-----------------------|----------|---------------|---------------------------------------------------------------------------------------------------------------|
| ams-optimizing-uri    | false    | N/A           | URI of AMS thrift self-optimizing endpoint. This could be used if the ams.server-expose-host is not available |
| export.JAVA_HOME      | false    | N/A           | Java runtime location                                                                                         |

```yaml
containers:
  - name: localContainer
    container-impl: org.apache.amoro.server.manager.LocalOptimizerContainer
    properties:
      export.JAVA_HOME: "/opt/java"   # JDK environment
```

The format for optimizing URI is `thrift://{host}:{port}?parameter1=value2&parameter2=value2`.
The supported parameters include:

| Parameter Name | Default Value     | Description                                                |
|----------------|-------------------|------------------------------------------------------------|
| autoReconnect  | true              | If reconnect the server when the connection is broken      |
| maxReconnects  | 5                 | Retry times when reconnecting                              |
| connectTimeout | 0 (Forever)       | Timeout in milliseconds when connecting the server         |
| socketTimeout  | 0 (Forever)       | Timeout in milliseconds when communicating with the server |
| maxMessageSize | 104856600 (100MB) | Max message size when communicating with the server        |
| maxMessageSize | 104856600 (100MB) | Max message size when communicating with the server        |
| minIdle        | 0                 | Minimal idle clients in the pool                           |
| maxIdle        | 5                 | Maximal idle clients in the pool                           |

### Kubernetes container

Kubernetes container is a way to start Optimizer On K8s with standalone Optimizer.
To use Kubernetes container, you need to add a new container configuration. 
with container-impl as `org.apache.amoro.server.manager.KubernetesOptimizerContainer`

Kubernetes container support the following properties:


| Property Name             | Required | Default Value | Description                                                                                                   |
|---------------------------|----------|---------------|---------------------------------------------------------------------------------------------------------------|
| kube-config-path          | true     | N/A           | Kubernetes config location                                                                                    |
| image                     | true     | N/A           | Optimizer Image name                                                                                          |
| pullPolicy                | false    | IfNotPresent  | Specify the imagePullPolicy in the container spec                                                             |
| namespace                 | false    | "default"     | The namespace of optimizer to deploy                                                                          |
| ams-optimizing-uri        | false    | N/A           | URI of AMS thrift self-optimizing endpoint. This could be used if the ams.server-expose-host is not available |
| cpu.factor                | false    | "1.0"         | CPU factor when request kubernetes resource. Default 1 Cpu pre thread                                         |
| memory                    | true     | N/A           | Memory usage for pre thread                                                                                   |
| extra.jvm.heap.ratio      | false    | 0.8           | The ratio of JVM heap memory to total pod memory                                                              |

```yaml
containers:
  - name: KubernetesContainer
    container-impl: org.apache.amoro.server.manager.KubernetesOptimizerContainer
    properties:
      kube-config-path: ~/.kube/config
      image: apache/amoro:{version}
      pullPolicy: IfNotPresent
```

### Flink container
Flink container is a way to start Optimizer through Flink jobs. With Flink, you can easily deploy Optimizer
on yarn clusters or kubernetes clusters to support large-scale data scenarios. To use flink container, 
you need to add a new container configuration. with container-impl as `org.apache.amoro.server.manager.FlinkOptimizerContainer`

Flink container support the following properties:

| Property Name             | Required | Default Value    | Description                                                                                                                                                                                                                                                                           |
|---------------------------|----------|------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| flink-home                | true     | N/A              | Flink installation location                                                                                                                                                                                                                                                           |
| target                    | true     | yarn-per-job     | flink job deployed target, available values `yarn-per-job`, `yarn-application`, `kubernetes-application`, `session`                                                                                                                                                                   |
| job-uri                   | false    | N/A              | The jar uri of flink optimizer job. This is required if target is application mode.                                                                                                                                                                                                   |
| ams-optimizing-uri        | false    | N/A              | uri of AMS thrift self-optimizing endpoint. This could be used if the ams.server-expose-host is not available                                                                                                                                                                         |
| export.\<key\>            | false    | N/A              | environment variables will be exported during job submit                                                                                                                                                                                                                              |
| export.JAVA_HOME          | false    | N/A              | Java runtime location                                                                                                                                                                                                                                                                 |
| export.HADOOP_CONF_DIR    | false    | N/A              | Direction which holds the configuration files for the hadoop cluster (including hdfs-site.xml, core-site.xml, yarn-site.xml ). If the hadoop cluster has kerberos authentication enabled, you need to prepare an additional krb5.conf and a keytab file for the user to submit tasks  |
| export.JVM_ARGS           | false    | N/A              | you can configure flink to run additional configuration parameters, here is an example of configuring krb5.conf, specify the address of krb5.conf to be used by Flink when committing via `-Djava.security.krb5.conf=/opt/krb5.conf`                                                  |
| export.HADOOP_USER_NAME   | false    | N/A              | the username used to submit tasks to yarn, used for simple authentication                                                                                                                                                                                                             |
| export.FLINK_CONF_DIR     | false    | N/A              | the directory where flink_conf.yaml is located                                                                                                                                                                                                                                        |
| flink-conf.\<key\>        | false    | N/A              | [Flink Configuration Options](https://nightlies.apache.org/flink/flink-docs-master/docs/deployment/config/) will be passed to cli by `-Dkey=value`,                                                                                                                                   |

{{< hint info >}}
To better utilize the resources of Flink Optimizer, it is recommended to add the following configuration to the Flink Optimizer Group:
* Set `flink-conf.taskmanager.memory.managed.size` to `32mb` as Flink optimizer does not have any computation logic, it does not need to occupy managed memory.
* Set `flink-conf.taskmanager.memory.network.max` to `32mb` as there is no need for communication between operators in Flink Optimizer.
* Set `flink-conf.taskmanager.memory.network.min` to `32mb` as there is no need for communication between operators in Flink Optimizer.
{{< /hint >}}


An example for yarn-per-job mode:

```yaml
containers:
  - name: flinkContainer
    container-impl: org.apache.amoro.server.manager.FlinkOptimizerContainer
    properties:
      flink-home: /opt/flink/                                         #flink install home
      export.HADOOP_CONF_DIR: /etc/hadoop/conf/                       #hadoop config dir
      export.HADOOP_USER_NAME: hadoop                                 #hadoop user submit on yarn
      export.JVM_ARGS: -Djava.security.krb5.conf=/opt/krb5.conf       #flink launch jvm args, like kerberos config when ues kerberos
      export.FLINK_CONF_DIR: /etc/hadoop/conf/                        #flink config dir
```

An example for kubernetes-application mode:

```yaml
containers:
  - name: flinkContainer
    container-impl: org.apache.amoro.server.manager.FlinkOptimizerContainer
    properties:
      flink-home: /opt/flink/                                                        # Flink install home
      target: kubernetes-application                                                 # Flink run as native kubernetes
      pullPolicy: IfNotPresent                                                       # Specify the imagePullPolicy in the container spec  
      job-uri: "local:///opt/flink/usrlib/optimizer-job.jar"                         # Optimizer job main jar for kubernetes application
      ams-optimizing-uri: thrift://ams.amoro.service.local:1261                      # AMS optimizing uri 
      export.FLINK_CONF_DIR: /opt/flink/conf/                                        # Flink config dir
      flink-conf.kubernetes.container.image: "apache/amoro-flink-optimizer:{version}"   # Optimizer image ref
      flink-conf.kubernetes.service-account: flink                                   # Service account that is used within kubernetes cluster.
```

An example for flink session mode:

```yaml
containers:
  - name: flinkContainer
    container-impl: org.apache.amoro.server.manager.FlinkOptimizerContainer
    properties:
      target: session                                                                # Flink run in session cluster
      job-uri: "local:///opt/flink/usrlib/optimizer-job.jar"                         # Optimizer job main jar
      ams-optimizing-uri: thrift://ams.amoro.service.local:1261                      # AMS optimizing uri 
      export.FLINK_CONF_DIR: /opt/flink/conf/                                        # Flink config dir, flink-conf.yaml should e in this dir, contains the rest connection parameters of the session cluster
      flink-conf.high-availability: zookeeper                                        # Flink high availability mode, reference: https://nightlies.apache.org/flink/flink-docs-release-1.18/docs/deployment/config/#high-availability
      flink-conf.high-availability.zookeeper.quorum: xxx:2181
      flink-conf.high-availability.zookeeper.path.root: /flink
      flink-conf.high-availability.cluster-id: amoro-optimizer-cluster
      flink-conf.high-availability.storageDir: hdfs://xxx/xxx/xxx
      flink-conf.rest.address: localhost:8081                                        # If the session cluster is not high availability mode, please configure the restaddress of jobmanager
```


### Spark container
Spark container is another way to start Optimizer through Spark jobs. With Spark, you can easily deploy Optimizer
on yarn clusters or kubernetes clusters to support large-scale data scenarios. To use spark container,
you need to add a new container configuration. with container-impl as `org.apache.amoro.server.manager.SparkOptimizerContainer`

Spark container support the following properties:

| Property Name           | Required | Default Value | Description                                                                                                                                                                                                                                                                          |
|-------------------------|----------|---------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| spark-home              | true     | N/A           | Spark installation location                                                                                                                                                                                                                                                          |
| master                  | true     | yarn          | The cluster manager to connect to, available values `yarn`, `k8s://HOST:PORT`                                                                                                                                                                                                        |
| deploy-mode             | true     | client        | Spark job deploy mode, available values `client`, `cluster`                                                                                                                                                                                                                          |
| job-uri                 | false    | N/A           | The jar uri of spark optimizer job. This is required if deploy mode is cluster mode.                                                                                                                                                                                                 |
| ams-optimizing-uri      | false    | N/A           | uri of AMS thrift self-optimizing endpoint. This could be used if the ams.server-expose-host is not available                                                                                                                                                                        |
| export.\<key\>          | false    | N/A           | Environment variables will be exported during job submit                                                                                                                                                                                                                             |
| export.JAVA_HOME        | false    | N/A           | Java runtime location                                                                                                                                                                                                                                                                |
| export.HADOOP_CONF_DIR  | false    | N/A           | Direction which holds the configuration files for the hadoop cluster (including hdfs-site.xml, core-site.xml, yarn-site.xml ). If the hadoop cluster has kerberos authentication enabled, you need to prepare an additional krb5.conf and a keytab file for the user to submit tasks |
| export.JVM_ARGS         | false    | N/A           | You can configure spark to run additional configuration parameters, here is an example of configuring krb5.conf, specify the address of krb5.conf to be used by Spark when committing via `-Djava.security.krb5.conf=/opt/krb5.conf`                                                 |
| export.HADOOP_USER_NAME | false    | N/A           | A non-blank value is exported as `HADOOP_USER_NAME` and passed as `--proxy-user`. If omitted, `--proxy-user` defaults to `hadoop`. Set it to `""` to omit `--proxy-user` and unset `HADOOP_USER_NAME` for submission. |
| export.SPARK_CONF_DIR   | false    | N/A           | The directory where spark_conf.yaml is located                                                                                                                                                                                                                                       |
| spark-conf.\<key\>      | false    | N/A           | [Spark Configuration Options](https://spark.apache.org/docs/latest/configuration.html) will be passed to cli by `-conf key=value`,                                                                                                                                                   |

{{< hint info >}}
To better utilize the resources of Spark Optimizer, the DRA(Dynamic Resource Allocation) feature is switched on, and the optimizer parallelism equals `spark.dynamicAllocation.maxExecutors. 
If you don't want this feature, you can use these settings:
* Set `spark-conf.spark.dynamicAllocation.enabled` to `false` as you need allocate proper driver/executor resources Using [Spark Configuration Options](https://spark.apache.org/docs/latest/configuration.html).
* Set `spark-conf.spark.dynamicAllocation.maxExecutors` to `10` as optimizer parallelism can only affect parallelism polling optimizing tasks from AMS.
{{< /hint >}}

{{< hint info >}}
The spark optimizer may fail due to class conflicts sometimes, you can try to fix by following the steps below：
* Set `spark-conf.spark.driver.userClassPathFirst` to `true`.
* Set `spark-conf.spark.executor.userClassPathFirst` to `true`.
{{< /hint >}}

To submit without impersonation, set `export.HADOOP_USER_NAME: ""` in the Spark
container properties. Amoro omits `--proxy-user` and unsets `HADOOP_USER_NAME`
for `spark-submit`, even if AMS inherited it. Hadoop then uses its normal login
rules. For Kerberos, the submitter still needs valid credentials for the target cluster.

An example for yarn client mode:

```yaml
containers:
  - name: sparkContainer
    container-impl: org.apache.amoro.server.manager.SparkOptimizerContainer
    properties:
      spark-home: /opt/spark/                                         # Spark install home
      master: yarn                                                    # The k8s cluster manager to connect to
      deploy-mode: client                                             # Spark run as client mode 
      export.HADOOP_CONF_DIR: /etc/hadoop/conf/                       # Hadoop config dir
      export.HADOOP_USER_NAME: hadoop                                 # Hadoop user submits on yarn
      export.JVM_ARGS: -Djava.security.krb5.conf=/opt/krb5.conf       # Spark launch jvm args, like kerberos config when ues kerberos
      export.SPARK_CONF_DIR: /etc/hadoop/conf/                        # Spark config dir
```

An example for kubernetes cluster mode:

```yaml
containers:
  - name: sparkContainer
    container-impl: org.apache.amoro.server.manager.SparkOptimizerContainer
    properties:
      spark-home: /opt/spark/                                                                 # Spark install home
      master: k8s://https://<k8s-apiserver-host>:<k8s-apiserver-port>                         # The k8s cluster manager to connect to
      deploy-mode: cluster                                                                    # Spark deploy mode, client or cluster
      pullPolicy: IfNotPresent                                                                # Specify the imagePullPolicy in the container spec 
      job-uri: "local:///opt/spark/usrlib/optimizer-job.jar"                                  # Optimizer job main jar for kubernetes application
      ams-optimizing-uri: thrift://ams.amoro.service.local:1261                               # AMS optimizing uri 
      export.HADOOP_USER_NAME: hadoop                                                         # Hadoop user submits on yarn
      export.HADOOP_CONF_DIR: /etc/hadoop/conf/                                               # Hadoop config dir
      export.SPARK_CONF_DIR: /opt/spark/conf/                                                 # Spark config dir
      spark-conf.spark.kubernetes.container.image: "apache/amoro-spark-optimizer:{version}"   # Optimizer image ref
      spark-conf.spark.dynamicAllocation.enabled: "true"                                      # Enabling DRA feature can make full use of computing resources
      spark-conf.spark.shuffle.service.enabled: "false"                                       # If spark DRA is used on kubernetes, we should set it false
      spark-conf.spark.dynamicAllocation.shuffleTracking.enabled: "true"                      # Enables shuffle file tracking for executors, which allows dynamic allocation without the need for an ESS
      spark-conf.spark.kubernetes.namespace: <spark-namespace>                                # Namespace that is used within kubernetes cluster
      spark-conf.spark.kubernetes.authenticate.driver.serviceAccountName: <spark-sa>          # Service account that is used within kubernetes cluster
```


#### Spark optimizer application name

Set `spark-conf.spark.app.name` in the Spark container or optimizer group
to set the Spark application name. A group setting overrides the container setting.
Without an override, AMS submits as `amoro-spark-optimizer-<resource-id>` on
both YARN and Kubernetes. The Spark driver uses the submitted name. Custom names
for Kubernetes must follow
[Spark's Kubernetes naming rules](https://spark.apache.org/docs/latest/running-on-kubernetes.html).
This setting does not override the driver pod name assigned by AMS.

The default name is unchanged in YARN client mode. In YARN cluster mode, the
default was `Amoro-spark-optimizer-<group>-<resource-id>` and now omits the group
name. To include the group name in YARN, set `spark-conf.spark.app.name` on the
optimizer group to a name such as `amoro-spark-optimizer-spark-group`.

For optimizers launched outside AMS, use Spark's `spark-submit --name <application-name>`
as shown in the external optimizer example below. If no application name is configured,
Spark uses the main class name for this submission.

### External container

External container refers to the way in which the user manually starts the optimizer. The system has a built-in external container called `external`, so you don't need to configure it manually.

## Optimizer group
Optimizer group (optimizer resource group) is a concept introduced to divide Optimizer resources. An Optimizer Group can
contain several optimizers with the same container implementation to facilitate the expansion and contraction of the resource group.

### Add optimizer group

You can add an optimizer group on the Amoro dashboard by following these steps:

1.Click the "Add Group" button in the top left corner of the `Optimizer Groups` page.
![add-optimizer-group](../images/admin/add-optimizer-group.png)

2.Configure the newly added Optimizer group.
![config-optimizer-group](../images/admin/config-optimizer-group.png)

The following configuration needs to be filled in:

- name: the name of the optimizer group, which can be seen in the list of optimizer groups on the front-end page.
- container: the name of a container configured in containers.
- properties: the default configuration under this group, is used as a configuration parameter for tasks when the optimize page is scaled out. Supports native parameters for `flink on yarn`, and users can set parameters using the `flink-conf.<property>=<value>` or use `flink-conf.yaml` to configure parameters. Supports native parameters for `spark on yarn`, and users can set parameters using the `spark-conf.<property>=<value>` or use `spark-defaults.conf` to configure parameters.

The optimizer group supports the following properties:

| Property                       | Container type | Required | Default                                                                               | Description                                                                                                                                                                                                                                                                                                                                                                                                      |
|--------------------------------|----------------|----------|---------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| scheduling-policy              | All            | No       | quota                                                                                 | The scheduler group scheduling policy, the default value is `quota`, it will be scheduled according to the quota resources configured for each table, the larger the table quota is, the more optimizer resources it can take. There is also a configuration `balanced` that will balance the scheduling of each table, the longer the table has not been optimized, the higher the scheduling priority will be. |
| max-input-file-size-per-thread | All            | No       | 536870912(512MB)                                                                      | Max input file size per optimize thread.                                                                                                                                                                                                                                                                                                                                                                         |
| ams-optimizing-uri             | All            | No       | thrift://{ams.server-expose-host}:{ams.thrift-server.optimizing-service.binding-port} | Table optimizing service endpoint. This is used when the default service endpoint is not visitable.                                                                                                                                                                                                                                                                                                              |
| cache-enabled                  | All            | No       | false                                                                                 | Whether enable cache in optimizer.                                                                                                                                                                                                                                                                                                                                                                               |
| cache-max-total-size           | All            | No       | 128mb                                                                                 | Max total size in optimier cache.                                                                                                                                                                                                                                                                                                                                                                                |
| cache-max-entry-size           | All            | No       | 64mb                                                                                  | Max entry size in optimizer cache.                                                                                                                                                                                                                                                                                                                                                                               |
| cache-timeout                  | All            | No       | 10min                                                                                 | Timeout in optimizer cache.                                                                                                                                                                                                                                                                                                                                                                                      |
| min-parallelism                | All            | No       | 0                                                                                     | Deprecated since 0.9.0 in favor of `dynamic-allocation.min-parallelism`; still honored as a fallback. The minimum total parallelism (CPU cores) that the optimizer group should maintain. When the total cores of running optimizers fall below this value, `OptimizerGroupKeeper` will automatically scale out new optimizers. Set to `0` to disable auto-scaling. Note: The behavior of the auto-scaling mechanism is controlled by the AMS-level configurations `optimizer-group.min-parallelism-check-interval` and `optimizer-group.max-keeping-attempts`. For groups with dynamic allocation enabled, the floor is maintained by the dynamic allocation scale keeper instead. |
| shutdown-timeout-ms            | All            | No       | 600000(10min)                                                                         | Graceful shutdown timeout in milliseconds. On shutdown the optimizer waits up to this long for in-progress tasks to complete before force-interrupting them. For Kubernetes optimizers, the pod's `terminationGracePeriodSeconds` is derived from this value plus a 30s buffer. For Flink optimizers, the effective wait is additionally capped below `task.cancellation.timeout`.                               |
| dynamic-allocation.enabled     | All            | No       | false                                                                                 | Whether to enable dynamic resource allocation for this group: the group then grows its optimizer count automatically in response to optimizing demand, bounded by `dynamic-allocation.max-parallelism`. Not supported on externally-registered optimizers. Manual optimizer operations (scale-out/release via the dashboard) are not recommended on groups with dynamic allocation enabled.              |
| dynamic-allocation.min-parallelism | All        | No       | 0                                                                                     | Lower bound on the group's total optimizer threads under dynamic allocation. Supersedes the deprecated flat `min-parallelism`.                                                                                                                                                                                                                                                                                   |
| dynamic-allocation.max-parallelism | All        | Yes (when enabled) | N/A                                                                         | Upper bound on the group's total optimizer threads under dynamic allocation; must not exceed 1024. Also configure Kubernetes `ResourceQuota`/`LimitRange` as the authoritative cluster-side limit.                                                                                                                                                                                                               |
| dynamic-allocation.executor-parallelism | All   | No       | 1                                                                                     | Threads per optimizer instance created by dynamic allocation (the scaling unit, like Spark's `spark.executor.cores`). The floor and the cap must be reachable in units of this size. For Kubernetes groups a value of 4–8 is recommended so per-pod JVM overhead is shared across threads.                                                                                                                        |
| dynamic-allocation.scheduler-backlog-timeout | All | No    | 1min                                                                                  | How long optimizing demand must persist before the first scale-out.                                                                                                                                                                                                                                                                                                                                              |
| dynamic-allocation.sustained-backlog-timeout | All | No    | 30s                                                                                   | Interval between subsequent scale-outs while demand persists; also the group's scale evaluation cadence.                                                                                                                                                                                                                                                                                                         |
| dynamic-allocation.executor-idle-timeout | All  | No       | 5min                                                                                  | Idle duration before an optimizer becomes a scale-down candidate (minimum 30s). Must be at least twice `dynamic-allocation.sustained-backlog-timeout`, since idle time is observed once per scale evaluation round. At most one optimizer is scaled down per round, and only while the group has no scale-up demand.                                                                                              |
| dynamic-allocation.scale-down-cooldown | All    | No       | 1min                                                                                  | Minimum interval between scale-down removals.                                                                                                                                                                                                                                                                                                                                                                    |
| dynamic-allocation.drain-timeout | All          | No       | 15min                                                                                 | Force-removal safety net for a draining optimizer. A scaled-down optimizer is drained gracefully: it stops receiving new tasks and is removed once its in-flight tasks finish. If draining takes longer than this timeout, the optimizer is removed anyway and its remaining tasks are re-executed on other optimizers.                                                                                           |
| memory                         | Local          | Yes      | N/A                                                                                   | The max memory of JVM for local optimizer, in MBs.                                                                                                                                                                                                                                                                                                                                                               |
| flink-conf.\<key\>             | Flink          | No       | N/A                                                                                   | Any flink config options could be overwritten, priority is optimizing-group > optimizing-container > flink-conf.yaml.                                                                                                                                                                                                                                                                                            |
| spark-conf.\<key\>             | Spark          | No       | N/A                                                                                   | Any spark config options could be overwritten, priority is optimizing-group > optimizing-container > spark-defaults.conf.                                                                                                                                                                                                                                                                                        |

{{< hint info >}}
To better utilize the resources of Flink Optimizer, it is recommended to add the following configuration to the Flink Optimizer Group:
* Set `flink-conf.taskmanager.memory.managed.size` to `32mb` as Flink optimizer does not have any computation logic, it does not need to occupy managed memory.
* Set `flink-conf.taskmanager.memory.network.max` to `32mb` as there is no need for communication between operators in Flink Optimizer.
* Set `flink-conf.taskmanager.memory.network.min` to `32mb` as there is no need for communication between operators in Flink Optimizer.
* When using `shutdown-timeout-ms` with a Flink Optimizer, also raise `flink-conf.task.cancellation.timeout` (default 180000) accordingly — the graceful drain on job cancellation is capped below Flink's cancellation watchdog, which otherwise fails the whole TaskManager.
{{< /hint >}}

### Dynamic resource allocation

Dynamic resource allocation (DRA) lets a group grow and shrink its optimizer count automatically based on optimizing demand, instead of running a fixed number of optimizers. Enable it by setting `dynamic-allocation.enabled` to `true` on the group; once enabled, `dynamic-allocation.min-parallelism` and `dynamic-allocation.max-parallelism` take over from the deprecated flat `min-parallelism`.

**Scale-up**: when optimizing demand (queued tasks) persists for `dynamic-allocation.scheduler-backlog-timeout`, the group scales out for the first time. While demand keeps persisting, it scales out again every `dynamic-allocation.sustained-backlog-timeout`, up to `dynamic-allocation.max-parallelism`.

**Scale-down**: an optimizer that has been idle for `dynamic-allocation.executor-idle-timeout` becomes a scale-down candidate. At most one optimizer is removed per evaluation round, and only while the group has no scale-up demand, with at least `dynamic-allocation.scale-down-cooldown` between removals. A scaled-down optimizer is drained gracefully — it stops receiving new tasks and is removed once its in-flight tasks finish; if draining exceeds `dynamic-allocation.drain-timeout`, it is force-removed and its remaining tasks are re-executed on other optimizers.

{{< hint info >}}
* DRA is not supported for externally-registered optimizers.
* Avoid manual scale-out/release from the dashboard on a group with DRA enabled — it fights with the auto scaler.
* `dynamic-allocation.min-parallelism` and `dynamic-allocation.max-parallelism` must both be reachable as multiples of `dynamic-allocation.executor-parallelism`, the number of threads added or removed per scaling step.
{{< /hint >}}

An example enabling DRA on a Kubernetes optimizer group, entered in the group's `properties`:

```yaml
dynamic-allocation.enabled: true                          # Turn on dynamic resource allocation
dynamic-allocation.min-parallelism: 8                      # Keep at least 1 optimizer (executor-parallelism=8) running
dynamic-allocation.max-parallelism: 64                     # Scale out to at most 8 optimizers
dynamic-allocation.executor-parallelism: 8                 # Threads per optimizer pod; 4-8 is recommended on Kubernetes
dynamic-allocation.scheduler-backlog-timeout: 1min          # Wait 1 min of sustained backlog before the first scale-out
dynamic-allocation.sustained-backlog-timeout: 30s           # Re-evaluate and scale out every 30s while backlog persists
dynamic-allocation.executor-idle-timeout: 10min             # Consider an optimizer idle after 10 min without tasks
dynamic-allocation.scale-down-cooldown: 1min                 # Wait at least 1 min between scale-down removals
dynamic-allocation.drain-timeout: 15min                      # Force-remove a draining optimizer after 15 min
```

### Edit optimizer group

With role-based authorization enabled, both **Edit** and **Remove** require the `MANAGE_OPTIMIZER` privilege.

Open **Optimizing** in the sidebar and select **Optimizer Groups**. In the group's row, click **Edit**. Set the **Container** or change the key-value entries under **Properties**, then click **OK**. The group name is read-only in this form.

![Edit Group dialog showing a read-only name and a scheduling-policy property](../images/admin/optimizer_group_edit.png)

### Remove optimizer group

In **Optimizer Groups**, click **Remove** in the group's row and confirm. Amoro checks catalog defaults, table assignments, and registered optimizers before removing a group.

If the dashboard says the group has been used, reassign the catalogs and tables that use it and stop any optimizers still registered to it. Then return to the group list and click **Remove** again.

![The dashboard blocks removal of an optimizer group still referenced by a catalog](../images/admin/optimizer_group_remove_blocked.png)

## Optimizer Create and Release

### Create optimizer

Open **Optimizing** in the sidebar and select **Optimizers**. With role-based authorization enabled, creating and releasing optimizers require the `MANAGE_OPTIMIZER` privilege.

Create an optimizer group with the appropriate container and properties first. For a local container, the group must include the `memory` property, which specifies the JVM heap size in MiB per optimizer thread. For example, `memory=1024` with **Parallelism** set to `1` starts one optimizer thread with a 1024 MiB heap.

Click **Create Optimizer**, select the group under **Resource Group**, and enter a positive integer for **Parallelism**. Click **OK** to start the optimizer through the group's container.

![Create Optimizer dialog with a resource group and parallelism of one](../images/admin/optimizer_create.png)

The optimizer must start and register with AMS before it appears in the list. Refresh the page if necessary, then check its **Optimizer Group**, **Container**, **Status**, and **Resource Allocation**. For the local example above, the registered optimizer shows **RUNNING** and **1 Core 1 G**.

### Release optimizer

In **Optimizing** > **Optimizers**, find the optimizer to stop, click **Release** in its row, and confirm with **OK**. After release, refresh the list and check that the optimizer is no longer present. Releasing an optimizer leaves its optimizer group in place.

![Release confirmation for a running local optimizer](../images/admin/optimizer_release.png)

{{< hint info >}}
Only dashboard-managed optimizers can be released here. **Release** is disabled for an `external` container. Releasing a local optimizer forcibly stops its process and can interrupt in-progress tasks.
{{< /hint >}}

The screenshots show the English dashboard in `1.0.0-SNAPSHOT` at commit `7e9a5ca`.

#### Releasing optimizers on YARN

For Spark on YARN and Flink in `yarn-application` or `yarn-per-job` mode, AMS
checks the application in ResourceManager before release and waits for
`FINISHED`, `FAILED`, or `KILLED` before reporting success. A shared Flink
session stays running when AMS cancels an optimizer job.

The AMS host needs the Hadoop configuration and permissions to check and stop
the application. AMS runs `$HADOOP_YARN_HOME/bin/yarn` when `HADOOP_YARN_HOME`
is set. Otherwise it uses `$HADOOP_HOME/bin/yarn` or, if neither is set,
`yarn` from `PATH`.

For Spark, the registered `job-id` takes precedence. Without it, AMS checks the
saved YARN application ID and the application name used at submission against
ResourceManager. Older records without a saved name require the default name
`amoro-spark-optimizer-<resource-id>`. AMS cannot safely infer a custom name
from the current container configuration.

In Spark client mode, AMS attempts to stop the original driver when it can
verify the local process. For an older client without a recorded driver identity,
or one started on a different AMS host, AMS logs a warning after confirming the
YARN application is terminal. Check the driver separately on its original host.

A Spark YARN submission that never registered or whose registration expired can
be released using the authenticated
`DELETE /api/ams/v1/optimize/optimizers/<resource-id>` endpoint.
Pass the AMS resource ID. The submission log includes both the AMS resource ID
and the YARN application ID. If the optimizer registers before AMS can delete
the resource, refresh and retry.

The YARN command timeout is 60 seconds for Spark. Flink uses
`flink-client-timeout-second` (default 30 seconds). Spark client shutdown
has a separate `shutdown-timeout-ms` allowance plus 15 seconds. If the request
times out, check the driver and ResourceManager before retrying.

### Deploy external optimizer

You can submit optimizer in your own Flink task development platform or local Flink environment with the following configuration. The main parameters include:

```shell
./bin/flink run-application -t yarn-application \
 -Djobmanager.memory.process.size=1024mb \
 -Dtaskmanager.memory.process.size=2048mb \
 -Dtaskmanager.memory.managed.size=32mb \
 -Dtaskmanager.memory.network.max=32mb \
 -Dtaskmanager.memory.network.min=32mb \
 -c org.apache.amoro.optimizer.flink.FlinkOptimizer \
 ${AMORO_HOME}/plugin/optimizer/flink/optimizer-job.jar \
 -a thrift://127.0.0.1:1261 \
 -g flinkGroup \
 -p 1
```
The description of the relevant parameters is shown in the following table:

| Property | Required | Description                                                                                                                                                                                                                               |
|----------|----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| -a       | Yes      | The address of the AMS thrift service, for example: thrift://127.0.0.1:1261, can be obtained from the config.yaml configuration.                                                                                                          |
| -g       | Yes      | Group name created in advance under external container.                                                                                                                                                                                   |
| -p       | Yes      | Optimizer parallelism usage.                                                                                                                                                                                                              |
| -hb      | No       | Heart beat interval with ams, should be smaller than configuration ams.optimizer.heart-beat-timeout in AMS configuration conf/config.yaml which is 60000 milliseconds by default, default 10000(ms).                                      |
| -eds     | No       | Whether extend storage to disk, default false.                                                                                                                                                                                            |
| -dsp     | No       | Defines the directory where the storage files are saved, the default temporary-file directory is specified by the system property `java.io.tmpdir`. On UNIX systems the default value of this property is typically "/tmp" or "/var/tmp". |
| -msz     | No       | Memory storage size limit when extending disk storage(MB), default 512(MB).                                                                                                                                                               |
| -ce      | No       | Whether enable cache in optimizer, default false.                                                                                                                                                                                         |
| -cmts    | No       | Max total size in optimier cache, default 128MB.                                                                                                                                                                                          |
| -cmes    | No       | Max entry size in optimizer cache, default 64MB.                                                                                                                                                                                          |
| -ct      | No       | Timeout in optimizer cache, default 10Min.                                                                                                                                                                                                |
| -st      | No       | Graceful shutdown timeout(ms) — on job cancellation, wait this long for in-progress tasks to complete before force-interrupting them, default 600000(ms). The effective wait is capped below task.cancellation.timeout (default 180000).  |


Or you can submit optimizer in your own Spark task development platform or local Spark environment with the following configuration. The main parameters include:

```shell
./bin/spark-submit --master yarn --deploy-mode cluster \
 --name amoro-spark-optimizer-spark-group \
 --conf "spark.driver.cores=1" \
 --conf "spark.driver.memory=1g" \
 --conf "spark.executor.cores=1" \
 --conf "spark.executor.memory=2g" \
 --class org.apache.amoro.optimizer.spark.SparkOptimizer \
 ${AMORO_HOME}/plugin/optimizer/spark/optimizer-job.jar \
 -a thrift://127.0.0.1:1261 \
 -g sparkGroup \
 -p 1
```
The description of the relevant parameters is shown in the following table:

| Property | Required | Description                                                                                                                                                                                                                               |
|----------|----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| -a       | Yes      | The address of the AMS thrift service, for example: thrift://127.0.0.1:1261, can be obtained from the config.yaml configuration.                                                                                                          |
| -g       | Yes      | Group name created in advance under external container.                                                                                                                                                                                   |
| -p       | Yes      | Optimizer parallelism usage.                                                                                                                                                                                                              |
| -hb      | No       | Heart beat interval with ams, should be smaller than configuration ams.optimizer.heart-beat-timeout in AMS configuration conf/config.yaml which is 60000 milliseconds by default, default 10000(ms).                                      |
| -eds     | No       | Whether extend storage to disk, default false.                                                                                                                                                                                            |
| -dsp     | No       | Defines the directory where the storage files are saved, the default temporary-file directory is specified by the system property `java.io.tmpdir`. On UNIX systems the default value of this property is typically "/tmp" or "/var/tmp". |
| -msz     | No       | Memory storage size limit when extending disk storage(MB), default 512(MB).                                                                                                                                                               |
| -ce      | No       | Whether enable cache in optimizer, default false.                                                                                                                                                                                         |
| -cmts    | No       | Max total size in optimier cache, default 128MB.                                                                                                                                                                                          |
| -cmes    | No       | Max entry size in optimizer cache, default 64MB.                                                                                                                                                                                          |
| -ct      | No       | Timeout in optimizer cache, default 10Min.                                                                                                                                                                                                |
| -st      | No       | Graceful shutdown timeout(ms) — on shutdown, wait this long for in-progress tasks to complete before force-interrupting them, default 600000(ms).                                                                                         |
