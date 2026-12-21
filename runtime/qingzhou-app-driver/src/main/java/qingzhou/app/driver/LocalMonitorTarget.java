package qingzhou.app.driver;

import java.io.*;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import qingzhou.api.ModelBase;
import qingzhou.api.action.Namespace;
import qingzhou.common.FileUtil;

/** 同一个探测目录可以承载多个实例。选择切换时以当前空间为准，不执行页面或网络动作。 */
final class LocalMonitorTarget {
    private static final Pattern ENDPOINT = Pattern.compile(
            "(?:(?:[0-9]{1,3}\\.){3}[0-9]{1,3}|[0-9a-fA-F:]*:[0-9a-fA-F:]+):[0-9]{1,5}");

    private final Namespace namespace;
    private final String directory;
    private volatile Listener cached = new Listener("");

    private LocalMonitorTarget(Namespace namespace, String directory) {
        this.namespace = namespace;
        this.directory = directory;
    }

    static LocalMonitorTarget of(AppContextImpl context) {
        if (!context.appMeta.getApp().detectionEnabled) return null;
        Namespace selection = null;
        for (ModelBase model : context.modelInstances.values()) {
            if (!(model instanceof Namespace)) continue;
            if (selection != null) return null;
            selection = (Namespace) model;
        }
        return selection == null ? null : new LocalMonitorTarget(selection, context.getDetectedPath());
    }

    String current(boolean refresh) {
        // 轮询线程只读上次确认的对象。所有应用调用和进程复核都在工作线程进行。
        if (!refresh) return cached.key;
        String id = namespace.current();
        return resolve(id == null ? "" : id);
    }

    private synchronized String resolve(String id) {
        // 集群、哨兵等逻辑空间不随代表进程变化。直连端点只认同目录、持有该监听套接字的进程。
        if (cached.matches(id)) return cached.key;
        if (directory != null && ENDPOINT.matcher(id).matches()) {
            Listener listener = findListener(id);
            if (listener != null) cached = listener;
        }
        // 临时读不到监听者时保留同一端点的上次身份，避免将探测空窗误判为重启。
        if (!id.equals(cached.id)) cached = new Listener(id);
        return cached.key;
    }

    private Listener findListener(String id) {
        File[] processes = new File("/proc").listFiles((dir, name) -> Character.isDigit(name.charAt(0)));
        if (processes == null) return null;
        int split = id.lastIndexOf(':');
        String address = procAddress(id.substring(0, split));
        if (address == null) return null;
        String port = String.format(":%04X", Integer.parseInt(id.substring(split + 1)));
        File home = new File(directory);
        Listener result = null;
        for (File process : processes) {
            try {
                File exe = Files.readSymbolicLink(new File(process, "exe").toPath()).toFile();
                if (!home.equals(exe.getParentFile())) continue;
                Listener match = listener(id, process, address, port);
                if (match == null) continue;
                if (result != null) return null;
                result = match;
            } catch (IOException | SecurityException ignored) {
                // 进程可能已退出或当前运行用户没有读取权限。
            }
        }
        return result;
    }

    // /proc/net/tcp 和 tcp6 都以本机字节序逐个输出 32 位字。只解析数字地址。
    private static String procAddress(String host) {
        try {
            byte[] bytes = InetAddress.getByName(host).getAddress();
            ByteBuffer words = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
            StringBuilder hex = new StringBuilder();
            while (words.hasRemaining()) hex.append(String.format("%08X", words.getInt()));
            return hex.toString();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static Listener listener(String id, File process, String address, String port) throws IOException {
        boolean ipv6 = address.length() == 32;
        String any = ipv6 ? "00000000000000000000000000000000" : "00000000";
        File table = new File(process, ipv6 ? "net/tcp6" : "net/tcp");
        try (BufferedReader reader = Files.newBufferedReader(table.toPath())) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains(port)) continue;
                String[] fields = line.trim().split("\\s+");
                if (fields.length < 10 || !"0A".equals(fields[3])) continue;
                if (!fields[1].equals(address + port) && !fields[1].equals(any + port)) continue;
                String expected = "socket:[" + fields[9] + "]";
                for (File file : FileUtil.childrenOf(new File(process, "fd"))) {
                    try {
                        Path fd = file.toPath();
                        Path socket = Files.readSymbolicLink(fd);
                        if (expected.equals(socket.toString())) return new Listener(id, process, fd, socket);
                    } catch (IOException ignored) {
                        // 枚举期间已关闭的连接。
                    }
                }
            }
        }
        return null;
    }

    private static final class Listener {
        final String id;
        final String key;
        final Path fd;
        final Path socket;

        Listener(String id) {
            this.id = key = id;
            fd = socket = null;
        }

        Listener(String id, File process, Path fd, Path socket) {
            this.id = id;
            this.fd = fd;
            this.socket = socket;
            this.key = id + "/" + process.getName() + "/" + socket;
        }

        boolean matches(String id) {
            if (!this.id.equals(id) || fd == null) return false;
            try {
                return socket.equals(Files.readSymbolicLink(fd));
            } catch (IOException | SecurityException e) {
                return false;
            }
        }
    }
}
