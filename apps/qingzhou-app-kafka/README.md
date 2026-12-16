# qingzhou-app-kafka

Kafka 运维管理应用。通过本地 attach 运行中的 Kafka Broker JVM，读取其平台 MBeanServer 上的 JMX 指标，提供首页概览、JVM/系统监控、主题与分区列表和请求指标。

## 一、Kafka 是否支持 attach 监视：支持

Kafka 默认通过 JmxReporter 把 Broker 指标注册到**进程内的平台 MBeanServer**，因此不需要开启 `JMX_PORT` 远程端口，直接用本地 attach + `startLocalManagementAgent` 即可读取。已在本机实测验证：

| 验证项 | 结果 |
| --- | --- |
| Kafka 3.9.1（KRaft，JDK 17） | attach 成功，读出 `kafka.server`、`kafka.controller`、`kafka.network`、`kafka.log` 域共 1000+ MBean |
| Kafka 4.1.0（KRaft，JDK 17） | attach 成功，同一套 MBean 命名仍然有效 |
| attach 侧 JDK 8（tools.jar） | 成功连接上述 JDK 17 Broker，指标读取正常 |
| 目标不存在/非 Kafka 进程 | 抛 `KafkaNotRunningException`，页面提示"未启动"，不会连错实例 |

默认开启的依据：

- Kafka 2.x/3.x：`auto.include.jmx.reporter` 默认为 `true`，Broker 始终注册 JmxReporter。
- Kafka 4.x：`metric.reporters` 默认包含 `org.apache.kafka.common.metrics.JmxReporter`。
- Kafka 的 `JmxReporter` 注册到 `ManagementFactory.getPlatformMBeanServer()`（3.9.1 / 4.1.0 源码一致）。

不适用/读不到的情况：

- Broker 与轻舟不在同一台机器、不在同一 PID 命名空间（如容器内 Broker），本地 attach 不可用。
- 两者不是同一个操作系统用户，或 JVM 启动时加了 `-XX:+DisableAttachMechanism`。
- 用户在 `metric.reporters` 中移除了 JmxReporter，或用 `metrics.jmx.exclude` 过滤了相关指标。
- 只支持完整 JDK 运行轻舟（JDK 8 需要 `tools.jar`）；纯 JRE 无法 attach。

## 二、实例探测

应用通过在 jar 清单中声明 `Qingzhou-Detection-*` 属性接入引擎的目录探测（见 `pom.xml`）：

- 特征文件：`bin/kafka-server-start.sh`、`config/server.properties`、`libexec/bin/kafka-server-start.sh`（最后一项兼容 Homebrew 的 `opt/kafka/libexec` 布局），用于确认候选目录是 Kafka 安装目录。
- 环境变量：`KAFKA_HOME`。
- 扫描根：由平台属性 `qingzhou.detect.scan_roots` 配置（自身及一级子目录），默认 `user.home`、`/usr/local`、`/opt`，部署时按实际安装位置增补。
- 进程关键字：`kafka.Kafka`（Broker 主类，KRaft/ZooKeeper 两种模式一致）。
- 安装目录正则：`-cp\s+(\S+?)/libs/[^:]+`。Kafka 的 `kafka-run-class.sh` 以
  `-cp <base>/libs/xxx.jar:... kafka.Kafka <server.properties>` 启动，从类路径首个 `libs` 条目反推安装目录。

只有进程来源能同时给出 PID；环境变量/扫描根命中的实例没有 PID，页面会显示"未启动"。进程重启后引擎每拍刷新 PID，应用按次读取即可，无需重装。

## 三、功能模块

