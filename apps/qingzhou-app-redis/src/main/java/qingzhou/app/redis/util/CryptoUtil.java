package qingzhou.app.redis.util;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM 加解密。密钥持久化到实例 data 目录下的本地密钥文件，
 * 缺失时自动生成随机密钥（尽力收紧文件权限）。密文格式为 Base64(iv || ciphertext+tag)。
 */
public class CryptoUtil {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int KEY_LENGTH = 32; // AES-256
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;

    public CryptoUtil(File keyFile) {
        this.key = loadOrCreateKey(keyFile);
    }

    public String encrypt(String plaintext) throws Exception {
        if (plaintext == null || plaintext.isEmpty()) {
            return plaintext;
        }
        byte[] iv = new byte[IV_LENGTH];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes("UTF-8"));
        byte[] combined = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
        return Base64.getEncoder().encodeToString(combined);
    }

    public String decrypt(String base64) throws Exception {
        if (base64 == null || base64.isEmpty()) {
            return base64;
        }
        byte[] combined = Base64.getDecoder().decode(base64);
        if (combined.length < IV_LENGTH) {
            throw new Exception("密文格式错误");
        }
        byte[] iv = Arrays.copyOfRange(combined, 0, IV_LENGTH);
        byte[] encrypted = Arrays.copyOfRange(combined, IV_LENGTH, combined.length);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        byte[] decrypted = cipher.doFinal(encrypted);
        return new String(decrypted, "UTF-8");
    }

    private static byte[] loadOrCreateKey(File keyFile) {
        try {
            if (keyFile.isFile()) {
                byte[] existing = Files.readAllBytes(keyFile.toPath());
                if (existing.length == KEY_LENGTH) {
                    return existing;
                }
                // 密钥文件损坏（长度不符）：先备份再重建，避免旧密文彻底不可逆
                backupCorruptKey(keyFile);
            }
            byte[] newKey = new byte[KEY_LENGTH];
            RANDOM.nextBytes(newKey);
            if (keyFile.getParentFile() != null) {
                keyFile.getParentFile().mkdirs();
            }
            Files.write(keyFile.toPath(), newKey);
            // 尽力收紧权限（Windows 下语义有限，但仍做）
            keyFile.setReadable(true, true);
            keyFile.setWritable(true, true);
            keyFile.setExecutable(false, false);
            return newKey;
        } catch (Exception e) {
            throw new IllegalStateException("初始化加密密钥失败: " + e.getMessage(), e);
        }
    }

    private static void backupCorruptKey(File keyFile) {
        try {
            File backup = new File(keyFile.getParentFile(), keyFile.getName() + ".corrupt");
            Files.move(keyFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
            // 备份失败不阻断重建
        }
    }
}
