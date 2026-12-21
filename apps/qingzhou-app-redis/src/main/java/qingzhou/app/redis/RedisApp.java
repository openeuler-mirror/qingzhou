package qingzhou.app.redis;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.Request;
import qingzhou.api.Response;
import qingzhou.api.annotations.App;
import qingzhou.api.annotations.I18n;
import qingzhou.api.annotations.Menu;
import qingzhou.app.redis.alert.AlertEngine;
import qingzhou.app.redis.collector.CollectorScheduler;
import qingzhou.app.redis.collector.InstanceCollector;
import qingzhou.app.redis.collector.MachineCollector;
import qingzhou.app.redis.diagnosis.DiagnosticEngine;
import qingzhou.app.redis.prober.RedisProber;
import qingzhou.app.redis.service.MemoryAnalysis;
import qingzhou.app.redis.store.AlertStore;
import qingzhou.app.redis.store.AsyncTaskStore;
import qingzhou.app.redis.store.ConfigTemplateStore;
import qingzhou.app.redis.store.AuditStore;
import qingzhou.app.redis.store.DiagnosisStore;
import qingzhou.app.redis.store.MetricsStore;
import qingzhou.app.redis.store.model.AuditEntry;
import qingzhou.app.redis.util.AsyncTaskExecutor;
import qingzhou.app.redis.util.CryptoUtil;
import qingzhou.app.redis.util.RedisUtil;
import qingzhou.json.Json;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Menu(name = {"监控中心", "en:Monitoring"}, code = "redis-monitor", icon = "Monitor", order = 1)
@Menu(name = {"数据管理", "en:Data Management"}, code = "redis-data", icon = "Connection", order = 2)
@Menu(name = {"运维管理", "en:Operations"}, code = "redis-ops", icon = "Operation", order = 3)
@Menu(name = {"安全中心", "en:Security"}, code = "redis-security", icon = "Lock", order = 4)

@I18n(name = {"Key 数量分布", "en:Key Count Distribution"}, code = "KeyCount")
@I18n(name = {"内存分布", "en:Memory Distribution"}, code = "MemoryDist")

@App(code = "redis", icon = "/logo.png",
        labels = "缓存",
        roles = "admin,operator,viewer",
        name = {"Redis管理", "en:Redis Manager"},
        info = {"Redis日常运维管理控制台，自动探测本机 Redis 并识别单机/主从/哨兵/集群形态。",
                "en:Redis management console, auto-detects local Redis and recognizes standalone/replication/sentinel/cluster."})
public class RedisApp implements QingzhouApp {

    // 切换连接时同时发布名称和访问对象，采集侧不参与持有网络操作的实例切换锁。
    private static volatile Selection selected = Selection.NONE;

    private static final class Selection {
        static final Selection NONE = new Selection(null, null);
        final String id;
        final RedisUtil util;

        Selection(String id, RedisUtil util) {
            this.id = id;
            this.util = util;
        }
    }

    private static volatile Map<String, Map<String, String>> instances = new ConcurrentHashMap<>();
    private static volatile AppContext appContext;
    private static volatile RedisProber redisProber;

    private static volatile MetricsStore metricsStore;
    private static volatile AuditStore auditStore;
    private static volatile AlertStore alertStore;
    private static volatile DiagnosisStore diagnosisStore;
    private static volatile AsyncTaskStore asyncTaskStore;
    private static volatile ConfigTemplateStore configTemplateStore;

    private static final String ENCRYPTED_PREFIX = "ENC:";

    private static volatile CryptoUtil cryptoUtil;

    // 危险操作服务端一次性确认令牌：60s 有效，绑定模型+动作+对象，消费即失效
    private static final long CHALLENGE_TTL_MS = 60_000L;
    private static final Map<String, Challenge> challenges = new ConcurrentHashMap<>();

