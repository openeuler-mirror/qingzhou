package qingzhou.monitor;

import qingzhou.common.HansHant;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 指标展示文案的集中维护：第一层按 provider id 分组，第二层以指标 name 为键，与 Metric#name 一一对应；
 * 每个指标的显示名称与描述由 MetricText 承载，简体为默认，en 覆盖缺省时回退简体，zh_Hant 由简体逐字转换；
 * 动态指标（monitor_value、tool_*）不在此表，由前端按 field_name/field/名称回退。
 */
public final class MetricTextRegistry {
    // provider id -> 该来源的指标文案集合
    private static final Map<String, ProviderText> TEXTS = build();

    private MetricTextRegistry() {
    }

    /**
     * 取显示名称；未维护时返回空串，未提供对应语言时回退简体。
     */
    public static String findTitle(String providerId, String name, String lang) {
        MetricText text = findMetricText(providerId, name);
        if (text == null) return "";
        return select(text.title, text.enTitle, lang);
    }

    /**
     * 取描述；未维护时返回空串，未提供对应语言时回退简体。
     */
    public static String findHelp(String providerId, String name, String lang) {
        MetricText text = findMetricText(providerId, name);
        if (text == null) return "";
        return select(text.help, text.enHelp, lang);
    }

    // 语言选择只在此处判定：en 缺文案时回退简体，zh_Hant 由简体逐字转换
    private static String select(String hans, String en, String lang) {
        if ("en".equals(lang)) return en.isEmpty() ? hans : en;
        if ("zh_Hant".equals(lang)) return HansHant.toHant(hans);
        return hans;
    }

    private static MetricText findMetricText(String providerId, String name) {
        ProviderText provider = TEXTS.get(providerId);
        return provider == null ? null : provider.metricTextMap.get(name);
    }

    /**
     * 全部 provider 的显示名称，供历史接口一次下发。
     */
    public static Map<String, String> providerTitles(String lang) {
        Map<String, String> titles = new LinkedHashMap<>();
        for (Map.Entry<String, ProviderText> entry : TEXTS.entrySet()) {
            ProviderText provider = entry.getValue();
            titles.put(entry.getKey(), select(provider.title, provider.enTitle, lang));
        }
        return titles;
    }

