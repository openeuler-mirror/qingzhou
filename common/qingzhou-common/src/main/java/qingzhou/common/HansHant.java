package qingzhou.common;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 简体字到繁体字的逐字映射：词表随模块分发，加载后以不可变快照整体替换引用，避免并发读看到半填充状态。
 * 只做字形转换，不判断语境与词汇；词表未收录的字符原样保留。
 */
public final class HansHant {
    // 词表资源：首行为简体、次行为繁体，两行逐字对齐
    private static final String DICTIONARY = "/qingzhou/common/hans_hant.txt";
    private static volatile Map<Character, Character> dictionary;

    private HansHant() {
    }

    /**
     * 加载词表，幂等；词表损坏时在建表期一次抛出，不发布半成品。
     */
    public static void load() {
        if (dictionary != null) return;

        synchronized (HansHant.class) {
            if (dictionary != null) return;

            List<String> lines = readDictionary();
            if (lines.size() != 2) {
                throw new IllegalStateException(DICTIONARY + " must contain exactly 2 lines, but was " + lines.size());
            }

            String hans = lines.get(0);
            String hant = lines.get(1);
            if (hans.length() != hant.length()) {
                throw new IllegalStateException(DICTIONARY + " lines must be aligned character by character with equal length");
            }

            Map<Character, Character> mapping = new HashMap<>(hans.length() * 2);
            for (int i = 0; i < hans.length(); i++) {
                if (mapping.put(hans.charAt(i), hant.charAt(i)) != null) {
                    throw new IllegalStateException("duplicate character '" + hans.charAt(i) + "' in " + DICTIONARY);
                }
            }
            dictionary = Collections.unmodifiableMap(mapping);
        }
    }

    /**
     * 逐字转换为繁体；未收录的字符原样保留，入参为 null 时返回 null。
     */
    public static String toHant(String hans) {
        if (hans == null) return null;

        if (dictionary == null) load();

        Map<Character, Character> mapping = dictionary;
        StringBuilder hant = new StringBuilder(hans.length());
        for (int i = 0; i < hans.length(); i++) {
            char source = hans.charAt(i);
            Character target = mapping.get(source);
            hant.append(target == null ? source : target);
        }
        return hant.toString();
    }

    private static List<String> readDictionary() {
        try (InputStream inputStream = HansHant.class.getResourceAsStream(DICTIONARY)) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    Objects.requireNonNull(inputStream, DICTIONARY), StandardCharsets.UTF_8));
            List<String> lines = new ArrayList<>(2);
            for (String line; (line = reader.readLine()) != null; ) {
                lines.add(line);
            }
            return lines;
        } catch (IOException e) {
            throw new IllegalStateException("failed to read " + DICTIONARY, e);
        }
    }
}
