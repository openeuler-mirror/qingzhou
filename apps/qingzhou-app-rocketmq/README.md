# qingzhou-app-rocketmq

RocketMQ 4.x 管理应用，提供集群首页、Broker 列表、主题、队列、JVM 与系统监控。

## 监视能力结论（已实测）

- **attach/JMX 可用，但只有 JVM 级指标。** 用 JDK 8 的 attach API 连接本地 Broker JVM 后，
  平台 MBeanServer 的域只有 `JMImplementation`、`com.sun.management`、`java.lang`、`java.nio`、
  `java.util.logging`、`jdk.management.jfr`，**没有 `org.apache.rocketmq` 业务域**。
- **主题、队列、消费组、TPS 必须走 Broker 管理接口。** 本应用在独立 JVM 中调用
  `rocketmq-tools` 的 `DefaultMQAdminExt`，一次进程启动采集整份快照（集群、主题、队列、消费组），
  避免逐条 `mqadmin` 命令各启一个 JVM（本机实测单条约 3.5s，逐项调用会超过 qingzhou 的 10s 请求超时）。
  快照结果缓存 15 秒，page/total 共用。
- attach 约束与 Kafka 相同：同 OS 用户、目标 JVM 未禁用 attach、完整 JDK（JDK 8 需要同版本 `lib/tools.jar`）。

## 探测规则

jar 清单属性：

| 属性 | 值 |
| --- | --- |
| `Qingzhou-Detection-Feature-Files` | `bin/mqbroker`, `conf/broker.conf` |
| `Qingzhou-Detection-Env-Vars` | `ROCKETMQ_HOME` |
| `Qingzhou-Detection-Scan-Roots` | `user.home`, `/usr/local`, `/opt`, `/opt/homebrew/opt` |
| `Qingzhou-Detection-Process-Keywords` | `org.apache.rocketmq.broker.BrokerStartup` |
| `Qingzhou-Detection-Process-Home-Regex` | `-cp\s+\S*?:(\S+?)/conf:` |

`runbroker.sh` 的启动命令包含 `-cp .:<home>/bin/../conf:<home>/lib/*`，正则从 `conf` 前反推安装目录，
引擎再做 `bin/..` 归一化。Namesrv 地址优先读环境变量 `NAMESRV_ADDR`，其次 `<home>/conf/broker-local.conf`、`broker.conf` 的
`namesrvAddr`，最后回落到 `127.0.0.1:9876`。

## 模型

| order | code | 说明 | 数据来源 |
| --- | --- | --- | --- |
| 0 | `dashboard` | 运行状态、集群、Broker 数、主题数、业务消费组数、TPS、磁盘使用率 | 快照 |
| 1 | `jvm` | 堆/非堆、线程、GC、CPU、运行时长 | 本地 attach |
| 2 | `system` | PID、RSS、JVM 参数、系统 CPU/内存、文件句柄 | 本地 attach |
| 3 | `brokers` | Broker 地址、版本、收发 TPS、磁盘、运行时长、主从等待 | 快照 |
| 4 | `topics` | 主题的收发 TPS、24 小时消息量、消息量、消费组 | 快照 |
| 5 | `queues` | 主题各队列的最小/最大偏移、消息数、最后写入时间 | 快照 |

内部主题（`%RETRY%`、`%DLQ%`、`RMQ_SYS_*`、`SCHEDULE_TOPIC_XXXX`、`TBW102` 等）以及集群名、
Broker 名不出现在业务列表中。主题页不展示“请求耗时”——RocketMQ 4.x 没有 Kafka 那种按请求类型
暴露的累计次数/P99 指标；Broker 收发 TPS 在首页与 Broker 列表展示。

## 构建

```bash
mvn -pl apps/qingzhou-app-rocketmq -am -DskipTests -Dmaven.test.skip=true package
```

产物 `apps/qingzhou-app-rocketmq/target/qingzhou-app-rocketmq-1.0.0-SNAPSHOT.jar`。
`rocketmq-tools` 依赖为 `provided`：应用 jar 只包含快照 helper，运行时由安装目录 `lib/*` 提供
RocketMQ 类库，不需要把 20MB 依赖打进应用。

## 演示数据

安装目录的脚本：`<ROCKETMQ_HOME>/scripts/rocketmq-demo-data.sh`，说明见
`<ROCKETMQ_HOME>/scripts/使用说明.md`。默认创建 `qz-demo-orders/payments/events/audit`
四个主题（4 队列、每主题 5000 条），并用 `qz-demo-viewer` 消费，生成主题、队列与消费组数据。
