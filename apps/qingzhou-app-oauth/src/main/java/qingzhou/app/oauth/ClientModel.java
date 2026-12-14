package qingzhou.app.oauth;

import java.util.*;

import qingzhou.api.*;
import qingzhou.api.action.*;
import qingzhou.api.annotations.*;
import qingzhou.http.server.HttpServer;
import qingzhou.logger.Logger;

@Model(code = "client", order = 1,
        name = {"接入客户端", "en:Client"},
        info = {"OAuth 2.0 / OIDC 接入方凭据、回调地址与授权策略",
                "en:OAuth 2.0 / OIDC client credentials, redirect uris and policy"},
        icon = "Grid")
@OverrideDefaultActions({
        @ModelAction(code = "add", icon = "Check", order = 1, add = true,
                name = {"保存", "en:Save"},
                info = {"保存新建的接入客户端；校验失败时直接返回可读错误", "en:Create the client; validation errors are returned to the form"}),
        @ModelAction(code = "update", icon = "Check", order = 1, update = true,
                name = {"更新", "en:Update"},
                info = {"更新接入客户端；校验失败时直接返回可读错误", "en:Update the client; validation errors are returned to the form"})
})
public class ClientModel extends ModelBase implements Page, Show, Delete, Add, Update {
    private static final String GRANTS = "authorization_code,password,client_credentials,refresh_token,implicit";
    private static final String AUTH_METHODS = "client_secret_basic,client_secret_post,none";

    @ModelField(id = true, list = true, readonly = true,
            name = {"编号", "en:ID"},
            info = {"客户端记录编号", "en:Client record id"})
    public String id;

    @ModelField(list = true, search = true, required = true,
            name = {"客户端 ID", "en:Client ID"},
            info = {"OAuth 客户端唯一标识，仅用于协议接入，不是授权页登录用户名；例如 test_client",
                    "en:OAuth client identifier for protocol access, not a consent-page login name"})
    public String client_id;

    @ModelField(input_type = InputType.password,
            name = {"客户端密钥", "en:Client Secret"},
            info = {"仅用于客户端认证，不是用户密码；认证方式为 HTTP Basic/表单提交时新增必填，"
                    + "公开客户端可留空；编辑时留空保留原值",
                    "en:Used only for client authentication; required when the auth method needs a secret, "
                    + "blank for public clients; blank on edit keeps the old value"})
    public String client_secret;

    @ModelField(list = true,
            name = {"客户端名称", "en:Client Name"},
            info = {"展示在授权确认页上的应用名称", "en:Name shown on the consent page"})
    public String client_name;

    @ModelField(list = true, input_type = InputType.textarea,
            name = {"回调地址", "en:Redirect URIs"},
            info = {"授权码/隐式模式必填，其他授权模式可留空；每个地址一行或逗号分隔，授权请求的 redirect_uri 必须与其中之一完全一致",
                    "en:Required for authorization_code/implicit; one URI per line or comma separated"})
    public String redirect_uri;

    @ModelField(list = true,
            input_type = InputType.multiselect, separator = ",",
            options = {ClientOptions.GRANT_AUTHORIZATION_CODE, ClientOptions.GRANT_PASSWORD,
                    ClientOptions.GRANT_CLIENT_CREDENTIALS, ClientOptions.GRANT_REFRESH_TOKEN,
                    ClientOptions.GRANT_IMPLICIT},
            name = {"授予类型", "en:Grant Types"},
            info = {"可多选，默认授权码模式；授权码模式推荐并支持 PKCE，需要刷新令牌时请同时勾选刷新令牌，"
                    + "隐式模式还需服务端 implicit_enabled=true",
                    "en:Select one or more; defaults to authorization_code; add refresh_token when refresh tokens are needed"})
    public String grant_types = ClientOptions.GRANT_AUTHORIZATION_CODE;

    @ModelField(list = true,
            name = {"授权范围", "en:Scope"},
            info = {"该客户端可申请的权限范围，多个用逗号或空格分隔；留空使用平台默认范围 read；OIDC 需包含 openid，可选 profile/email",
                    "en:Scopes separated by comma or space; blank uses the platform default scope read"})
    public String scope;

    @ModelField(input_type = InputType.select,
            options = {ClientOptions.AUTH_BASIC, ClientOptions.AUTH_POST, ClientOptions.AUTH_NONE},
            name = {"客户端认证方式", "en:Token Auth Method"},
            info = {"单选：HTTP Basic 客户端密钥（RFC 默认）、表单提交客户端密钥、公开客户端（无密钥，授权码流程必须配合 PKCE）",
                    "en:One method: HTTP Basic secret (RFC default), form secret, or public client without secret"})
    public String token_endpoint_auth_method = ClientOptions.AUTH_BASIC;

    @ModelField(input_type = InputType.bool,
            name = {"强制 PKCE", "en:Require PKCE"},
            info = {"开启后该客户端的授权码流程必须携带 code_challenge，推荐公开客户端开启",
                    "en:Require code_challenge for the authorization code flow"})
    public String require_pkce = "false";

