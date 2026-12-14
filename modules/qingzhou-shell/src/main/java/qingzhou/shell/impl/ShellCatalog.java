package qingzhou.shell.impl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.logger.Logger;
import qingzhou.shell.impl.ShellCommand.Os;

/**
 * 命令目录：内建基线 + 配置文件自定义命令（按 mtime 热加载；内建优先，自定义无法覆盖内建）。
 */
final class ShellCatalog {
    private static final String FILE_NAME = "shell-commands.conf";

    private final Path file;
    private final Logger logger;
    private long lastModified = -1;
    private Map<String, ShellCommand> custom = new LinkedHashMap<>();

    ShellCatalog(Path confDir, Logger logger) {
        this.file = confDir.resolve(FILE_NAME);
        this.logger = logger;
    }

    // 内建目录按目标 OS 过滤后合并自定义命令
    synchronized Map<String, ShellCommand> commands(Os os) {
        reloadIfChanged();
        Map<String, ShellCommand> merged = new LinkedHashMap<>(ShellCommand.forOs(os));
        merged.putAll(custom);
        return merged;
    }

    private void reloadIfChanged() {
        long mtime;
        try {
            mtime = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (IOException e) {
            return; // 读 mtime 失败：保持现状
        }
        if (mtime == lastModified) return;
        lastModified = mtime;
        custom = load();
    }

    private Map<String, ShellCommand> load() {
        if (!Files.isRegularFile(file)) return new LinkedHashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.warn("read " + FILE_NAME + " failed: " + e.getClass().getSimpleName());
            return custom; // 读失败保留上一份
        }

        Map<String, ShellCommand> map = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) continue;

            ShellCommand command = ShellCommand.of(line.split("\\s+"));
            String name = command.argv.get(0);
            try {
                ShellCommand.validate(command);
            } catch (IllegalArgumentException e) {
                skip(i, name, e.getMessage());
                continue;
            }
            if (ShellCommand.forOs(Os.LINUX).containsKey(name) || ShellCommand.forOs(Os.WINDOWS).containsKey(name)) {
                skip(i, name, "duplicate builtin command");
                continue;
            }
            map.put(name, command);
        }
        return map;
    }

    private void skip(int line, String name, String reason) {
        logger.warn("skip " + FILE_NAME + " line " + (line + 1) + " (" + name + "): " + reason);
    }
}
