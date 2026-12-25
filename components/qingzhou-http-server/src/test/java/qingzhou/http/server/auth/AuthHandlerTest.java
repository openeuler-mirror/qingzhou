package qingzhou.http.server.auth;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import qingzhou.logger.audit.AuditLogger;
import qingzhou.store.Cache;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;
import qingzhou.store.impl.memory.MemoryCache;
import qingzhou.store.impl.memory.MemoryStore;
import qingzhou.user.UserService;
import qingzhou.xml.impl.XmlImpl;

public class AuthHandlerTest {
    @Test
    public void verifiesCredentialsAndTotpFromUsersXml() throws Exception {
        File instanceDir = Files.createTempDirectory("qingzhou-auth-handler-test").toFile();
        File conf = new File(instanceDir, "conf");
        Assert.assertTrue(conf.mkdirs());
        Files.write(new File(conf, "secret-key.properties").toPath(),
                ("global=" + Base64.getEncoder().encodeToString(new byte[32]) + "\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> cryptoConfig = new HashMap<>();
        cryptoConfig.put("qingzhou.instance", instanceDir.getAbsolutePath());
        cryptoConfig.put("global_cipher_key_name", "global");
        CryptoImpl crypto = new CryptoImpl();
        crypto.init(cryptoConfig);
        String totpSecret = crypto.getTotp().generateKey();
        String xml = "<users>"
                + "<user name=\"alice\" password=\"" + crypto.getMessageDigest().digest("alice-pass-1") + "\" roles=\"dev\"/>"
                + "<user name=\"bob\" password=\"" + crypto.getMessageDigest().digest("bob-pass-1") + "\" roles=\"dev\" enabled=\"false\"/>"
                + "<user name=\"totp\" password=\"" + crypto.getMessageDigest().digest("totp-pass-1")
                + "\" roles=\"ops\" totpSecret=\"plain:" + totpSecret + "\"/>"
                + "</users>";
        Files.write(new File(conf, "users.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));

        XmlImpl xmlComponent = new XmlImpl();
        xmlComponent.init();
        Logger logger = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[]{Logger.class},
                (proxy, method, args) -> method.getReturnType() == boolean.class ? false : null);
        UserService userService = new UserService();
        setField(userService, "xml", xmlComponent);
        setField(userService, "crypto", crypto);
        setField(userService, "logger", logger);
        Map<String, String> userConfig = new HashMap<>();
        userConfig.put("qingzhou.instance", instanceDir.getAbsolutePath());
        userService.init(userConfig);

        AuthHandler handler = new AuthHandler(crypto, userService, new HashMap<>());

        Method verifyCredentials = AuthHandler.class.getDeclaredMethod("verifyCredentials", String.class, String.class);
        verifyCredentials.setAccessible(true);
        Properties alice = (Properties) verifyCredentials.invoke(handler, "alice", "alice-pass-1");
        Assert.assertNotNull(alice);
        Assert.assertEquals(UserService.roles(alice), new String[]{"dev"});
        Assert.assertNull(verifyCredentials.invoke(handler, "alice", "wrong-pass"));
        Assert.assertNull(verifyCredentials.invoke(handler, "bob", "bob-pass-1"));
        Assert.assertNull(verifyCredentials.invoke(handler, "nobody", "alice-pass-1"));
        Assert.assertNull(verifyCredentials.invoke(handler, null, "alice-pass-1"));
        Assert.assertNotNull(verifyCredentials.invoke(handler, "totp", "totp-pass-1"));

        Method verifyCode = AuthHandler.class.getDeclaredMethod("verifyCode", String.class, String.class, HttpResponse.class);
        verifyCode.setAccessible(true);
        String code = crypto.getTotp().getCode(totpSecret);
        Assert.assertEquals(verifyCode.invoke(handler, "plain:" + totpSecret, code, null), true);

        HttpResponse response = (HttpResponse) Proxy.newProxyInstance(HttpResponse.class.getClassLoader(),
                new Class<?>[]{HttpResponse.class}, (proxy, method, args) -> {
                    if (method.getReturnType() == HttpResponse.class) return proxy;
                    return null;
                });
        String wrongCode = code.equals("000000") ? "111111" : "000000";
        Assert.assertEquals(verifyCode.invoke(handler, "plain:" + totpSecret, wrongCode, response), false);
    }

    @Test
    public void loginIssuesLocalSessionAndRequiresValidTotp() throws Exception {
        File instanceDir = Files.createTempDirectory("qingzhou-auth-login-test").toFile();
        File conf = new File(instanceDir, "conf");
        Assert.assertTrue(conf.mkdirs());
        Files.write(new File(conf, "secret-key.properties").toPath(),
                ("global=" + Base64.getEncoder().encodeToString(new byte[32]) + "\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> cryptoConfig = new HashMap<>();
        cryptoConfig.put("qingzhou.instance", instanceDir.getAbsolutePath());
        cryptoConfig.put("global_cipher_key_name", "global");
        CryptoImpl crypto = new CryptoImpl();
        crypto.init(cryptoConfig);
        String totpSecret = crypto.getTotp().generateKey();
        String xml = "<users>"
                + "<user name=\"alice\" password=\"" + crypto.getMessageDigest().digest("alice-pass-1") + "\" roles=\"dev\"/>"
                + "<user name=\"totp\" password=\"" + crypto.getMessageDigest().digest("totp-pass-1")
                + "\" roles=\"ops\" totpSecret=\"plain:" + totpSecret + "\"/>"
                + "<user name=\"bob\" password=\"" + crypto.getMessageDigest().digest("bob-pass-1") + "\" roles=\"dev\" enabled=\"false\"/>"
                + "</users>";
        Files.write(new File(conf, "users.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));

        XmlImpl xmlComponent = new XmlImpl();
        xmlComponent.init();
        Logger logger = noOp(Logger.class);
        UserService userService = new UserService();
        setField(userService, "xml", xmlComponent);
        setField(userService, "crypto", crypto);
        setField(userService, "logger", logger);
        Map<String, String> userConfig = new HashMap<>();
        userConfig.put("qingzhou.instance", instanceDir.getAbsolutePath());
        userService.init(userConfig);

        JsonImpl json = new JsonImpl();
        json.init();
        MemoryStore store = new MemoryStore();
        MemoryCache cache = new MemoryCache();
        TokenService tokenService = new TokenService();
        setField(tokenService, "crypto", crypto);
        setField(tokenService, "json", json);
        setField(tokenService, "logger", logger);
        setField(tokenService, "storeFactory", new StoreFactory() {
            @Override
            public Store getStore(String storeName) {
                return store;
            }

            @Override
            public Cache getCache(String cacheName) {
                return cache;
            }
        });
        setField(tokenService, "userService", userService);
        Map<String, String> tokenConfig = new HashMap<>();
        tokenConfig.put("auth_token_expire_seconds", "1800");
        tokenConfig.put("auth_cookie_secure", "false");
        tokenConfig.put("auth_cookie_samesite", "Strict");
        tokenService.init(tokenConfig);

        AuthHandler handler = new AuthHandler(crypto, userService, new HashMap<>());
        setField(handler, "logger", logger);
        setField(handler, "tokenService", tokenService);
        setField(handler, "auditLogger", noOp(AuditLogger.class));

        Method login = AuthHandler.class.getDeclaredMethod("login", HttpRequest.class, HttpResponse.class);
        login.setAccessible(true);

        // 普通账号登录成功并签发本地令牌
        AtomicReference<String> cookie = new AtomicReference<>();
        HttpResponse loginResponse = response(null, null, cookie);
        login.invoke(handler, request("alice", "alice-pass-1", null), loginResponse);
        String aliceToken = cookieToken(cookie.get());
        Object[] aliceSession = tokenService.verifyToken(aliceToken, request(null, null, null), loginResponse);
        Assert.assertNotNull(aliceSession);
        Assert.assertEquals(aliceSession[0], "alice");
        Assert.assertEquals(aliceSession[1], new String[]{"dev"});

        // TOTP 账号缺少动态码或动态码错误均不签发令牌
        AtomicReference<Integer> status = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> noCodeCookie = new AtomicReference<>();
        login.invoke(handler, request("totp", "totp-pass-1", null), response(status, body, noCodeCookie));
        Assert.assertEquals(status.get(), Integer.valueOf(401));
        Assert.assertEquals(body.get(), "totp code required");
        Assert.assertNull(noCodeCookie.get());

        String wrongCode = crypto.getTotp().getCode(totpSecret).equals("000000") ? "111111" : "000000";
        login.invoke(handler, request("totp", "totp-pass-1", wrongCode), response(status, body, noCodeCookie));
        Assert.assertEquals(status.get(), Integer.valueOf(401));
        Assert.assertEquals(body.get(), "invalid totp code");
        Assert.assertNull(noCodeCookie.get());

        // 正确口令与动态码登录成功，令牌回查账号角色
        AtomicReference<String> totpCookie = new AtomicReference<>();
        String validCode = crypto.getTotp().getCode(totpSecret);
        login.invoke(handler, request("totp", "totp-pass-1", validCode), response(null, null, totpCookie));
        Object[] totpSession = tokenService.verifyToken(cookieToken(totpCookie.get()), request(null, null, null), loginResponse);
        Assert.assertNotNull(totpSession);
        Assert.assertEquals(totpSession[0], "totp");
        Assert.assertEquals(totpSession[1], new String[]{"ops"});

        // 禁用账号与错误口令拒绝登录
        AtomicReference<String> deniedCookie = new AtomicReference<>();
        status.set(null);
        body.set(null);
        login.invoke(handler, request("bob", "bob-pass-1", null), response(status, body, deniedCookie));
        Assert.assertEquals(status.get(), Integer.valueOf(401));
        Assert.assertEquals(body.get(), "invalid username or password");
        Assert.assertNull(deniedCookie.get());
    }

    private static HttpRequest request(String username, String password, String code) {
        Map<String, String> params = new HashMap<>();
        if (username != null) params.put("username", username);
        if (password != null) params.put("password", password);
        if (code != null) params.put("code", code);
        return (HttpRequest) Proxy.newProxyInstance(HttpRequest.class.getClassLoader(), new Class<?>[]{HttpRequest.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getParameter":
                            return params.get(args[0]);
                        case "getRemoteHost":
                            return "127.0.0.1";
                        case "getTraceId":
                            return "trace-test";
                        default:
                            if (method.getReturnType() == boolean.class) return false;
                            if (method.getReturnType() == int.class) return 0;
                            return null;
                    }
                });
    }

    private static HttpResponse response(AtomicReference<Integer> status, AtomicReference<String> body,
                                         AtomicReference<String> capturedCookie) {
        return (HttpResponse) Proxy.newProxyInstance(HttpResponse.class.getClassLoader(),
                new Class<?>[]{HttpResponse.class}, (proxy, method, args) -> {
                    if (method.getName().equals("status") && status != null) status.set((Integer) args[0]);
                    if (method.getName().equals("send") && body != null) body.set((String) args[0]);
                    if (method.getName().equals("addHeader") && args != null && args.length == 2
                            && "Set-Cookie".equals(args[0])) {
                        capturedCookie.set((String) args[1]);
                    }
                    if (method.getReturnType() == HttpResponse.class) return proxy;
                    return null;
                });
    }

    private static String cookieToken(String cookie) {
        Assert.assertNotNull(cookie);
        int start = cookie.indexOf("auth_token=");
        Assert.assertTrue(start >= 0, cookie);
        start += "auth_token=".length();
        int end = cookie.indexOf(';', start);
        return end < 0 ? cookie.substring(start) : cookie.substring(start, end);
    }

    @SuppressWarnings("unchecked")
    private static <T> T noOp(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> method.getReturnType() == boolean.class ? false : null);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}