    @ModelField(input_type = InputType.number,
            name = {"访问令牌有效期（秒）", "en:Access Token TTL"},
            info = {"访问令牌有效期（秒），默认 7200；留空使用全局配置，客户端设置优先于全局",
                    "en:Access token lifetime in seconds, default 7200; blank uses global config"})
    public String access_token_ttl = String.valueOf(Store.DEFAULT_ACCESS_TOKEN_TTL);

    @ModelField(input_type = InputType.number,
            name = {"刷新令牌有效期（秒）", "en:Refresh Token TTL"},
            info = {"刷新令牌有效期（秒），默认 604800；留空使用全局配置，仅登记刷新令牌授予时生效",
                    "en:Refresh token lifetime in seconds, default 604800; blank uses global config"})
    public String refresh_token_ttl = String.valueOf(Store.DEFAULT_REFRESH_TOKEN_TTL);

    @ModelField(list = true, input_type = InputType.bool,
            name = {"启用", "en:Enabled"},
            info = {"关闭后该客户端不能再申请令牌或发起授权", "en:Disabled clients cannot authenticate or authorize"})
    public String enabled = "true";

    private Store store;

    @Override
    public void start() {
        try {
            store = Store.get(getAppContext());
        } catch (Throwable e) {
            Logger logger = getAppContext().getService(Logger.class);
            if (logger != null) logger.error("failed to init oauth store", e);
        }
    }

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<String[]> rows = store.page(Store.CLIENT_TABLE, "client_id", pageNum, pageSize,
                keyword(query, "client_id"), listFields);
        int grants = indexOf(listFields, "grant_types");
        int authMethod = indexOf(listFields, "token_endpoint_auth_method");
        for (String[] row : rows) {
            if (grants >= 0) row[grants] = ClientOptions.grantLabels(row[grants]);
            if (authMethod >= 0) row[authMethod] = ClientOptions.authMethodLabel(row[authMethod]);
        }
        return rows;
    }

    @Override
    public int total(Map<String, String> query) {
        try {
            return store.count(Store.CLIENT_TABLE, "client_id", keyword(query, "client_id"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean contains(String id) {
        try {
            return store.exists(Store.CLIENT_TABLE, id);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        Map<String, String> client = store.show(Store.CLIENT_TABLE, id);
        if (client != null) {
            client.remove("client_secret"); // 不回传摘要，留空即保留原值
            client.put("grant_types", ClientOptions.grantLabels(client.get("grant_types")));
            client.put("token_endpoint_auth_method",
                    ClientOptions.authMethodLabel(client.get("token_endpoint_auth_method")));
        }
        return client;
    }

    @ModelAction(code = "guide", icon = "Document", order = 2, list = true,
            popup = true, popup_width = "50%", popup_height = "50%",
            name = {"接入示例", "en:Integration Guide"},
            info = {"在弹层中查看该客户端的接入示例，包含端点、授权方式和 curl 示例",
                    "en:Show the integration guide for this client in a popup"})
    public void guide(Request request) throws Exception {
        String id = request.getParameter("id");
        Map<String, String> client = store.show(Store.CLIENT_TABLE, id);
        if (client == null) {
            request.getResponse().error("客户端不存在: " + id);
            return;
        }
        String issuer = store.getIssuer();
        boolean derivedIssuer = Security.isEmpty(issuer);
        if (derivedIssuer) {
            HttpServer server;
            try {
                server = getAppContext().getService(HttpServer.class);
            } catch (Exception e) {
                throw new IllegalStateException("HttpServer 不可用，无法生成接入示例", e);
            }
            if (server == null) throw new IllegalStateException("HttpServer 不可用，无法生成接入示例");
            issuer = "http://localhost:" + server.getPort() + server.getContextPath() + "/oauth-server";
        } else if (issuer.endsWith("/")) {
            issuer = issuer.substring(0, issuer.length() - 1);
        }
        request.getResponse().contentType("text/html; charset=UTF-8")
                .data(GuidePage.fragment(client, issuer, derivedIssuer));
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        FormSupport.save((FormSupport.Operation) () -> {
            String clientId = data.get("client_id");
            if (Security.isEmpty(clientId)) throw new IllegalArgumentException("客户端 ID（client_id）不能为空");
            if (store.findClient(clientId) != null) throw new IllegalArgumentException("client_id 已存在: " + clientId);

            normalizeOptions(data);
            if (Security.isEmpty(data.get("client_name"))) data.put("client_name", clientId);
            if (Security.isEmpty(data.get("grant_types"))) data.put("grant_types", Store.DEFAULT_GRANT_TYPES);
            if (Security.isEmpty(data.get("scope"))) data.put("scope", store.defaultScope);
            if (Security.isEmpty(data.get("token_endpoint_auth_method"))) {
                data.put("token_endpoint_auth_method", Store.DEFAULT_AUTH_METHOD);
            }

            // 公开客户端（none）可以没有密钥，但列 NOT NULL，显式落空串
            data.putIfAbsent("client_secret", "");
            validate(data);
            if (Security.isEmpty(data.get("enabled"))) data.put("enabled", "true");
            if (Security.isEmpty(data.get("require_pkce"))) data.put("require_pkce", "false");
            store.insert(Store.CLIENT_TABLE, data);
        });
    }

    @Override
    public void update(String id, Map<String, String> data) throws Exception {
        FormSupport.save((FormSupport.Operation) () -> {
            Map<String, String> existing = store.show(Store.CLIENT_TABLE, id);
            if (existing == null) throw new IllegalArgumentException("客户端不存在: " + id);

            String clientId = data.get("client_id");
            if (!Security.isEmpty(clientId) && !clientId.equals(existing.get("client_id"))
                    && store.findClient(clientId) != null) {
                throw new IllegalArgumentException("client_id 已存在: " + clientId);
            }
            if (Security.isEmpty(data.get("client_secret"))) data.remove("client_secret");

            normalizeOptions(data);
            Map<String, String> candidate = new LinkedHashMap<>(existing);
            candidate.putAll(data);
            if (Security.isEmpty(candidate.get("client_secret"))) {
                candidate.put("client_secret", existing.get("client_secret"));
            }
            if (Security.isEmpty(candidate.get("client_name"))) candidate.put("client_name", candidate.get("client_id"));
            if (Security.isEmpty(candidate.get("grant_types"))) candidate.put("grant_types", Store.DEFAULT_GRANT_TYPES);
            if (Security.isEmpty(candidate.get("scope"))) candidate.put("scope", store.defaultScope);
            if (Security.isEmpty(candidate.get("token_endpoint_auth_method"))) {
                candidate.put("token_endpoint_auth_method", Store.DEFAULT_AUTH_METHOD);
            }
            validate(candidate);
            store.update(Store.CLIENT_TABLE, id, data);
        });
    }

    @Override
    public void delete(String id) throws Exception {
        store.delete(Store.CLIENT_TABLE, id);
    }

    private static void normalizeOptions(Map<String, String> data) {
        if (data.containsKey("grant_types")) {
            data.put("grant_types", ClientOptions.grantCodes(data.get("grant_types")));
        }
        if (data.containsKey("token_endpoint_auth_method")) {
            data.put("token_endpoint_auth_method",
                    ClientOptions.authMethodCode(data.get("token_endpoint_auth_method")));
        }
    }

    private static int indexOf(String[] fields, String field) {
        for (int i = 0; i < fields.length; i++) {
            if (field.equals(fields[i])) return i;
        }
        return -1;
    }

    private static void validate(Map<String, String> data) {
        String clientSecret = data.get("client_secret");
        String authMethods = data.get("token_endpoint_auth_method");
        java.util.Set<String> methods = Security.split(authMethods);
        if (methods.isEmpty()) methods.addAll(Security.split(Store.DEFAULT_AUTH_METHOD));
        for (String method : methods) {
            if (!Security.split(AUTH_METHODS).contains(method)) {
                throw new IllegalArgumentException("客户端认证方式不合法：" + method + "，可选 client_secret_basic / client_secret_post / none");
            }
        }
        boolean allowsNone = methods.contains("none");
        if (!allowsNone && Security.isEmpty(clientSecret)) {
            throw new IllegalArgumentException("认证方式为 HTTP Basic 或表单提交时，客户端密钥（client_secret）不能为空");
        }

        java.util.Set<String> grants = Security.split(data.get("grant_types"));
        if (grants.isEmpty()) throw new IllegalArgumentException("授予类型不能为空，请至少选择一种");
        for (String grant : grants) {
            if (!Security.split(GRANTS).contains(grant))
                throw new IllegalArgumentException("授予类型不合法：" + grant);
        }
        if (allowsNone && grants.contains("client_credentials")) {
            throw new IllegalArgumentException("公开客户端（none）不能使用 client_credentials 授予");
        }

        java.util.Set<String> redirects = Security.splitRedirects(data.get("redirect_uri"));
        boolean redirectRequired = grants.contains("authorization_code") || grants.contains("implicit");
        if (redirectRequired && redirects.isEmpty()) {
            throw new IllegalArgumentException("授权码/隐式模式至少需要登记一个回调地址（redirect_uri）");
        }
        for (String redirect : redirects) {
            String invalid = Security.validateRedirectUri(redirect);
            if (invalid != null) throw new IllegalArgumentException(invalid);
        }

        java.util.Set<String> scopes = Security.split(data.get("scope"));
        if (scopes.isEmpty()) throw new IllegalArgumentException("授权范围（scope）不能为空");

        validateTtl(data.get("access_token_ttl"), "access_token_ttl");
        validateTtl(data.get("refresh_token_ttl"), "refresh_token_ttl");
    }

    private static void validateTtl(String value, String name) {
        if (Security.isEmpty(value)) return;
        try {
            if (Long.parseLong(value) <= 0) throw new IllegalArgumentException(name + " 必须大于 0");
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " 必须是正整数");
        }
    }

    static String keyword(Map<String, String> query, String column) {
        if (query == null) return "";
        String keyword = query.get(column);
        return keyword == null ? "" : keyword.trim();
    }
}