| 模块 | 内容 | 指标来源（JMX MBean） |
| --- | --- | --- |
| 首页 | 运行状态、安装路径、版本、Broker ID、集群 ID、Broker 状态、主题数、分区数、副本不足分区、离线分区、活跃控制器、消息入速率 | `kafka.server:type=app-info,id=<id>`、`kafka.server:type=KafkaServer,name=ClusterId/BrokerState`、`kafka.server:type=ReplicaManager,name=PartitionCount/UnderReplicatedPartitions`、`kafka.controller:type=KafkaController,name=OfflinePartitionsCount/ActiveControllerCount`、`kafka.server:type=BrokerTopicMetrics,name=MessagesInPerSec` |
| JVM 监控 | 堆/非堆、GC、线程、类加载、进程 CPU、运行时长 | `java.lang:type=Memory/OperatingSystem/Threading/ClassLoading/GarbageCollector/Runtime` |
| 系统监控 | PID、启动时间、JVM 版本、启动参数、RSS、系统 CPU、物理内存、文件句柄 | `java.lang:type=Runtime/OperatingSystem`，RSS 由 `ps` 补充 |
| 主题管理 | 主题、分区数、磁盘占用、累计消息数、消息/字节收发速率；支持按主题监视 | `kafka.log:type=Log,name=Size`、`kafka.server:type=BrokerTopicMetrics,name=MessagesInPerSec/BytesInPerSec/BytesOutPerSec,topic=<topic>` |
| 分区列表 | 主题、分区号、起始/结束偏移、磁盘占用、日志段数 | `kafka.log:type=Log,name=Size/LogStartOffset/LogEndOffset/NumLogSegments,topic=<topic>,partition=<n>` |
| 请求指标 | 按请求类型汇总累计请求数、累计错误数、平均/P99/最大耗时；支持按请求类型监视 | `kafka.network:type=RequestMetrics,name=ErrorsPerSec,request=<request>,error=<code>`、`...name=TotalTimeMs,request=<request>` |


指标命名说明：Kafka 的核心 Broker 指标仍以 Yammer 风格注册，`ObjectName` 中带 `name=<指标>`、属性为 `Count`/`OneMinuteRate`/`Value`（Kafka 3.9.1、4.1.0 实测一致）。应用按此读取。

实现细节：

- `KafkaJmx` 复用一条 attach 连接；Broker 重启导致读取失败时丢弃缓存并重试一次。
- attach 前校验目标进程 `sun.java.command` 含 `kafka.Kafka`，防止 PID 复用连错实例。
- 首页在所有模型之前注册（order=0），Broker 未启动时仍能展示离线状态；其他模型由 ActionFilter 统一转为"未启动"提示。
- 主题列表不展示 `__` 前缀的内部主题（如 `__consumer_offsets`）。
- 请求速率取自 `ErrorsPerSec`（含 `error=NONE`）的 `OneMinuteRate`：`RequestsPerSec` 的 MBean 在无流量时会被 Kafka 注销，不能作为累计值来源。
- 日志查看模块已移除，应用只做 JMX 指标监控。

## 四、演示数据脚本

造数与清理脚本随 Kafka 安装目录部署，位置为 `<KAFKA_HOME>/scripts/kafka-demo-data.sh`（本机：`/Users/fuderong/develop/common/kafka/scripts/kafka-demo-data.sh`），应用源码仓库不保留副本，详细用法见同目录的 `使用说明.md`。

```bash
cd /Users/fuderong/develop/common/kafka

# 启动 Kafka（JDK 17+）
./scripts/kafka-demo-data.sh start

# 造数：4 个主题、每个 4 分区、每个主题 5000 条消息，并消费生成 Fetch 指标
./scripts/kafka-demo-data.sh seed

# 查看演示主题与分区
./scripts/kafka-demo-data.sh status

# 清理全部演示主题（前缀 qz-demo-）
./scripts/kafka-demo-data.sh clean --yes

# 停止 Kafka
./scripts/kafka-demo-data.sh stop
```

可选参数：`--records N`、`--partitions N`、`--bootstrap HOST`；环境变量 `BOOTSTRAP_SERVERS`、`TOPIC_PREFIX`、`RECORDS`、`PARTITIONS`。

## 五、构建与部署

```bash
# 在仓库根目录构建
mvn -pl apps/qingzhou-app-kafka -am -DskipTests package

# 将产物放入实例的 apps 目录（以实际实例路径为准）
cp apps/qingzhou-app-kafka/target/qingzhou-app-kafka-1.0.0-SNAPSHOT.jar \
   <qingzhou>/instances/<instance>/apps/
```

应用已登记在 `apps/pom.xml` 的 modules 中，产品打包清单（`qingzhou/pom.xml` 依赖与 `qingzhou/assembly.xml` 的 apps 目录）也已包含 `qingzhou-app-kafka`。

## 六、常见问题

- 页面提示"Kafka Broker 未启动或无法 attach"：确认 Broker 进程在运行、与轻舟同一用户、且轻舟运行在完整 JDK 上。
- 首页显示"未启动"但 Broker 实际在运行：确认进程命令行以 `kafka.Kafka` 启动且类路径包含 `<base>/libs/`；通过 IDE 直接启动（无 `libs` 类路径）无法反推安装目录。
- 指标为 0：Broker 刚启动或该主题/请求最近一分钟无流量；累计值仍会增长。

