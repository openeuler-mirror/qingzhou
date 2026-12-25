package qingzhou.http.server.auth;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.impl.CryptoImpl;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.store.Cache;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;
import qingzhou.store.impl.memory.MemoryCache;
import qingzhou.store.impl.memory.MemoryStore;
import qingzhou.user.UserService;
import qingzhou.xml.impl.XmlImpl;

public class TokenServiceSessionTest {
    @Test
    public void localTokenIsRevalidatedAgainstUsersXmlOnEveryRequest() throws Exception {
        MemoryStore store = new MemoryStore();
        MemoryCache cache = new MemoryCache();
        StoreFactory storeFactory = new StoreFactory() {
            @Override
            public Store getStore(String storeName) {
                return store;
            }

            @Override
            public Cache getCache(String cacheName) {
                return cache;
            }
        };
        JsonImpl json = new JsonImpl();
        json.init();
        Path instanceDir = Files.createTempDirectory("qingzhou-user-token-test");
        Path confDir = instanceDir.resolve("conf");
        Files.createDirectories(confDir);
        Files.write(confDir.resolve("secret-key.properties"),
                ("global=" + Base64.getEncoder().encodeToString(new byte[32]) + "\n").getBytes(StandardCharsets.UTF_8));
        CryptoImpl crypto = new CryptoImpl();
        Map<String, String> cryptoConfig = new HashMap<>();
        cryptoConfig.put("qingzhou.instance", instanceDir.toFile().getAbsolutePath());
        crypto.init(cryptoConfig);
        Logger logger = noOpLogger();

        writeUsers(confDir, crypto, "alice", "alice-pass-1", "dev", true);
        UserService userService = newUserService(instanceDir, crypto, logger);

        TokenService tokenService = new TokenService();
        setField(tokenService, "crypto", crypto);
        setField(tokenService, "json", json);
        setField(tokenService, "logger", logger);
        setField(tokenService, "storeFactory", storeFactory);
        setField(tokenService, "userService", userService);
        Map<String, String> tokenConfig = new HashMap<>();
        tokenConfig.put("auth_token_expire_seconds", "1800");
        tokenConfig.put("auth_cookie_secure", "false");
        tokenConfig.put("auth_cookie_samesite", "Strict");
        tokenService.init(tokenConfig);

        HttpRequest request = request();
        AtomicReference<String> cookie = new AtomicReference<>();
        HttpResponse response = response(cookie);

        String token = issueLocalToken(tokenService, userService, "alice", "alice-pass-1", request, response, cookie);
        Object[] verified = tokenService.verifyToken(token, request, response);
        Assert.assertNotNull(verified);
        Assert.assertEquals(verified[0], "alice");
        Assert.assertEquals(verified[1], new String[]{"dev"});

        // 改密后重启，既有令牌立即失效，新口令签发的新令牌有效
        String pass2Digest = crypto.getMessageDigest().digest("alice-pass-2");
        writeUser(confDir, "alice", pass2Digest, "dev", true);
        UserService restarted = newUserService(instanceDir, crypto, logger);
        setField(tokenService, "userService", restarted);
        Assert.assertNull(tokenService.verifyToken(token, request, response));
        String newToken = issueLocalToken(tokenService, restarted, "alice", "alice-pass-2", request, response, cookie);
        Assert.assertNotNull(tokenService.verifyToken(newToken, request, response));

        // 仅改角色（口令摘要未变）时，令牌继续有效且角色取当前值
        writeUser(confDir, "alice", pass2Digest, "ops", true);
        setField(tokenService, "userService", newUserService(instanceDir, crypto, logger));
        Object[] roleChanged = tokenService.verifyToken(newToken, request, response);
        Assert.assertNotNull(roleChanged);
        Assert.assertEquals(roleChanged[1], new String[]{"ops"});

        // 禁用后重启，令牌立即失效
        writeUser(confDir, "alice", pass2Digest, "dev", false);
        setField(tokenService, "userService", newUserService(instanceDir, crypto, logger));
        Assert.assertNull(tokenService.verifyToken(newToken, request, response));

        // 无指纹、错误指纹、未知 source、已过期令牌均拒绝；缺失 source 按 local 处理
        writeUser(confDir, "alice", pass2Digest, "dev", true);
        UserService live = newUserService(instanceDir, crypto, logger);
        setField(tokenService, "userService", live);
        String fingerprint = live.credentialFingerprint(live.authenticate("alice", "alice-pass-2"));
        long future = System.currentTimeMillis() + 60_000L;
        Assert.assertNull(tokenService.verifyToken(crypto.getGlobalCipher().encrypt(
                "{\"u\":\"alice\",\"r\":[\"dev\"],\"s\":\"local\",\"e\":" + future + "}"), request, response));
        Assert.assertNull(tokenService.verifyToken(crypto.getGlobalCipher().encrypt(
                "{\"u\":\"alice\",\"r\":[\"dev\"],\"v\":\"wrong-fingerprint\",\"e\":" + future + "}"), request, response));
        Assert.assertNotNull(tokenService.verifyToken(crypto.getGlobalCipher().encrypt(
                "{\"u\":\"alice\",\"r\":[\"dev\"],\"v\":\"" + fingerprint + "\",\"e\":" + future + "}"), request, response));
        Assert.assertNull(tokenService.verifyToken(crypto.getGlobalCipher().encrypt(
                "{\"u\":\"alice\",\"r\":[\"dev\"],\"s\":\"other\",\"v\":\"" + fingerprint + "\",\"e\":" + future + "}"),
                request, response));
        Assert.assertNull(tokenService.verifyToken(crypto.getGlobalCipher().encrypt(
                "{\"u\":\"alice\",\"r\":[\"dev\"],\"s\":\"local\",\"v\":\"" + fingerprint + "\",\"e\":"
                        + (System.currentTimeMillis() - 1000L) + "}"), request, response));

        String liveToken = issueLocalToken(tokenService, live, "alice", "alice-pass-2", request, response, cookie);
        Assert.assertNotNull(tokenService.verifyToken(liveToken, request, response));
        setField(tokenService, "userService", null);
        Assert.assertNull(tokenService.verifyToken(liveToken, request, response));

        // 外部身份令牌不带指纹、也不回查本地用户，是 OAuth 用户的正常通路
        tokenService.sendToken("sso-user", new String[]{"viewer"}, TokenService.SOURCE_EXTERNAL, "", request, response);
        Object[] external = tokenService.verifyToken(tokenInCookie(cookie), request, response);
        Assert.assertNotNull(external);
        Assert.assertEquals(external[0], "sso-user");
        Assert.assertEquals(external[1], new String[]{"viewer"});
    }