    // 补填凭据：key = host:port，value = 明文密码；探测时优先于 conf/命令行解析结果
    private static final Map<String, String> credentials = new ConcurrentHashMap<>();

    private static final Set<String> NO_REDIS_NEEDED_MODELS = new HashSet<>(Arrays.asList(
            "redisInstance", "appStatistics",
            "monitorAlert", "problemDiagnosis", "appAudit", "hostEnvironment", "redisCredential",
            "asyncTask", "configTemplate"
    ));

    public static String getEncryptedPrefix() {
        return ENCRYPTED_PREFIX;
    }

    @Override
    public void start(AppContext appContext) throws Exception {
        RedisApp.appContext = appContext;

        initStores(appContext);
        cryptoUtil = new CryptoUtil(new File(appContext.getRoot(), "data/qingzhou-app-redis/.key"));
        loadCredentials();

        // 实例列表完全由探测驱动：首次同步探测一次，后续由调度器周期刷新
        redisProber = new RedisProber(appContext, credentials);
        refreshInstances();

        appContext.addActionFilter((request, chain) -> {
            String model = request.getModel();
            if (model != null && NO_REDIS_NEEDED_MODELS.contains(model)) {
                chain.doFilter();
                return;
            }
            RedisUtil util = selected.util;
            if (util == null || !util.isConnected()) {
                request.getResponse()
                        .success(false)
                        .message("请先切换到一个 Redis 实例");
                return;
            }
            chain.doFilter();
        });

        // 危险操作强确认：delete 等动作先下发一次性挑战令牌，前端确认后携带令牌重发，服务端消费校验
        appContext.addActionFilter((request, chain) -> {
            if (!isDangerousAction(request.getAction())) {
                chain.doFilter();
                return;
            }
            String model = request.getModel();
            String action = request.getAction();
            String id = request.getId();
            String confirm = request.getParameter("_confirm");
            if (confirm == null || confirm.isEmpty()) {
                String challenge = issueChallenge(model, action, id, request.getPrincipal());
                request.getResponse()
                        .success(false)
                        .message("该操作不可恢复，请再次确认是否执行")
                        .messageLevel(Response.MessageLevel.warn)
                        .data(challenge);
                return;
            }
            if (!consumeChallenge(confirm, model, action, id, request.getPrincipal())) {
                request.getResponse()
                        .success(false)
                        .message("确认令牌无效或已过期，请重新操作")
                        .messageLevel(Response.MessageLevel.error);
                return;
            }
            chain.doFilter();
        });

        // 切换实例失败是预期内的业务结果（连不上、不可达）：转成业务响应把原因带给前端；
        // 抛异常在远端实例上只会退化成通用的 remote request failed [500]。须排在审计拦截器之前，失败仍照常入审计
        appContext.addActionFilter((request, chain) -> {
            if (!"redisInstance".equals(request.getModel()) || !"namespace".equals(request.getAction())) {
                chain.doFilter();
                return;
            }
            try {
                chain.doFilter();
            } catch (Exception e) {
                String message = e.getMessage();
                request.getResponse()
                        .success(false)
                        .message(message == null || message.isEmpty() ? "切换实例失败" : message)
                        .messageLevel(Response.MessageLevel.error);
            }
        });

        appContext.addActionFilter((request, chain) -> {
            boolean success = true;
            String error = null;
            try {
                chain.doFilter();
            } catch (Throwable e) {
                success = false;
                error = e.getMessage();
                throw e;
            } finally {
                auditWriteAction(request, success, error);
            }
        });

        startScheduler();
    }

    @Override
    public void stop() {
        CollectorScheduler.shutdownInstance();
        if (metricsStore != null) {
            metricsStore.saveSnapshot();
        }
        if (alertStore != null) {
            alertStore.saveSnapshot();
        }
        closeSelection();
        AsyncTaskExecutor.shutdown();
    }

