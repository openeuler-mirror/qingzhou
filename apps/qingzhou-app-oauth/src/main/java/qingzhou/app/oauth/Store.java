package qingzhou.app.oauth;

import java.nio.charset.StandardCharsets;
import java.util.*;

import qingzhou.api.AppContext;
import qingzhou.crypto.Crypto;
import qingzhou.crypto.MessageDigest;
import qingzhou.json.Json;
import qingzhou.store.StoreFactory;

/**
 * OAuth 2.0 数据存取：业务语义、摘要校验与种子数据在此，持久化委托平台的键值 Store，
 * 数据库等存储后端由平台统一支持。
 */
public final class Store {
    static final String STORE_NAME = "qingzhou-app-oauth";

    static final String CLIENT_TABLE = "oauth_client";
    static final String USER_TABLE = "oauth_user";
    static final String AUTH_CODE_TABLE = "oauth_auth_code";
    static final String TOKEN_TABLE = "oauth_token";

    static final String DEFAULT_GRANT_TYPES = "authorization_code";
    static final String DEFAULT_AUTH_METHOD = "client_secret_basic";
    static final String TOKEN_TYPE = "Bearer";

    static final long DEFAULT_ACCESS_TOKEN_TTL = 7200;
    static final long DEFAULT_REFRESH_TOKEN_TTL = 604800;
    private static final long DEFAULT_AUTH_CODE_TTL = 600;

    private static final String CLIENT_PREFIX = "c_";
    private static final String USER_PREFIX = "u_";
    private static final String AUTH_CODE_PREFIX = "a_";
    private static final String TOKEN_PREFIX = "t_";
    private static final String REFRESH_PREFIX = "r_";

    private static final Map<String, Set<String>> TABLE_COLUMNS = new LinkedHashMap<>();
    private static final Set<String> SECRET_COLUMNS = new HashSet<>(Arrays.asList("client_secret", "password"));

    static {
        TABLE_COLUMNS.put(CLIENT_TABLE, setOf("id", "client_id", "client_secret", "client_name", "redirect_uri",
                "grant_types", "scope", "token_endpoint_auth_method", "require_pkce",
                "access_token_ttl", "refresh_token_ttl", "enabled", "create_time"));
        TABLE_COLUMNS.put(USER_TABLE, setOf("id", "username", "password", "nickname", "email", "rolename", "enabled", "create_time"));
        TABLE_COLUMNS.put(AUTH_CODE_TABLE, setOf("id", "code", "client_id", "username", "redirect_uri", "scope",
                "code_challenge", "code_challenge_method", "nonce", "auth_time",
                "expires_at", "used", "create_time"));
        TABLE_COLUMNS.put(TOKEN_TABLE, setOf("id", "access_token", "refresh_token", "client_id", "username",
                "token_type", "scope", "expires_at", "refresh_expires_at", "create_time"));
    }

    private static volatile Store instance;

    private final qingzhou.store.Store backend;
    private final Json json;
    private final MessageDigest messageDigest;
    private final Crypto crypto;
    final long accessTokenTtl;
    final long refreshTokenTtl;
    final long authCodeTtl;
    final String defaultScope;
    private final String issuer;

    private Store(qingzhou.store.Store backend, Json json, MessageDigest messageDigest, Crypto crypto,
                  Map<String, String> config) {
        this.backend = backend;
        this.json = json;
        this.messageDigest = messageDigest;
        this.crypto = crypto;
        this.accessTokenTtl = positive(config.get("access_token_ttl"), DEFAULT_ACCESS_TOKEN_TTL);
        this.refreshTokenTtl = positive(config.get("refresh_token_ttl"), DEFAULT_REFRESH_TOKEN_TTL);
        this.authCodeTtl = positive(config.get("auth_code_ttl"), DEFAULT_AUTH_CODE_TTL);
        String scope = config.get("default_scope");
        this.defaultScope = Security.isEmpty(scope) ? "read" : scope.trim();
        String configuredIssuer = config.get("issuer");
        this.issuer = configuredIssuer == null ? "" : configuredIssuer.trim();
    }

