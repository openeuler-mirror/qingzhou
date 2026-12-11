package qingzhou.registry.impl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.logger.Logger;
import qingzhou.registry.BuiltinShellCatalog;
import qingzhou.registry.ShellCommand;
import qingzhou.registry.ShellCommandValidator;

/**
 * WebShell 命令目录聚合（中心侧唯一入口）：内建目录（fail-closed 基线）+ 配置文件自定义命令。
 * 配置文件真源 = instances/&lt;实例&gt;/conf/shell-commands.conf，每行一条「命令 参数...」，
 * '#' 注释、无 OS 前缀；命令在目标系统不存在时自然返回 127，故无需按 OS 分节。
 * 文件 mtime 变化即热加载，无需重启；非法 / 危险 / 与内建重名的行被忽略，内建目录不受影响。
 */
@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = ShellCatalogStore.class)
public class ShellCatalogStore {
    private static final String FILE_NAME = "shell-commands.conf";
    private static final long DEFAULT_TIMEOUT_MILLIS = 10_000;

    @Reference
    private Logger logger;

    private Path file;
    private long lastModified = -1;
    private Map<String, ShellCommand> custom = new LinkedHashMap<>();

    @Activate
    public void start(Map<String, String> config) {
        String instanceDir = config.get("qingzhou.instance");
        if (instanceDir == null || instanceDir.isEmpty()) {
            throw new IllegalArgumentException("missing qingzhou.instance");
        }
        file = Paths.get(instanceDir, "conf", FILE_NAME);
        reloadIfChanged();
    }

    /** 内建目录按目标 OS 过滤后，再合并自定义命令；内建优先，自定义无法覆盖内建。 */
    public synchronized Map<String, ShellCommand> merged(String os) {
        reloadIfChanged();
        Map<String, ShellCommand> merged = new LinkedHashMap<>(BuiltinShellCatalog.forOs(os));
        merged.putAll(custom);
        return merged;
    }

    private synchronized void reloadIfChanged() {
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
        Map<String, ShellCommand> map = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return map;
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn("read shell-commands.conf failed: " + e.getClass().getSimpleName());
            return custom; // 读失败保留上一份
        }

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] tokens = line.split("\\s+");
            String name = tokens[0];
            String[] argv = new String[tokens.length];
            System.arraycopy(tokens, 0, argv, 0, tokens.length);

            ShellCommand command = ShellCommand.of(name, DEFAULT_TIMEOUT_MILLIS, argv);
            try {
                ShellCommandValidator.validate(command);
            } catch (IllegalArgumentException e) {
                warn("skip shell-commands.conf line " + (i + 1) + " (" + name + "): " + e.getMessage());
                continue;
            }
            if (BuiltinShellCatalog.forOs("linux").containsKey(name)
                    || BuiltinShellCatalog.forOs("windows").containsKey(name)) {
                warn("skip shell-commands.conf line " + (i + 1) + ": duplicate builtin command " + name);
                continue;
            }
            map.put(name, command);
        }
        return map;
    }

    private void warn(String message) {
        if (logger != null) logger.warn(message);
    }
}