    private static Map<String, ProviderText> build() {
        Map<String, ProviderText> texts = new LinkedHashMap<>();
        put(texts, "http", "HTTP 服务", "HTTP Server",
                new MetricText("active_connections", "活动连接数", "当前已打开的 TCP 连接数", "Active Connections", "TCP connections currently open"),
                new MetricText("inflight_requests", "在途请求数", "当前持有并发许可的请求数", "Inflight Requests", "Requests currently holding a concurrency permit"),
                new MetricText("inflight_streams", "在途流式上传数", "当前持有并发许可的流式上传数", "Inflight Streams", "Streaming uploads currently holding a concurrency permit"),
                new MetricText("reserved_bytes", "已预留请求体字节数", "当前为抵扣内存配额而预留的请求体总字节数", "Reserved Bytes", "Aggregated request-body bytes currently reserved against the memory quota"),
                new MetricText("tracked_sources", "跟踪来源数", "当前被按来源限流器跟踪的远端主机数", "Tracked Sources", "Remote hosts currently tracked by the per-source limiter"),
                new MetricText("routes", "已注册路由数", "当前已注册的 HTTP 路由数", "Routes", "HTTP routes currently registered"),
                new MetricText("revoked_tokens", "已吊销令牌数", "已吊销但尚未过期的 Bearer 令牌数", "Revoked Tokens", "Bearer tokens revoked but not yet expired"),
                new MetricText("locked_sources", "锁定来源数", "认证失败后当前被锁定的远端主机数", "Locked Sources", "Remote hosts currently locked out after authentication failures"),
                new MetricText("locked_login_keys", "锁定登录密钥数", "凭证失败后当前被锁定的登录密钥数", "Locked Login Keys", "Login keys currently locked out after credential failures"),
                new MetricText("connections_rejected_total", "连接拒绝总数", "因超过最大连接数而关闭的 TCP 连接总数", "Connections Rejected Total", "TCP connections closed because max_connections was exceeded"),
                new MetricText("rejected_total", "请求拒绝总数", "进入处理器前被拒绝的请求数，按原因", "Rejected Total", "Requests rejected before the handler, by reason"),
                new MetricText("auth_failures_total", "认证失败总数", "认证失败次数，按阶段", "Auth Failures Total", "Authentication failures, by stage"));

        put(texts, "crypto", "加解密", "Crypto",
                new MetricText("decrypt_fallbacks_total", "解密回退总数", "解密失败后按原文使用的密文数量", "Decrypt Fallbacks Total", "Ciphertexts that failed to decrypt and were used as raw values"));

        put(texts, "llm", "大模型", "LLM",
                new MetricText("requests_total", "LLM 请求总数", "已发送的 LLM HTTP 请求数，含重试", "Requests Total", "LLM HTTP requests sent, retries included"),
                new MetricText("retries_total", "LLM 重试总数", "可重试失败后重新发送的 LLM 请求数", "Retries Total", "LLM requests re-sent after a retryable failure"),
                new MetricText("stream_interruptions_total", "流式中断总数", "未完成即被中断的流式响应数", "Stream Interruptions Total", "Streaming responses interrupted before completion"),
                new MetricText("tokens_total", "Token 总数", "流式 LLM 调用消耗的 Token 数，按提示词与补全", "Tokens Total", "Tokens consumed by streaming LLM calls, split by prompt and completion"),
                new MetricText("tool_iterations_total", "工具迭代轮数", "返回工具调用并触发下一轮的模型轮次", "Tool Iterations Total", "Model rounds that returned tool calls and forced another round"),
                new MetricText("tool_calls_total", "工具调用总数", "代模型执行的工具调用次数", "Tool Calls Total", "Tool calls executed on behalf of the model"),
                new MetricText("stream_parse_failures_total", "流解析失败总数", "无法解析而被跳过的流分片数", "Stream Parse Failures Total", "Stream chunks that could not be parsed and were skipped"),
                new MetricText("failures_total", "LLM 失败总数", "以失败告终的 LLM 请求数，按状态码或错误类型", "Failures Total", "LLM requests that ended in failure, by status code or error kind"),
                new MetricText("truncations_total", "文本截断总数", "发送给或展示给客户端前被截断的文本数，按类型", "Truncations Total", "Texts truncated before being sent to or shown to the client, by kind"));

        put(texts, "jdbc", "数据库连接池", "JDBC Pool",
                new MetricText("pool_active", "活跃连接数", "当前从连接池借出的连接数", "Pool Active", "Connections currently borrowed from the pool"),
                new MetricText("pool_idle", "空闲连接数", "连接池当前持有的空闲连接数", "Pool Idle", "Idle connections currently held by the pool"),
                new MetricText("pool_waiters", "等待连接线程数", "等待借用连接的线程数", "Pool Waiters", "Threads waiting to borrow a connection"),
                new MetricText("pool_size", "连接池连接数", "连接池当前跟踪的连接数", "Pool Size", "Connections currently tracked by the pool"));

        put(texts, "store", "存储", "Store",
                new MetricText("entries", "存储键数", "存储当前持有的键数，按后端", "Entries", "Keys currently held by the store, by backend"),
                new MetricText("instances", "存储实例数", "本进程创建的存储实例数，按后端", "Instances", "Store instances created in this process, by backend"),
                new MetricText("temp_files", "临时文件数", "文件存储上被中断的原子写入遗留的文件数", "Temp Files", "Files left behind by interrupted atomic writes on file stores"),
                new MetricText("scan_failures_total", "扫描失败总数", "本轮抓取中无法列出的文件存储目录数", "Scan Failures Total", "File store directories that could not be listed for this scrape"),
                new MetricText("sweep_failures_total", "清理失败总数", "文件存储 TTL 清理任务失败的次数，非零说明过期清理可能已停摆", "Sweep Failures Total", "Failed file-store TTL sweeps; non-zero means expired-file cleanup may have stalled"));

        put(texts, "mcp", "MCP 服务", "MCP Server",
                new MetricText("worker_active", "活跃工作线程数", "当前正在执行工具调用的工作线程数", "Worker Active", "Worker threads currently executing tool calls"),
                new MetricText("worker_queue_size", "工作队列长度", "在工作队列中等待的工具请求数", "Worker Queue Size", "Tool requests waiting in the worker queue"),
                new MetricText("worker_completed_total", "已完成请求总数", "工作线程池完成的工具请求数", "Worker Completed Total", "Tool requests completed by the worker pool"),
                new MetricText("requests_rejected_total", "请求拒绝总数", "因工作线程池已满被拒绝的请求数", "Requests Rejected Total", "Requests rejected because the worker pool was full"),
                new MetricText("requests_expired_total", "请求过期总数", "在工作队列等待超时的请求数", "Requests Expired Total", "Requests that waited in the worker queue beyond the queue timeout"),
                new MetricText("tools_registered", "已注册工具数", "当前已注册的 MCP 工具数", "Tools Registered", "MCP tools currently registered"),
                new MetricText("tool_calls_total", "工具调用总数", "通过 MCP 收到的工具调用次数", "Tool Calls Total", "Tool calls received over MCP"),
                new MetricText("tool_forbidden_total", "工具拒绝调用总数", "被授权链拒绝的工具调用次数", "Tool Forbidden Total", "Tool calls denied by the authorization chain"),
                new MetricText("tool_failures_total", "工具失败总数", "工具内部执行失败的工具调用次数", "Tool Failures Total", "Tool calls that failed inside the tool"));

        put(texts, "ai_skill", "AI 技能包", "AI Skill",
                new MetricText("packages", "技能包数量", "从 conf/skills 目录注册的技能包数量", "Packages", "Skill packages registered from the conf/skills directory"));

        put(texts, "ai_mcp_connector", "MCP 技能连接器", "MCP Skill Connector",
                new MetricText("servers_registered", "已注册服务器数", "以技能方式注册的 MCP 服务器数", "Servers Registered", "MCP servers registered as skills"),
                new MetricText("tools_cached", "缓存工具数", "各服务器缓存中持有的 MCP 工具数", "Tools Cached", "MCP tools held in the per-server cache"),
                new MetricText("requests_total", "请求总数", "发送到 MCP 服务器的 JSON-RPC 请求数", "Requests Total", "JSON-RPC requests sent to MCP servers"),
                new MetricText("session_reconnects_total", "会话重连总数", "服务器断开后重新建立的 MCP 会话数", "Session Reconnects Total", "MCP sessions that were re-established after the server dropped them"),
                new MetricText("failures_total", "失败总数", "失败的 MCP 连接器操作数，按原因", "Failures Total", "MCP connector operations that failed, by reason"));

        put(texts, "ai_memory", "AI 记忆", "AI Memory",
                new MetricText("conversations_active", "活跃会话数", "索引跟踪的活跃会话数", "Conversations Active", "Active conversations tracked by the index"),
                new MetricText("conversations_archived", "已归档会话数", "索引跟踪的已归档会话数", "Conversations Archived", "Archived conversations tracked by the index"),
                new MetricText("conversation_users", "会话用户数", "当前拥有活跃会话的用户数", "Conversation Users", "Users currently owning active conversations"),
                new MetricText("store_bytes", "会话存储字节数", "会话记录的总字节数", "Store Bytes", "Total bytes of the conversation records"),
                new MetricText("persist_failures_total", "持久化失败总数", "被会话存储拒绝的维护写入数", "Persist Failures Total", "Maintenance writes rejected by the conversation store"),
                new MetricText("parse_failures_total", "解析失败总数", "因无法解析而跳过的会话记录数", "Parse Failures Total", "Conversation records skipped because they could not be parsed"),
                new MetricText("compaction_queue", "压缩队列长度", "在单压缩线程后等待的压缩任务数", "Compaction Queue", "Compaction tasks waiting behind the single compactor thread"),
                new MetricText("compaction_pending", "待压缩会话数", "当前标记为等待压缩的会话数", "Compaction Pending", "Conversations currently marked as waiting for compaction"),
                new MetricText("compaction_dropped_total", "压缩丢弃总数", "因队列已满被丢弃的压缩任务数", "Compaction Dropped Total", "Compaction tasks dropped because the queue was full"),
                new MetricText("hard_truncations_total", "硬截断总数", "因压缩滞后被截断到硬消息上限的会话数", "Hard Truncations Total", "Conversations truncated to the hard message limit because compaction lagged"),
                new MetricText("quota_archived_total", "配额归档总数", "为收敛内存配额而归档的会话数", "Quota Archived Total", "Conversations archived to converge the memory quota"),
                new MetricText("quota_deleted_total", "配额删除总数", "为收敛内存配额而删除的会话数", "Quota Deleted Total", "Conversations deleted to converge the memory quota"));

        put(texts, "ai_chat", "AI 对话", "AI Chat",
                new MetricText("streams_active", "活跃流式会话数", "当前向客户端流式输出的聊天会话数", "Streams Active", "Chat sessions currently streaming to a client"),
                new MetricText("timeouts_total", "超时总数", "被看门狗终止的聊天会话数", "Timeouts Total", "Chat sessions terminated by the watchdog"),
                new MetricText("client_disconnects_total", "客户端断开总数", "因客户端离开而中止的聊天会话数", "Client Disconnects Total", "Chat sessions aborted because the client went away"),
                new MetricText("watchdog_tasks", "看门狗任务数", "在共享调度器上注册的看门狗任务数", "Watchdog Tasks", "Watchdog tasks registered on the shared scheduler"));

        put(texts, "jvm", "平台 JVM", "Platform JVM",
                new MetricText("memory_heap_used_bytes", "堆内存已使用", "当前已使用的堆内存（字节）", "Memory Heap Used Bytes", "Heap memory currently used in bytes"),
                new MetricText("memory_heap_max_bytes", "堆内存上限", "堆内存上限（字节），未定义时无此值", "Memory Heap Max Bytes", "Maximum heap memory in bytes, absent when undefined"),
                new MetricText("memory_heap_committed_bytes", "堆内存已提交", "已提交给 JVM 的堆内存（字节）", "Memory Heap Committed Bytes", "Heap memory committed to the JVM in bytes"),
                new MetricText("memory_non_heap_used_bytes", "非堆内存已使用", "当前已使用的非堆内存（字节）", "Memory Non Heap Used Bytes", "Non-heap memory currently used in bytes"),
                new MetricText("threads_live", "存活线程数", "存活线程数", "Threads Live", "Live thread count"),
                new MetricText("threads_daemon", "守护线程数", "存活的守护线程数", "Threads Daemon", "Live daemon thread count"),
                new MetricText("threads_peak", "线程数峰值", "JVM 启动以来的存活线程数峰值", "Threads Peak", "Peak live thread count since JVM start"),
                new MetricText("classes_loaded_total", "已加载类总数", "JVM 启动以来加载的类总数", "Classes Loaded Total", "Total number of classes loaded since JVM start"),
                new MetricText("gc_collection_total", "GC 次数", "该收集器的垃圾回收总次数", "Gc Collection Total", "Total garbage collection count of the collector"),
                new MetricText("gc_time_seconds_total", "GC 耗时", "该收集器的垃圾回收总耗时（秒）", "Gc Time Seconds Total", "Total garbage collection time in seconds of the collector"),
                new MetricText("uptime_seconds", "JVM 运行时长", "JVM 运行时长（秒）", "Uptime Seconds", "JVM uptime in seconds"));

        put(texts, "os", "操作系统", "Operating System",
                new MetricText("cpu_count", "逻辑核数", "JVM 可见的逻辑核数", "Cpu Count", "Logical processors visible to the JVM"),
                new MetricText("load_average_1m", "1 分钟平均负载", "最近 1 分钟的系统平均负载，非 Unix 平台无此值", "Load Average 1m", "System load average over the last minute, absent on non-Unix platforms"),
                new MetricText("cpu_usage_percent", "系统 CPU 使用率", "整机 CPU 使用率（百分比），取不到时无此值", "Cpu Usage Percent", "System-wide CPU usage in percent, absent when unavailable"),
                new MetricText("process_cpu_usage_percent", "进程 CPU 使用率", "本进程 CPU 使用率（百分比，以单核为 100%）", "Process Cpu Usage Percent", "CPU usage of this process in percent, one core equals 100%"),
                new MetricText("process_cpu_seconds_total", "进程 CPU 累计时间", "本进程自启动以来消耗的 CPU 时间（秒）", "Process Cpu Seconds Total", "CPU time consumed by this process since start, in seconds"),
                new MetricText("memory_total_bytes", "物理内存总量", "操作系统物理内存总量（字节）", "Memory Total Bytes", "Total physical memory of the operating system in bytes"),
                new MetricText("memory_free_bytes", "物理内存空闲", "操作系统当前未被占用的物理内存（字节），不含可回收缓存", "Memory Free Bytes", "Physical memory not in use in bytes, excluding reclaimable cache"),
                new MetricText("memory_available_bytes", "物理内存可用", "计入可回收缓存后可分配给新进程的物理内存（字节），仅 Linux 平台有值", "Memory Available Bytes", "Physical memory available to new processes including reclaimable cache, Linux only"),
                new MetricText("memory_used_bytes", "物理内存已用", "物理内存总量减可用容量（字节），可回收缓存不计入已用", "Memory Used Bytes", "Total physical memory minus available bytes; reclaimable cache is not counted as used"),
                new MetricText("swap_total_bytes", "交换区总量", "交换区总量（字节），未启用交换区时无此值", "Swap Total Bytes", "Total swap space in bytes, absent when swap is not configured"),
                new MetricText("swap_free_bytes", "交换区空闲", "交换区当前空闲量（字节）", "Swap Free Bytes", "Free swap space in bytes"),
                new MetricText("swap_used_bytes", "交换区已用", "交换区已使用量（字节），持续增长说明物理内存承压", "Swap Used Bytes", "Swap space in use in bytes; steady growth means physical memory pressure"),
                new MetricText("disk_total_bytes", "磁盘容量", "该挂载点的文件系统总容量（字节），按设备、挂载点、文件系统标签区分", "Disk Total Bytes", "Total capacity of the file system at this mount point in bytes, labelled by device, mount and file system"),
                new MetricText("disk_usable_bytes", "磁盘可用容量", "该挂载点对当前进程可用的容量（字节），不含 root 预留", "Disk Usable Bytes", "Capacity available to this process at this mount point in bytes, excluding root-reserved space"),
                new MetricText("disk_used_bytes", "磁盘已用容量", "总容量减可用容量（字节），与 df 的 Use% 同口径", "Disk Used Bytes", "Total minus usable capacity in bytes, same basis as df Use%"),
                new MetricText("network_receive_bytes_total", "网卡接收字节总数", "该网卡自启动以来接收的字节数，仅 Linux 平台有值", "Network Receive Bytes Total", "Bytes received by the interface since boot, Linux only"),
                new MetricText("network_transmit_bytes_total", "网卡发送字节总数", "该网卡自启动以来发送的字节数，仅 Linux 平台有值", "Network Transmit Bytes Total", "Bytes transmitted by the interface since boot, Linux only"),
                new MetricText("process_open_fds", "已打开文件描述符数", "本进程当前打开的文件描述符数，仅 Unix 平台有值", "Process Open Fds", "File descriptors currently open by this process, Unix only"),
                new MetricText("process_max_fds", "文件描述符上限", "本进程可打开的文件描述符上限，仅 Unix 平台有值", "Process Max Fds", "Upper limit of file descriptors for this process, Unix only"));

        put(texts, "agent", "实例代理", "Instance Agent",
                new MetricText("centers", "注册中心数", "该 Agent 配置的注册中心数", "Centers", "Registry centers configured for this agent"),
                new MetricText("reregistrations_total", "重新注册总数", "本地实例指纹变化触发的完整注册次数", "Reregistrations Total", "Full registrations triggered because the local instance fingerprint changed"),
                new MetricText("cipher_rebuilds_total", "密钥重建总数", "实例密钥变化触发的按实例密钥重建次数", "Cipher Rebuilds Total", "Per-instance ciphers rebuilt because the instance secret changed"),
                new MetricText("invoke_total", "调用总数", "该 Agent 处理的调用请求数", "Invoke Total", "Invoke requests handled by this agent"),
                new MetricText("invoke_failures_total", "调用失败总数", "在应用内部失败的调用请求数", "Invoke Failures Total", "Invoke requests that failed inside the application"),
                new MetricText("envelope_errors_total", "报文错误总数", "解密前后被拒绝的 Agent 端点请求数，按类型", "Envelope Errors Total", "Agent endpoint requests rejected before or after decryption, by kind"),
                new MetricText("registered", "已注册状态", "本实例当前是否已注册到至少一个注册中心", "Registered", "Whether this instance is currently registered with at least one registry center"),
                new MetricText("heartbeat_total", "心跳总数", "已发送的心跳数，按结果", "Heartbeat Total", "Heartbeats sent, by result"),
                new MetricText("heartbeat_failures_total", "心跳失败总数", "失败的心跳数，按原因", "Heartbeat Failures Total", "Heartbeats that failed, by reason"),
                new MetricText("upload_pending_dirs", "待处理上传目录数", "当前持有临时文件的上传目录数", "Upload Pending Dirs", "Upload directories currently holding temp files"),
                new MetricText("upload_pending_bytes", "待处理上传字节数", "待处理上传当前预留的字节数", "Upload Pending Bytes", "Bytes currently reserved by pending uploads"),
                new MetricText("upload_reserved_keys", "已预留配额目录数", "当前持有预留字节配额的上传目录数", "Upload Reserved Keys", "Upload directories currently holding a reserved byte quota"),
                new MetricText("upload_released_total", "上传释放总数", "业务使用后释放的上传目录数", "Upload Released Total", "Upload directories released after business use"),
                new MetricText("upload_expired_cleaned_total", "过期上传清理总数", "TTL 清理器移除的过期上传目录数", "Upload Expired Cleaned Total", "Expired upload directories removed by the TTL cleaner"),
                new MetricText("upload_rejected_total", "上传拒绝总数", "被拒绝的上传分片数，按原因", "Upload Rejected Total", "Upload chunks rejected, by reason"));

        put(texts, "remote", "远程实例", "Remote Instance",
                new MetricText("remote_metrics_age_seconds", "远程数据年龄", "距上次汇总发布远端指标快照的秒数", "Remote Metrics Age Seconds", "Seconds since the remote metric snapshot was last published"),
                new MetricText("remote_metrics_errors_total", "远程拉取错误总数", "失败的远程实例指标采集数", "Remote Metrics Errors Total", "Remote instance metric collections that failed"));

        put(texts, "app", "应用监控", "App Monitor",
                new MetricText("monitor_targets", "监控目标数", "本轮抓取到的本地应用监控目标数", "Monitor Targets", "Local application monitoring targets fetched in this scrape"),
                new MetricText("monitor_errors_total", "监控错误总数", "失败的监控采集数，按阶段", "Monitor Errors Total", "Monitoring collections that failed, by stage"),
                new MetricText("monitor_target_failures", "目标失败次数", "各目标连续失败的监控采集次数", "Monitor Target Failures", "Consecutive failed monitoring collections, by target"),
                new MetricText("monitor_age_seconds", "监控数据年龄", "距上次发布本地应用监控快照的秒数", "Monitor Age Seconds", "Seconds since the local application monitoring snapshot was last published"),
                new MetricText("monitor_collect_timeouts_total", "监控采集超时总数", "超出单轮预算未完成而放弃的监控采集数", "Monitor Collect Timeouts Total", "Monitoring collections abandoned because they exceeded the round budget"));

        put(texts, "registry", "注册中心", "Registry",
                new MetricText("remote_instances", "远程实例数", "当前已注册的远程实例数", "Remote Instances", "Remote instances currently registered"),
                new MetricText("local_apps", "本地应用数", "本实例中注册的应用数", "Local Apps", "Applications registered in this instance"),
                new MetricText("register_total", "注册总数", "处理的实例注册数，按类型", "Register Total", "Instance registrations handled, by type"),
                new MetricText("instances_expired_total", "实例过期总数", "因心跳超时被逐出的远程实例数", "Instances Expired Total", "Remote instances evicted because their heartbeat timed out"),
                new MetricText("remote_instances_stale", "过期远程实例数", "最后心跳已超过配置超时的远程实例数", "Remote Instances Stale", "Remote instances whose last heartbeat already exceeds the configured timeout"),
                new MetricText("health_check_age_seconds", "健康检查间隔", "距上次完成的远程实例健康检查轮次的秒数", "Health Check Age Seconds", "Seconds since the last completed remote-instance health check round"),
                new MetricText("health_check_round_millis", "健康检查耗时", "上次远程实例健康检查轮次的耗时", "Health Check Round Millis", "Duration of the last remote-instance health check round"),
                new MetricText("register_rejected_total", "注册拒绝总数", "被拒绝的注册数，按原因", "Register Rejected Total", "Registrations rejected, by reason"),
                new MetricText("invoke_temp_files", "调用临时文件数", "调用上传临时目录中遗留的文件数", "Invoke Temp Files", "Files left in the invoke upload temp directory"),
                new MetricText("invoke_expired_cleaned_total", "过期调用清理总数", "TTL 清理器移除的过期调用上传文件数", "Invoke Expired Cleaned Total", "Expired invoke upload files removed by the TTL cleaner"),
                new MetricText("invoke_rejected_total", "调用拒绝总数", "进入应用前被拒绝的调用请求数", "Invoke Rejected Total", "Invoke requests rejected before the application"));

        put(texts, "shell", "命令终端", "WebShell",
                new MetricText("shell_requests_total", "终端请求总数", "实例中心只读命令终端的请求数，按结果（ok/denied/rejected/error）", "Shell Requests Total", "Requests to the instance-center read-only terminal, by result (ok/denied/rejected/error)"),
                new MetricText("shell_exec_total", "命令执行总数", "只读命令的执行数，按结果（ok/timeout/not_found/error）", "Shell Exec Total", "Read-only command executions, by result (ok/timeout/not_found/error)"),
                new MetricText("shell_busy_total", "执行器繁忙总数", "因并发许可耗尽而被拒绝的只读命令执行数", "Shell Busy Total", "Read-only command executions rejected because the concurrency permits were exhausted"));

        return texts;
    }

    private static void put(Map<String, ProviderText> texts, String providerId,
                            String title, String enTitle, MetricText... metricTexts) {
        Map<String, MetricText> metricTextMap = texts.computeIfAbsent(providerId, key -> new ProviderText(title, enTitle)).metricTextMap;
        for (MetricText text : metricTexts) {
            metricTextMap.put(text.name, text);
        }
    }

    /**
     * 单个来源的指标文案集合，含来源显示名称并按指标 name 索引。
     */
    private static final class ProviderText {
        final String title;
        final String enTitle;
        final Map<String, MetricText> metricTextMap = new LinkedHashMap<>();

        ProviderText(String title, String enTitle) {
            this.title = title;
            this.enTitle = enTitle;
        }
    }

    /**
     * 单个指标的展示文案；name 与 Metric#name 对应。
     */
    private static final class MetricText {
        final String name;
        final String title;
        final String help;
        final String enTitle;
        final String enHelp;

        MetricText(String name, String title, String help, String enTitle, String enHelp) {
            this.name = name;
            this.title = title;
            this.help = help;
            this.enTitle = enTitle;
            this.enHelp = enHelp;
        }
    }
}
