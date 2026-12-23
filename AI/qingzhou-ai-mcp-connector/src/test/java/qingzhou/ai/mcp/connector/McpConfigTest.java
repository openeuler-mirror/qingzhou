package qingzhou.ai.mcp.connector;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.crypto.Cipher;
import qingzhou.crypto.Crypto;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;

/**
 * 加载期校验用例：不兼容条目须在 load 阶段被跳过并给出明确原因，不留到运行期含糊失败
 */
public class McpConfigTest {
    private final List<String> warnings = new ArrayList<>();

    @BeforeMethod
    public void resetWarnings() {
        warnings.clear();
    }

    @Test
    public void loadValidHttpServer() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"demo\":{"
                + "\"url\":\"https://example.com/mcp\","
                + "\"description\":\"示例\","
                + "\"headers\":{\"Authorization\":\"Bearer plain:token\",\"X-Api-Key\":\"abc\"}}}}");
        Assert.assertEquals(configs.size(), 1);
        McpConfig config = configs.get(0);
        Assert.assertEquals(config.id, "demo");
        Assert.assertEquals(config.url, "https://example.com/mcp");
        Assert.assertEquals(config.description, "示例");
        Assert.assertEquals(config.headers.get("Authorization"), "Bearer token"); // plain: 前缀被剥掉
        Assert.assertEquals(config.headers.get("X-Api-Key"), "abc"); // 非 Bearer header 原样透传
        Assert.assertFalse(config.isTrustAllCertificates);
        Assert.assertTrue(warnings.isEmpty());
    }

    @Test
    public void disabledServerIsSkippedSilently() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"demo\":{"
                + "\"enabled\":false,\"url\":\"https://example.com/mcp\"}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertTrue(warnings.isEmpty()); // 显式下线不是错误，不产生告警
    }

    @Test
    public void claudeHttpTypeIsAcceptedAsIs() throws Exception {
        // Claude 风格的 URL 型配置可原样粘贴：type 被识别，多余字段无副作用
        List<McpConfig> configs = load("{\"mcpServers\":{\"remote\":{"
                + "\"type\":\"http\",\"url\":\"https://example.com/mcp\"}}}");
        Assert.assertEquals(configs.size(), 1);
        Assert.assertTrue(warnings.isEmpty());
    }

    @Test
    public void streamableHttpTypeIsAccepted() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"a\":{"
                + "\"type\":\"streamable-http\",\"url\":\"https://a.example.com/mcp\"},"
                + "\"b\":{\"type\":\"streamable_http\",\"url\":\"https://b.example.com/mcp\"}}}");
        Assert.assertEquals(configs.size(), 2);
        Assert.assertTrue(warnings.isEmpty());
    }

    @Test
    public void stdioEntryIsSkippedWithReason() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"fs\":{"
                + "\"command\":\"npx\",\"args\":[\"-y\",\"@modelcontextprotocol/server-filesystem\"],"
                + "\"env\":{\"KEY\":\"v\"}}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("[fs]"));
        Assert.assertTrue(warnings.get(0).contains("stdio"));
        Assert.assertTrue(warnings.get(0).contains("gateway proxy"));
    }

    @Test
    public void sseTypeIsSkippedWithReason() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"legacy\":{"
                + "\"type\":\"sse\",\"url\":\"https://example.com/sse\"}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("unsupported type [sse]"));
        Assert.assertTrue(warnings.get(0).contains("Streamable HTTP"));
    }

    @Test
    public void stdioTypeIsSkippedEvenWithUrl() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"x\":{"
                + "\"type\":\"stdio\",\"url\":\"https://example.com/mcp\"}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("unsupported type [stdio]"));
    }

    @Test
    public void missingUrlIsSkippedWithReason() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{\"nourl\":{\"description\":\"忘了写 url\"}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("missing url"));
    }

    @Test
    public void invalidUrlIsSkippedWithReason() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{"
                + "\"ftp\":{\"url\":\"ftp://example.com/mcp\"},"
                + "\"broken\":{\"url\":\"not a url\"},"
                + "\"nohost\":{\"url\":\"http://\"}}}");
        Assert.assertTrue(configs.isEmpty());
        Assert.assertEquals(warnings.size(), 3);
        for (String warning : warnings) {
            Assert.assertTrue(warning.contains("invalid url"));
        }
    }

    @Test
    public void invalidEntryDoesNotAffectValidOnes() throws Exception {
        List<McpConfig> configs = load("{\"mcpServers\":{"
                + "\"bad\":{\"command\":\"npx\"},"
                + "\"good\":{\"url\":\"https://example.com/mcp\"}}}");
        Assert.assertEquals(configs.size(), 1);
        Assert.assertEquals(configs.get(0).id, "good");
        Assert.assertEquals(warnings.size(), 1);
    }

    @Test
    public void missingMcpServersReturnsEmpty() throws Exception {
        Assert.assertTrue(load("{}").isEmpty());
        Assert.assertTrue(warnings.isEmpty());
    }

    private List<McpConfig> load(String jsonText) throws Exception {
        Path file = Files.createTempFile("mcp-config-test", ".json");
        try {
            Files.write(file, jsonText.getBytes(StandardCharsets.UTF_8));
            JsonImpl json = new JsonImpl();
            json.init(); // @Activate
            return McpConfig.load(file, json, stubCrypto(), recordingLogger());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /**
     * 只覆盖 Bearer 凭证路径：tryDecrypt 剥掉 plain: 前缀，其余原样返回，不依赖密钥文件
     */
    private Crypto stubCrypto() {
        Cipher cipher = (Cipher) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Cipher.class}, (proxy, method, args) -> {
                    if ("tryDecrypt".equals(method.getName())) {
                        String s = (String) args[0];
                        return s != null && s.startsWith(Cipher.PLAIN_PREFIX_MARKER)
                                ? s.substring(Cipher.PLAIN_PREFIX_MARKER.length()) : s;
                    }
                    return objectMethodDefault(proxy, method.getName(), args);
                });
        return (Crypto) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Crypto.class}, (proxy, method, args) ->
                "getGlobalCipher".equals(method.getName()) ? cipher
                        : objectMethodDefault(proxy, method.getName(), args));
    }

    private Logger recordingLogger() {
        return (Logger) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Logger.class}, (proxy, method, args) -> {
                    if ("warn".equals(method.getName()) && args != null && args.length > 0) {
                        warnings.add(String.valueOf(args[0]));
                        return null;
                    }
                    if (method.getName().startsWith("is") && method.getReturnType() == boolean.class) return false;
                    return objectMethodDefault(proxy, method.getName(), args);
                });
    }

    private static Object objectMethodDefault(Object proxy, String name, Object[] args) {
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name)) return args != null && args.length > 0 && proxy == args[0];
        if ("toString".equals(name)) return "stub";
        return null;
    }
}