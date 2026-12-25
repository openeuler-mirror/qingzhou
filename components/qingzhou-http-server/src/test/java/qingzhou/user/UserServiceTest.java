package qingzhou.user;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.impl.CryptoImpl;
import qingzhou.logger.Logger;
import qingzhou.xml.impl.XmlImpl;

public class UserServiceTest {
    private static final String PASSWORD = "seed-pass-123";

    @Test
    public void loadsUsersFromXmlOnceAndVerifiesCredentials() throws Exception {
        Fixture fixture = new Fixture();
        String digest = fixture.digest(PASSWORD);
        StringBuilder longNameBuilder = new StringBuilder();
        for (int i = 0; i < 129; i++) longNameBuilder.append('a');
        String longName = longNameBuilder.toString();
        fixture.writeUsers("<users>"
                + "<user name=\"RootAdmin\" password=\"" + digest + "\" roles=\"admin, ops,admin\"/>"
                + "<user name=\"alice\" password=\"" + fixture.digest("alice-pass-1") + "\" roles=\"dev\"/>"
                + "<user name=\"bob\" password=\"" + fixture.digest("bob-pass-1") + "\" roles=\"dev\" enabled=\"false\"/>"
                + "<user name=\"carol\" password=\"" + fixture.digest("carol-pass-1") + "\" roles=\"ops\" totpSecret=\"plain:SECRET\"/>"
                + "<user name=\"noroles\" password=\"" + fixture.digest("noroles-pass-1") + "\"/>"
                + "<user name=\"RootAdmin\" password=\"" + fixture.digest("other-pass-1") + "\" roles=\"dev\"/>"
                + "<user password=\"" + digest + "\" roles=\"admin\"/>"
                + "<user name=\"" + longName + "\" password=\"" + digest + "\" roles=\"admin\"/>"
                + "</users>");
        UserService service = fixture.newService();

        Properties admin = service.authenticate("RootAdmin", PASSWORD);
        Assert.assertNotNull(admin);
        Assert.assertEquals(UserService.roles(admin), new String[]{"admin", "ops"});
        Assert.assertEquals(admin.getProperty("enabled"), "true");
        Assert.assertNull(service.authenticate("RootAdmin", "other-pass-1")); // 同名节点只取第一个
        Assert.assertNull(service.authenticate("rootadmin", PASSWORD));
        Assert.assertNull(service.authenticate("RootAdmin", "wrong-pass-123"));
        Assert.assertNull(service.authenticate(null, PASSWORD));
        Assert.assertNotNull(service.authenticate("alice", "alice-pass-1"));
        Assert.assertNull(service.authenticate("bob", "bob-pass-1")); // 禁用账号
        Properties carol = service.authenticate("carol", "carol-pass-1");
        Assert.assertNotNull(carol);
        Assert.assertEquals(carol.getProperty("totpSecret"), "plain:SECRET");
        Assert.assertEquals(UserService.roles(service.authenticate("noroles", "noroles-pass-1")).length, 0);
        Assert.assertNull(service.authenticate(longName, PASSWORD));
        Assert.assertNull(service.authenticate("alice", null));

        String fingerprint = service.credentialFingerprint(admin);
        Assert.assertNotNull(service.verifySessionUser("RootAdmin", fingerprint));
        Assert.assertNull(service.verifySessionUser("RootAdmin", "wrong-fingerprint"));
        Assert.assertNull(service.verifySessionUser("nobody", fingerprint));

        // 读取后缓存在内存，改文件不影响运行中的实例，重启后生效
        fixture.writeUsers("<users><user name=\"alice\" password=\"" + fixture.digest("alice-pass-2") + "\" roles=\"dev\"/></users>");
        Assert.assertNotNull(service.authenticate("alice", "alice-pass-1"));
        UserService restarted = fixture.newService();
        Assert.assertNull(restarted.authenticate("RootAdmin", PASSWORD));
        Assert.assertNull(restarted.authenticate("alice", "alice-pass-1"));
        Properties changed = restarted.authenticate("alice", "alice-pass-2");
        Assert.assertNotNull(changed);
        Assert.assertNull(restarted.verifySessionUser("alice", fingerprint));

        // 重启改密后旧令牌指纹失效
        Properties aliceChanged = restarted.authenticate("alice", "alice-pass-2");
        Assert.assertNotNull(restarted.verifySessionUser("alice", restarted.credentialFingerprint(aliceChanged)));
    }

    @Test
    public void missingOrInvalidUsersFile() throws Exception {
        Fixture fixture = new Fixture();
        UserService noFile = fixture.newService();
        Assert.assertNull(noFile.authenticate("RootAdmin", PASSWORD));
        Assert.assertNull(noFile.verifySessionUser("RootAdmin", "fingerprint"));

        fixture.writeUsers("<users><user name=\"RootAdmin\" roles=\"admin\"/></users>");
        Assert.assertNull(fixture.newService().authenticate("RootAdmin", PASSWORD));

        fixture.writeUsers("<users><user name=\"broken\"");
        try {
            fixture.newService();
            Assert.fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
        }
    }

    private static final class Fixture {
        final File instanceDir;
        final CryptoImpl crypto = new CryptoImpl();

        Fixture() throws Exception {
            instanceDir = Files.createTempDirectory("qingzhou-user-xml-test").toFile();
            Files.createDirectories(new File(instanceDir, "conf").toPath());
            Map<String, String> cryptoConfig = new HashMap<>();
            cryptoConfig.put("qingzhou.instance", instanceDir.getAbsolutePath());
            crypto.init(cryptoConfig);
        }

        String digest(String plain) {
            return crypto.getMessageDigest().digest(plain);
        }

        void writeUsers(String xml) throws Exception {
            Files.write(new File(instanceDir, "conf/users.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));
        }

        UserService newService() throws Exception {
            XmlImpl xml = new XmlImpl();
            xml.init();
            UserService service = new UserService();
            setField(service, "xml", xml);
            setField(service, "crypto", crypto);
            setField(service, "logger", noOpLogger());
            Map<String, String> config = new HashMap<>();
            config.put("qingzhou.instance", instanceDir.getAbsolutePath());
            service.init(config);
            return service;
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
}