    /**
     * 应用与模型共享同一 Store 实例；持久化使用平台按应用名隔离的 Store。
     */
    public static Store get(AppContext appContext) throws Exception {
        if (instance != null) return instance;
        synchronized (Store.class) {
            if (instance != null) return instance;

            Map<String, String> config = appContext.getAppConfig();
            Crypto crypto = appContext.getService(Crypto.class);
            if (crypto == null) throw new IllegalStateException("Crypto 不可用，无法校验客户端密钥与用户口令");
            Json json = appContext.getService(Json.class);
            if (json == null) throw new IllegalStateException("Json 不可用，无法序列化 OAuth 数据");

            StoreFactory factory = appContext.getService(StoreFactory.class);
            if (factory == null) throw new IllegalStateException("StoreFactory 不可用，无法初始化 OAuth 存储");

            Store store = new Store(factory.getStore(STORE_NAME), json,
                    crypto.getMessageDigest(), crypto, config);
            if (Boolean.parseBoolean(config.getOrDefault("seed_demo", "false"))) store.seed();
            instance = store;
            return store;
        }
    }

    void cleanup() throws Exception {
        long now = now();
        for (String key : backend.keys()) {
            if (key.startsWith(AUTH_CODE_PREFIX)) {
                Map<String, String> row = getByKey(key);
                if (row != null && (expired(row, "expires_at")
                        || "1".equals(row.get("used")) && now - parseLong(row.get("create_time")) > 3600)) {
                    backend.delete(key);
                }
            } else if (key.startsWith(TOKEN_PREFIX)) {
                Map<String, String> row = getByKey(key);
                if (row != null && expired(row, "expires_at") && expired(row, "refresh_expires_at")) {
                    backend.delete(key);
                    String refreshToken = row.get("refresh_token");
                    if (!Security.isEmpty(refreshToken)) backend.delete(refreshKey(refreshToken));
                }
            }
        }
    }

    Map<String, String> findClient(String clientId) throws Exception {
        if (Security.isEmpty(clientId)) return null;
        for (Map<String, String> row : scan(CLIENT_TABLE)) {
            if (clientId.equals(row.get("client_id"))) return row;
        }
        return null;
    }

    Map<String, String> findUser(String userName) throws Exception {
        if (Security.isEmpty(userName)) return null;
        for (Map<String, String> row : scan(USER_TABLE)) {
            if (userName.equals(row.get("username"))) return row;
        }
        return null;
    }

    void saveAuthCode(Map<String, String> authCode) throws Exception {
        Map<String, String> row = new LinkedHashMap<>(authCode);
        String code = row.get("code");
        if (Security.isEmpty(code)) throw new IllegalArgumentException("授权码不能为空");
        row.put("id", code);
        putByKey(AUTH_CODE_PREFIX, code, row);
    }

    Map<String, String> findUsableAuthCode(String code, String clientId) throws Exception {
        Map<String, String> row = show(AUTH_CODE_TABLE, code);
        if (row == null || clientId == null || !clientId.equals(row.get("client_id"))
                || "1".equals(row.get("used")) || expired(row, "expires_at")) {
            return null;
        }
        return row;
    }

    synchronized boolean consumeAuthCode(String id) throws Exception {
        Map<String, String> row = show(AUTH_CODE_TABLE, id);
        if (row == null || "1".equals(row.get("used")) || expired(row, "expires_at")) return false;
        row.put("used", "1");
        putByKey(AUTH_CODE_PREFIX, id, row);
        return true;
    }

    void saveToken(Map<String, String> token) throws Exception {
        Map<String, String> row = new LinkedHashMap<>(token);
        String accessToken = row.get("access_token");
        if (Security.isEmpty(accessToken)) throw new IllegalArgumentException("访问令牌不能为空");
        row.put("id", accessToken);
        String text = json.toJson(row);
        backend.put(TOKEN_PREFIX + encode(accessToken), text);
        String refreshToken = row.get("refresh_token");
        if (!Security.isEmpty(refreshToken)) backend.put(REFRESH_PREFIX + encode(refreshToken), text);
    }

    Map<String, String> findValidAccessToken(String accessToken) throws Exception {
        if (Security.isEmpty(accessToken)) return null;
        Map<String, String> row = getByKey(TOKEN_PREFIX + encode(accessToken));
        return row != null && !expired(row, "expires_at") ? row : null;
    }

    Map<String, String> findValidRefreshToken(String refreshToken, String clientId) throws Exception {
        if (Security.isEmpty(refreshToken) || clientId == null) return null;
        Map<String, String> row = getByKey(REFRESH_PREFIX + encode(refreshToken));
        if (row == null || !clientId.equals(row.get("client_id"))) return null;
        return expired(row, "refresh_expires_at") ? null : row;
    }

    Map<String, String> findToken(String token) throws Exception {
        if (Security.isEmpty(token)) return null;
        Map<String, String> row = getByKey(TOKEN_PREFIX + encode(token));
        return row != null ? row : getByKey(REFRESH_PREFIX + encode(token));
    }