    private void initStores(AppContext appContext) {
        metricsStore = new MetricsStore(appContext);
        auditStore = new AuditStore(appContext);
        alertStore = new AlertStore(appContext);
        diagnosisStore = new DiagnosisStore(appContext);
        asyncTaskStore = new AsyncTaskStore();
        asyncTaskStore.attach(appContext);
        configTemplateStore = new ConfigTemplateStore(appContext);
    }

    private void startScheduler() {
        InstanceCollector instanceCollector = new InstanceCollector(metricsStore);
        MachineCollector machineCollector = new MachineCollector(metricsStore);
        AlertEngine.initialize(alertStore, metricsStore);
        DiagnosticEngine.initialize(diagnosisStore, metricsStore);
        CollectorScheduler.initialize(instanceCollector, machineCollector,
                AlertEngine.getInstance(), DiagnosticEngine.getInstance(), null, RedisApp::refreshInstances);
    }

    /**
     * 用最新探测结果刷新注册表；保留当前选中实例（仍在探测结果中时），否则回退到上次选中或首个可达实例。
     */
    private static synchronized void refreshInstances() {
        RedisProber.Result result = redisProber.probe();
        instances = new ConcurrentHashMap<>(result.instances);

        String keep = selected.id;
        if (keep != null && instances.containsKey(keep)) {
            return;
        }

        String persisted = loadActiveId();
        if (persisted != null && instances.containsKey(persisted)) {
            try {
                activateInstance(persisted);
                return;
            } catch (Exception ignored) {
            }
        }

        if (result.activeId != null) {
            try {
                activateInstance(result.activeId);
            } catch (Exception ignored) {
                deactivateInstance();
            }
        } else {
            deactivateInstance();
        }
    }

    private void auditWriteAction(Request request, boolean success, String error) {
        try {
            String action = request.getAction();
            String model = request.getModel();
            if (action == null || model == null) {
                return;
            }

            if (!isWriteAction(action)) {
                return;
            }
            AuditEntry entry = new AuditEntry();
            String operator = request.getPrincipal();
            if (operator == null || operator.isEmpty()) {
                operator = request.getParameter("operator");
            }
            entry.setOperator(operator != null && !operator.isEmpty() ? operator : "unknown");
            entry.setOperationType(action);
            entry.setTargetType(model);
            entry.setTargetId(request.getId() != null ? request.getId() : "");
            entry.setInstanceName(Objects.toString(selected.id, ""));
            entry.setResult(success ? "成功" : "失败");
            entry.setDetail(success ? request.getParameter("detail") : (error != null ? error : "执行失败"));
            auditStore.log(entry);
        } catch (Exception e) {
        }
    }

    private boolean isWriteAction(String action) {
        return "add".equals(action) || "update".equals(action) || "delete".equals(action) || "clearSlowLog".equals(action)
                || "execute".equals(action) || "switch".equals(action) || "confirm".equals(action)
                || "namespace".equals(action) || "batchDelete".equals(action) || "kill".equals(action)
                || "apply".equals(action) || "promoteToMaster".equals(action) || "failover".equals(action)
                || "clusterFailover".equals(action) || "backupNow".equals(action) || "persistConfig".equals(action);
    }

    private static boolean isDangerousAction(String action) {
        return "delete".equals(action) || "batchDelete".equals(action) || "clearSlowLog".equals(action)
                || "promoteToMaster".equals(action) || "failover".equals(action) || "clusterFailover".equals(action)
                || "kill".equals(action) || "apply".equals(action);
    }

    private static String issueChallenge(String model, String action, String id, String principal) {
        cleanupExpiredChallenges();
        String token = UUID.randomUUID().toString().replace("-", "");
        challenges.put(token, new Challenge(model, action, id, principal, System.currentTimeMillis() + CHALLENGE_TTL_MS));
        return token;
    }

