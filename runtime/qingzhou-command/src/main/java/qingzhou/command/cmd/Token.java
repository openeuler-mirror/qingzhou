package qingzhou.command.cmd;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import qingzhou.command.ConsoleInput;
import qingzhou.command.Processor;
import qingzhou.crypto.Crypto;
import qingzhou.http.server.auth.TokenService;
import qingzhou.json.impl.JsonImpl;
import qingzhou.user.UserService;
import qingzhou.xml.impl.XmlImpl;

/**
 * 按 conf/users.xml 校验账号口令后签发本地账号令牌，令牌载荷与登录接口一致。
 */
public class Token extends Processor {
    private static final int DEFAULT_EXPIRE_DAYS = 30;
    private static final int MAX_EXPIRE_DAYS = 365;
    private static final long MILLIS_PER_DAY = 24L * 60 * 60 * 1000;
    private static final DateTimeFormatter EXPIRE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public String name() {
        return "token";
    }

    @Override
    public String info() {
        return "Create a token for a conf/users.xml account. Usage: token <instance>";
    }

    @Override
    public String[] supportedArgs() {
        return new String[]{"<instance>"};
    }

    @Override
    public void doCommandLine(String[] args) throws Exception {
        File instanceDir = initInstance(args);
        if (instanceDir == null) return;

        Crypto crypto = createCrypto(instanceDir, globalCipherKeyName(instanceDir));
        Properties account = verifyUser(instanceDir, crypto);
        if (account == null) return;

        long expireAt = readExpireAt();
        if (expireAt <= 0) return;

        String fingerprint = UserService.credentialFingerprint(crypto.getMessageDigest(), account);
        String token = createToken(crypto, account, fingerprint, expireAt);
        log("Token (user: " + account.getProperty("name") + ", roles: " + String.join(",", UserService.roles(account)) + ") expires at "
                + EXPIRE_TIME.format(Instant.ofEpochMilli(expireAt).atZone(ZoneId.systemDefault())));
        log(token + "\nUse it in the remote client as header [Authorization: Bearer <token>].");
    }

    private Properties verifyUser(File instanceDir, Crypto crypto) throws Exception {
        String username = ConsoleInput.readLine("Username: ");
        if (username == null) return null;

        char[] password = ConsoleInput.readPassword("Password: ");
        if (password == null) return null;
        try {
            Properties account = findUser(new File(instanceDir, "conf/users.xml"), username.trim());
            if (account == null || !crypto.getMessageDigest().matches(new String(password), account.getProperty("password"))) {
                log("invalid username or password");
                return null;
            }
            if ("false".equalsIgnoreCase(account.getProperty("enabled"))) {
                log("account is disabled");
                return null;
            }
            return verifyTotp(crypto, account) ? account : null;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private Properties findUser(File file, String username) {
        if (!file.isFile()) {
            log("users file not found: " + file);
            return null;
        }
        try {
            XmlImpl xml = new XmlImpl();
            xml.init();
            for (Properties node : xml.parse(file).getNodes("/users/user")) {
                String name = UserService.normalize(node);
                if (name != null && name.equals(username)) return node;
            }
        } catch (Exception e) {
            log("failed to load users file: " + file + " (" + e.getMessage() + ")");
        }
        return null;
    }

    private boolean verifyTotp(Crypto crypto, Properties account) {
        String totpSecret = account.getProperty("totpSecret");
        if (totpSecret == null) return true;
        String code = ConsoleInput.readLine("TOTP code: ");
        if (code == null) return false;
        try {
            String secret = crypto.getGlobalCipher().tryDecrypt(totpSecret, "conf/users.xml totpSecret");
            if (crypto.getTotp().verifyCodeWithReplayGuard(secret, code.trim())) return true;
        } catch (Exception ignored) {
        }
        log("invalid totp code");
        return false;
    }

    private long readExpireAt() {
        while (true) {
            String input = ConsoleInput.readLine("Expire in days (1-" + MAX_EXPIRE_DAYS + ", default " + DEFAULT_EXPIRE_DAYS + "): ");
            if (input == null) return -1;
            String text = input.trim();
            int days;
            try {
                days = text.isEmpty() ? DEFAULT_EXPIRE_DAYS : Integer.parseInt(text);
            } catch (NumberFormatException e) {
                days = 0;
            }
            if (days >= 1 && days <= MAX_EXPIRE_DAYS) return System.currentTimeMillis() + days * MILLIS_PER_DAY;
            log("invalid days, input 1-" + MAX_EXPIRE_DAYS);
        }
    }

    private String createToken(Crypto crypto, Properties account, String fingerprint, long expireAt) throws Exception {
        JsonImpl json = new JsonImpl();
        json.init();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("u", account.getProperty("name"));
        payload.put("r", UserService.roles(account));
        payload.put("s", TokenService.SOURCE_LOCAL);
        payload.put("v", fingerprint);
        payload.put("e", expireAt);
        return crypto.getGlobalCipher().encrypt(json.toJson(payload));
    }
}