    synchronized boolean deleteToken(String id) throws Exception {
        Map<String, String> row = show(TOKEN_TABLE, id);
        if (row == null) return false;
        backend.delete(TOKEN_PREFIX + encode(id));
        String refreshToken = row.get("refresh_token");
        if (!Security.isEmpty(refreshToken)) backend.delete(REFRESH_PREFIX + encode(refreshToken));
        return true;
    }

    List<String[]> page(String table, String searchColumn, int pageNum, int pageSize,
                        String keyword, String[] listFields) throws Exception {
        List<Map<String, String>> rows = matching(table, searchColumn, keyword);
        rows.sort(Comparator.comparing(row -> row.getOrDefault("id", "")));
        int size = Math.max(1, Math.min(pageSize, 100));
        int from = Math.max(0, (Math.max(pageNum, 1) - 1) * size);
        List<String[]> result = new ArrayList<>();
        for (int i = from; i < Math.min(from + size, rows.size()); i++) {
            Map<String, String> row = rows.get(i);
            String[] data = new String[listFields.length];
            for (int j = 0; j < listFields.length; j++) {
                data[j] = row.getOrDefault(listFields[j].toLowerCase(Locale.ROOT), "");
            }
            result.add(data);
        }
        return result;
    }

    int count(String table, String searchColumn, String keyword) throws Exception {
        return matching(table, searchColumn, keyword).size();
    }

    Map<String, String> show(String table, String id) throws Exception {
        if (Security.isEmpty(id)) return null;
        return getByKey(key(table, id));
    }

    void insertRow(String table, Map<String, String> row) throws Exception {
        putByKey(prefix(table), row.get("id"), row);
    }

    void updateRow(String table, String id, Map<String, String> row) throws Exception {
        Map<String, String> existing = show(table, id);
        if (existing == null) return;
        existing.putAll(row);
        existing.put("id", id);
        putByKey(prefix(table), id, existing);
    }

    void deleteRow(String table, String id) throws Exception {
        if (!Security.isEmpty(id)) backend.delete(key(table, id));
    }

    void deleteBy(String table, String column, String value) throws Exception {
        if (value == null) return;
        for (Map<String, String> row : scan(table)) {
            if (value.equals(row.get(column))) {
                if (TOKEN_TABLE.equals(table)) {
                    deleteToken(row.get("id"));
                } else {
                    deleteRow(table, row.get("id"));
                }
            }
        }
    }

    final boolean verifySecret(String provided, String stored) {
        if (Security.isEmpty(provided) || Security.isEmpty(stored)) return false;

        // 只有形如 algorithm$salt$iterations$digest 的值才进入 PBKDF2；
        // 历史/外部数据可能是平台 AES 密文或明文，不能让它们被误当作摘要做高成本计算。
        if (looksLikeDigest(stored)) {
            try {
                if (messageDigest.matches(provided, stored)) return true;
            } catch (RuntimeException ignored) {
            }
        } else {
            try {
                String plain = crypto.getGlobalCipher().decrypt(stored);
                if (plain != null && constantTimeEquals(provided, plain)) return true;
            } catch (Exception ignored) {
            }
        }
        return constantTimeEquals(provided, stored);
    }

    private static boolean looksLikeDigest(String value) {
        String[] parts = value.split("\\$", -1);
        if (parts.length != 4) return false;
        if (!parts[0].startsWith("PBKDF2") && !parts[0].startsWith("SHA-")) return false;
        try {
            Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            return false;
        }
        return parts[1].matches("[0-9A-Fa-f]*") && parts[3].matches("[0-9A-Fa-f]+");
    }

