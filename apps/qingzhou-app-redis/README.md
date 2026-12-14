# Qingzhou App Redis

Redis 日常运维管理控制台，自动探测本机 Redis 进程，并识别单机（standalone）、主从（replication）、哨兵（sentinel）、集群（cluster）四种部署形态，按形态展示与裁剪功能。

## 自动探测

Redis 应用为**探测型**：不再通过 `qingzhou.properties` 手工配置实例，实例列表完全由本机进程自动探测驱动。

- 轻舟启动后扫描本机 `redis-server` / `redis-sentinel` 进程；
- 从 conf 文件或命令行解析端口、密码等连接信息；
- 通过 RESP 指纹（PING + INFO）确认是真实 Redis 后，识别其部署形态与角色；
- 实例在「实例管理」页面只读展示，支持切换当前实例。

探测每 30 秒刷新一次；实例上下线、主从切换会自动更新列表。旧的手工配置项 `app~qingzhou-app-redis.{序号}.*` 已废弃，升级后将被忽略。

## 部署形态识别

| 形态 | 识别依据 | 实例呈现 |
|------|----------|----------|
| 单机 | `INFO server` 的 `redis_mode=standalone`，且无复制关系 | 一个实例 |
| 主从 | `INFO replication` 的 `role=master/replica` | 主、从各一个实例，标注角色与主从关联 |
| 哨兵 | `redis_mode=sentinel` + `SENTINEL masters` | 每个被监控 master 一个「哨兵监控」实例（数据连接走 JedisSentinelPool，failover 自动跟主） |
| 集群 | `redis_mode=cluster` + `CLUSTER NODES` | 同一集群聚合为一个实例（含远程节点） |

「拓扑视图」按当前实例形态展示拓扑：单机单节点、主从复制链、哨兵监控关系、集群分片-槽-节点；「概览」按形态补充指标：主从/哨兵显示复制组（角色 / 从节点数 / 复制延迟 / 偏移量），集群显示集群组（集群状态 / 节点数 / 主分片数 / 槽覆盖），单机不显示这两组。「诊断分析」在复制/集群形态下增加：主从链路断开、复制延迟、主节点无可用从节点、集群状态异常、存在不可用槽位等形态特有诊断项。「监控告警」新增可配置指标：`redis.repl_lag`、`redis.connected_slaves`、`redis.cluster_known_nodes`、`redis.cluster_slots_ok_ratio`。「宿主环境」在当前实例为本机 Redis 进程时显示其 CPU 使用率与常驻内存（RSS），远程节点不采集。

## 凭据与安全

- 连接密码从 conf 的 `requirepass` / 命令行 `--requirepass` / 哨兵的 `sentinel auth-pass` 读取；
- 探测到但无法自动读取密码的实例，可在「凭据管理」页补填主机/端口/密码，保存后立即重新探测，补填凭据优先于 conf/命令行解析结果；
- 密码以明文存储于探测结果；需要加密时可在后续版本补充（`ENC:`Base64 机制保留）；
- 探测实例默认 `envType=test`：写操作需二次确认，production 下危险操作禁止执行；
- 从节点（replica）写操作受 Redis 自身 `replica-read-only` 限制，不会被误写。

## 边界（探测不到的情况）

改名二进制、PATH 相对路径启动且无 `REDIS_HOME`、容器化、unixsocket-only / `port 0`、TLS-only 的实例本机无法探测，属声明边界，不会误报为 Redis。

## 常见问题

**Q: 页面提示"请先切换到一个 Redis 实例"？**

A: 说明本机未探测到运行中的 Redis，或探测到的实例因密码/端口不明无法连接。请确认本机 `redis-server` 进程在运行，并在「实例管理」页查看状态为「待补凭据」的实例。

**Q: 连接提示密码错误？**

A: 探测从 conf / 命令行读取密码；若 conf 不可读（权限不足）或密码写在别处，实例会标记「待补凭据」，当前版本需确保 conf 可读后重新探测。