    private static boolean consumeChallenge(String token, String model, String action, String id, String principal) {
        Challenge challenge = challenges.remove(token);
        if (challenge == null || System.currentTimeMillis() > challenge.expireAt) {
            return false;
        }
        // 令牌绑定下发时的登录主体；未认证（principal 为 null）时不做主体校验，兼容免登录调用
        boolean principalMatched = challenge.principal == null || challenge.principal.equals(principal);
        return principalMatched && challenge.model.equals(model) && challenge.action.equals(action)
                && Objects.equals(challenge.id, id);
    }

    private static void cleanupExpiredChallenges() {
        long now = System.currentTimeMillis();
        challenges.entrySet().removeIf(entry -> entry.getValue().expireAt < now);
    }

    public static MetricsStore getMetricsStore() {
        return metricsStore;
    }

    public static AuditStore getAuditStore() {
        return auditStore;
    }

    public static AlertStore getAlertStore() {
        return alertStore;
    }

    public static DiagnosisStore getDiagnosisStore() {
        return diagnosisStore;
    }

    public static AsyncTaskStore getAsyncTaskStore() {
        return asyncTaskStore;
    }

    public static ConfigTemplateStore getConfigTemplateStore() {
        return configTemplateStore;
    }

    public static AppContext getAppContext() {
        return appContext;
    }

    public static RedisUtil getRedisUtil() {
        return selected.util;
    }

    public static String getCurrentInstanceName() {
        return selected.id;
    }

    public static Map<String, Map<String, String>> getInstances() {
        return instances;
    }

    /**
     * 当前选中实例的部署形态；未选中返回 null。
     */
    public static String getCurrentTopology() {
        String name = selected.id;
        Map<String, String> config = name != null ? instances.get(name) : null;
        return config != null ? config.getOrDefault("topology", "standalone") : null;
    }

    public static synchronized void activateInstance(String id) throws Exception {
        Map<String, String> config = instances.get(id);
        if (config == null) {
            for (Map.Entry<String, Map<String, String>> entry : instances.entrySet()) {
                if (id.equals(entry.getValue().get("id"))) {
                    id = entry.getKey();
                    config = entry.getValue();
                    break;
                }
            }
        }
        if (config == null) throw new Exception("实例不存在: " + id);

        RedisUtil newUtil = new RedisUtil();
        Map<String, String> decryptedConfig = new LinkedHashMap<>(config);
        String encryptedPassword = decryptedConfig.getOrDefault("password", "");
        if (encryptedPassword.startsWith(ENCRYPTED_PREFIX)) {
            try {
                String decrypted = decryptPassword(encryptedPassword.substring(ENCRYPTED_PREFIX.length()));
                decryptedConfig.put("password", decrypted);
            } catch (Exception e) {
                throw new Exception("密码解密失败: " + e.getMessage());
            }
        }
        try {
            newUtil.init(decryptedConfig);
        } catch (Exception e) {
            throw new Exception("连接失败: " + e.getMessage(), e);
        }

        RedisUtil oldUtil = selected.util;
        selected = new Selection(id, newUtil);
        if (oldUtil != null) {
            try {
                oldUtil.close();
            } catch (Exception ignored) {
            }
        }

        persistActiveId(id);
        MemoryAnalysis.clearCache();
    }

    private static void closeSelection() {
        RedisUtil util = selected.util;
        selected = Selection.NONE;
        if (util != null) util.close();
    }

    public static synchronized void deactivateInstance() {
        closeSelection();
        persistActiveId(null);
        MemoryAnalysis.clearCache();
    }

    public static String encryptPassword(String plain) {
        if (plain == null || plain.isEmpty()) {
            return plain;
        }
        try {
            return ENCRYPTED_PREFIX + cryptoUtil.encrypt(plain);
        } catch (Exception e) {
            throw new RuntimeException("密码加密失败: " + e.getMessage(), e);
        }
    }

    private static String decryptPassword(String encrypted) {
        try {
            return cryptoUtil.decrypt(encrypted);
        } catch (Exception e) {
            throw new RuntimeException("密码解密失败: " + e.getMessage(), e);
        }
    }