    private static boolean constantTimeEquals(String provided, String stored) {
        return java.security.MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8), stored.getBytes(StandardCharsets.UTF_8));
    }

    final boolean hasUsers() throws Exception {
        return count(USER_TABLE, "username", "") > 0;
    }

    final boolean verifyPassword(String userName, String password) throws Exception {
        Map<String, String> user = findUser(userName);
        return user != null && isEnabled(user) && verifySecret(password, user.get("password"));
    }

    /**
     * 签发令牌；client_credentials 与 implicit 不签发 refresh_token。
     */
    final Map<String, Object> issueToken(String clientId, String userName, String scope,
                                         boolean includeRefresh) throws Exception {
        Map<String, String> client = findClient(clientId);
        long accessTtl = accessTtl(client);
        long refreshTtl = positive(client == null ? null : client.get("refresh_token_ttl"), refreshTokenTtl);

        String grantedScope = Security.isEmpty(scope) ? defaultScope : scope;
        // 只有客户端登记 refresh_token 授予时才签发刷新令牌，避免返回无法使用的凭据
        boolean withRefresh = includeRefresh && client != null && Security.grantAllowed(client, "refresh_token");
        String accessToken = Security.randomToken(32);
        String refreshToken = withRefresh ? Security.randomToken(32) : null;
        long now = now();

        Map<String, String> row = new LinkedHashMap<>();
        row.put("access_token", accessToken);
        row.put("refresh_token", refreshToken);
        row.put("client_id", clientId);
        row.put("username", userName == null ? "" : userName);
        row.put("token_type", TOKEN_TYPE);
        row.put("scope", grantedScope);
        row.put("expires_at", String.valueOf(now + accessTtl));
        row.put("refresh_expires_at", refreshToken == null ? "0" : String.valueOf(now + refreshTtl));
        row.put("create_time", String.valueOf(now));
        saveToken(row);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("access_token", accessToken);
        response.put("token_type", TOKEN_TYPE);
        response.put("expires_in", accessTtl);
        if (refreshToken != null) response.put("refresh_token", refreshToken);
        response.put("scope", grantedScope);
        return response;
    }

    final void insert(String table, Map<String, String> data) throws Exception {
        if (!CLIENT_TABLE.equals(table) && !USER_TABLE.equals(table)) {
            throw new IllegalArgumentException("不支持插入的表: " + table);
        }
        Map<String, String> row = canonicalRow(table, data);
        row.put("id", UUID.randomUUID().toString());
        row.put("create_time", String.valueOf(now()));
        applyDefaults(table, row);
        hashSecrets(row);
        insertRow(table, row);
    }

    final void update(String table, String id, Map<String, String> data) throws Exception {
        if (!CLIENT_TABLE.equals(table) && !USER_TABLE.equals(table)) {
            throw new IllegalArgumentException("不支持更新的表: " + table);
        }
        Map<String, String> row = canonicalRow(table, data);
        row.remove("id");
        row.remove("create_time");
        if (row.isEmpty()) return;
        hashSecrets(row);
        updateRow(table, id, row);
    }

    final void delete(String table, String id) throws Exception {
        if (!CLIENT_TABLE.equals(table) && !USER_TABLE.equals(table)) {
            throw new IllegalArgumentException("不支持删除的表: " + table);
        }
        Map<String, String> row = show(table, id);
        if (row == null) return;
        deleteRow(table, id);

        if (CLIENT_TABLE.equals(table)) {
            deleteBy(AUTH_CODE_TABLE, "client_id", row.get("client_id"));
            deleteBy(TOKEN_TABLE, "client_id", row.get("client_id"));
        } else {
            deleteBy(AUTH_CODE_TABLE, "username", row.get("username"));
            deleteBy(TOKEN_TABLE, "username", row.get("username"));
        }
    }

    final boolean exists(String table, String id) throws Exception {
        return show(table, id) != null;
    }

    final long accessTtl(Map<String, String> client) {
        return positive(client == null ? null : client.get("access_token_ttl"), accessTokenTtl);
    }

    final String getIssuer() {
        return issuer;
    }

    final String getDefaultScope() {
        return defaultScope;
    }

    private void seed() throws Exception {
        if (findClient("test_client") != null) return;

        insert(CLIENT_TABLE, row("client_id", "test_client", "client_secret", "test_secret",
                "client_name", "测试客户端", "redirect_uri", "https://localhost:7900/oauth/callback",
                // 演示客户端保留全部模式，便于快速开始中的密码/客户端凭证示例直接可用
                "grant_types", "authorization_code,password,client_credentials,refresh_token",
                "scope", "openid profile email read write",
                "token_endpoint_auth_method", DEFAULT_AUTH_METHOD, "enabled", "true"));
        insert(USER_TABLE, row("username", "admin", "password", "admin123",
                "nickname", "管理员", "email", "admin@example.com", "rolename", "system", "enabled", "true"));
        insert(USER_TABLE, row("username", "test", "password", "test123",
                "nickname", "测试用户", "email", "test@example.com", "rolename", "auditor", "enabled", "true"));
    }

    private List<Map<String, String>> scan(String table) throws Exception {
        List<Map<String, String>> rows = new ArrayList<>();
        String prefix = prefix(table);
        for (String key : backend.keys()) {
            if (key.startsWith(prefix)) {
                Map<String, String> row = getByKey(key);
                if (row != null) rows.add(row);
            }
        }
        return rows;
    }

    private List<Map<String, String>> matching(String table, String searchColumn, String keyword) throws Exception {
        Set<String> columns = columns(table);
        String column = searchColumn.toLowerCase(Locale.ROOT);
        if (!columns.contains(column)) throw new IllegalArgumentException("非法字段: " + searchColumn);
        String search = Security.isEmpty(keyword) ? null : keyword.toLowerCase(Locale.ROOT);
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : scan(table)) {
            if (search == null || row.getOrDefault(column, "").toLowerCase(Locale.ROOT).contains(search)) {
                result.add(row);
            }
        }
        return result;
    }

    private Map<String, String> getByKey(String key) throws Exception {
        String text = backend.get(key);
        if (text == null) return null;
        Map<?, ?> parsed = json.fromJson(text, Map.class);
        Map<String, String> row = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : parsed.entrySet()) {
            if (entry.getValue() != null) row.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
        }
        return row;
    }

    private void putByKey(String prefix, String id, Map<String, String> row) throws Exception {
        if (Security.isEmpty(id)) throw new IllegalArgumentException("记录 id 不能为空");
        backend.put(prefix + encode(id), json.toJson(row));
    }

    private String key(String table, String id) {
        return prefix(table) + encode(id);
    }

    private String refreshKey(String refreshToken) {
        return REFRESH_PREFIX + encode(refreshToken);
    }

    private static String prefix(String table) {
        if (CLIENT_TABLE.equals(table)) return CLIENT_PREFIX;
        if (USER_TABLE.equals(table)) return USER_PREFIX;
        if (AUTH_CODE_TABLE.equals(table)) return AUTH_CODE_PREFIX;
        if (TOKEN_TABLE.equals(table)) return TOKEN_PREFIX;
        throw new IllegalArgumentException("非法表名: " + table);
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, String> canonicalRow(String table, Map<String, String> data) {
        Set<String> columns = columns(table);
        Map<String, String> row = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : data.entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            if (!columns.contains(key)) throw new IllegalArgumentException("非法字段: " + entry.getKey());
            row.put(key, entry.getValue());
        }
        return row;
    }

    private void applyDefaults(String table, Map<String, String> row) {
        if (CLIENT_TABLE.equals(table)) {
            putIfEmpty(row, "grant_types", DEFAULT_GRANT_TYPES);
            putIfEmpty(row, "scope", defaultScope);
            putIfEmpty(row, "token_endpoint_auth_method", DEFAULT_AUTH_METHOD);
            putIfEmpty(row, "require_pkce", "false");
            putIfEmpty(row, "enabled", "true");
        } else if (USER_TABLE.equals(table)) {
            putIfEmpty(row, "enabled", "true");
        }
    }

    private void hashSecrets(Map<String, String> row) {
        for (String column : SECRET_COLUMNS) {
            String value = row.get(column);
            if (!Security.isEmpty(value)) row.put(column, messageDigest.digest(value));
        }
    }

    static Set<String> columns(String table) {
        Set<String> columns = TABLE_COLUMNS.get(table);
        if (columns == null) throw new IllegalArgumentException("非法表名: " + table);
        return columns;
    }

    private static void putIfEmpty(Map<String, String> row, String key, String value) {
        String current = row.get(key);
        if (Security.isEmpty(current)) row.put(key, value);
    }

    static boolean isEnabled(Map<String, String> row) {
        if (row == null) return false;
        String value = row.get("enabled");
        return Security.isEmpty(value) || "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    static boolean expired(Map<String, String> row, String key) {
        if (row == null) return true;
        return expired(row.get(key));
    }

    static boolean expired(String expiresAt) {
        if (Security.isEmpty(expiresAt)) return true;
        try {
            return Long.parseLong(expiresAt) < now();
        } catch (NumberFormatException e) {
            return true;
        }
    }

    static long now() {
        return System.currentTimeMillis() / 1000;
    }

    static Map<String, String> row(String... keyValues) {
        Map<String, String> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) row.put(keyValues[i], keyValues[i + 1]);
        return row;
    }

    private static long positive(String value, long defaultValue) {
        if (!Security.isEmpty(value)) {
            try {
                long parsed = Long.parseLong(value.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
                // 配置非法时用默认值，避免启动失败
            }
        }
        return defaultValue;
    }

    private static long parseLong(String value) {
        if (Security.isEmpty(value)) return 0;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Set<String> setOf(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }
}