    private static void writeUsers(Path confDir, CryptoImpl crypto, String username, String password,
                                   String roles, boolean enabled) throws Exception {
        writeUser(confDir, username, crypto.getMessageDigest().digest(password), roles, enabled);
    }

    private static void writeUser(Path confDir, String username, String passwordDigest, String roles,
                                  boolean enabled) throws Exception {
        String xml = "<users><user name=\"" + username + "\" password=\"" + passwordDigest
                + "\" roles=\"" + roles + "\" enabled=\"" + enabled + "\"/></users>";
        Files.write(confDir.resolve("users.xml"), xml.getBytes(StandardCharsets.UTF_8));
    }

    private static UserService newUserService(Path instanceDir, CryptoImpl crypto, Logger logger) throws Exception {
        XmlImpl xml = new XmlImpl();
        xml.init();
        UserService service = new UserService();
        setField(service, "xml", xml);
        setField(service, "crypto", crypto);
        setField(service, "logger", logger);
        Map<String, String> config = new HashMap<>();
        config.put("qingzhou.instance", instanceDir.toFile().getAbsolutePath());
        service.init(config);
        return service;
    }

    private static String issueLocalToken(TokenService tokenService, UserService userService, String username,
                                          String password, HttpRequest request, HttpResponse response,
                                          AtomicReference<String> cookie) {
        cookie.set(null);
        Properties account = userService.authenticate(username, password);
        tokenService.sendToken(account.getProperty("name"), UserService.roles(account), TokenService.SOURCE_LOCAL,
                userService.credentialFingerprint(account), request, response);
        return tokenInCookie(cookie);
    }

    private static String tokenInCookie(AtomicReference<String> cookie) {
        String value = cookie.get();
        Assert.assertNotNull(value);
        int start = value.indexOf("auth_token=");
        Assert.assertTrue(start >= 0, value);
        start += "auth_token=".length();
        int end = value.indexOf(';', start);
        return end < 0 ? value.substring(start) : value.substring(start, end);
    }

    private static HttpRequest request() {
        return (HttpRequest) Proxy.newProxyInstance(HttpRequest.class.getClassLoader(), new Class<?>[]{HttpRequest.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getRemoteHost")) return "127.0.0.1";
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }

    private static HttpResponse response(AtomicReference<String> captured) {
        return (HttpResponse) Proxy.newProxyInstance(HttpResponse.class.getClassLoader(), new Class<?>[]{HttpResponse.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("addHeader") && args != null && args.length == 2
                            && "Set-Cookie".equals(args[0])) {
                        captured.set((String) args[1]);
                    }
                    if (method.getReturnType() == HttpResponse.class) return proxy;
                    return null;
                });
    }

    private static Logger noOpLogger() {
        return (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[]{Logger.class},
                (proxy, method, args) -> method.getReturnType() == boolean.class ? false : null);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}