    // ---------- 选中实例的轻量持久化 ----------

    private static File registryFile() {
        return new File(new File(appContext.getRoot(), "data/qingzhou-app-redis"), "instances.json");
    }

    private static void persistActiveId(String id) {
        AppContext ctx = appContext;
        if (ctx == null) return;
        try {
            Json json = ctx.getService(Json.class);
            if (json == null) return;
            Map<String, String> data = new LinkedHashMap<>();
            data.put("activeId", id == null ? "" : id);
            File file = registryFile();
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.write(file.toPath(), json.toJson(data).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static String loadActiveId() {
        AppContext ctx = appContext;
        if (ctx == null) return null;
        try {
            Json json = ctx.getService(Json.class);
            if (json == null) return null;
            File file = registryFile();
            if (!file.isFile()) return null;
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Map<?, ?> data = json.fromJson(text, Map.class);
            Object id = data == null ? null : data.get("activeId");
            return id == null || id.toString().isEmpty() ? null : id.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    // ---------- 补填凭据 ----------

    public static Map<String, String> getCredentials() {
        return credentials;
    }

    public static String credentialId(String host, int port) {
        return "c" + Integer.toHexString((host + ":" + port).hashCode() & 0xFFFFFF);
    }

    public static synchronized void saveCredential(String host, int port, String password) throws Exception {
        if (host == null || host.trim().isEmpty()) throw new Exception("主机不能为空");
        if (port < 1 || port > 65535) throw new Exception("端口无效");
        if (password == null || password.isEmpty()) throw new Exception("密码不能为空");
        credentials.put(host.trim() + ":" + port, password);
        persistCredentials();
        refreshInstances();
    }

    public static synchronized void deleteCredential(String id) throws Exception {
        String key = credentialKeyById(id);
        if (key == null) throw new Exception("凭据不存在: " + id);
        credentials.remove(key);
        persistCredentials();
        refreshInstances();
    }

    public static String credentialKeyById(String id) {
        if (id == null) return null;
        for (String key : credentials.keySet()) {
            int colon = key.lastIndexOf(':');
            if (colon <= 0) continue;
            try {
                int port = Integer.parseInt(key.substring(colon + 1));
                if (id.equals(credentialId(key.substring(0, colon), port))) return key;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static File credentialFile() {
        return new File(new File(appContext.getRoot(), "data/qingzhou-app-redis"), "credentials.json");
    }

    private static void loadCredentials() {
        AppContext ctx = appContext;
        if (ctx == null) return;
        try {
            Json json = ctx.getService(Json.class);
            if (json == null) return;
            File file = credentialFile();
            if (!file.isFile()) return;
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Map<?, ?> data = json.fromJson(text, Map.class);
            if (data != null) {
                for (Map.Entry<?, ?> entry : data.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        String value = entry.getValue().toString();
                        if (value.startsWith(ENCRYPTED_PREFIX)) {
                            value = decryptPassword(value.substring(ENCRYPTED_PREFIX.length()));
                        }
                        credentials.put(entry.getKey().toString(), value);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void persistCredentials() {
        AppContext ctx = appContext;
        if (ctx == null) return;
        try {
            Json json = ctx.getService(Json.class);
            if (json == null) return;
            Map<String, String> encrypted = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : credentials.entrySet()) {
                encrypted.put(entry.getKey(), encryptPassword(entry.getValue()));
            }
            File file = credentialFile();
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.write(file.toPath(), json.toJson(encrypted).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static class Challenge {
        final String model;
        final String action;
        final String id;
        final String principal;
        final long expireAt;

        Challenge(String model, String action, String id, String principal, long expireAt) {
            this.model = model;
            this.action = action;
            this.id = id;
            this.principal = principal;
            this.expireAt = expireAt;
        }
    }
}
