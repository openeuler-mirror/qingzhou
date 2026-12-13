package qingzhou.store.impl.redis;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 极简 RESP 客户端：请求编码为 bulk string 数组，回复按首字节类型解析。
 * 单连接懒建立、synchronized 串行化；出错即丢弃连接，下次命令重建。
 */
public final class RespClient {
    private final String host;
    private final int port;
    private final int timeoutMillis;
    private final String password;
    private final int db;
    private Socket socket;
    private DataInputStream in;
    private OutputStream out;

    public RespClient(String host, int port, int timeoutMillis, String password, int db) {
        this.host = host;
        this.port = port;
        this.timeoutMillis = timeoutMillis;
        this.password = password == null ? "" : password;
        this.db = db;
    }

    synchronized Object command(String... args) throws IOException {
        try {
            if (socket == null) connect();
            write(args);
            return readReply();
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    public synchronized void close() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    private void connect() throws IOException {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            socket.setSoTimeout(timeoutMillis);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            out = socket.getOutputStream();
            if (!password.isEmpty()) {
                write("AUTH", password);
                readReply();
            }
            if (db != 0) {
                write("SELECT", String.valueOf(db));
                readReply();
            }
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    // 请求统一是数组：*<参数个数>，每个参数 $<UTF-8 字节数>\r\n<内容>\r\n
    private void write(String... args) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        appendLine(buffer, "*" + args.length);
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            appendLine(buffer, "$" + bytes.length);
            buffer.write(bytes);
            buffer.write('\r');
            buffer.write('\n');
        }
        out.write(buffer.toByteArray());
        out.flush();
    }

    private static void appendLine(ByteArrayOutputStream buffer, String line) {
        byte[] bytes = line.getBytes(StandardCharsets.US_ASCII);
        buffer.write(bytes, 0, bytes.length);
        buffer.write('\r');
        buffer.write('\n');
    }

    // 回复由首字节定类型：+简单串 -错误 :整数 $bulk串 *数组；$-1/*-1 表示不存在
    private Object readReply() throws IOException {
        switch (in.read()) {
            case '+':
                return readLine();
            case '-':
                throw new IOException(readLine());
            case ':':
                return Long.parseLong(readLine());
            case '$': {
                int length = Integer.parseInt(readLine());
                if (length == -1) return null;
                byte[] bytes = new byte[length];
                in.readFully(bytes);
                readLine(); // 消费结尾 CRLF
                return new String(bytes, StandardCharsets.UTF_8);
            }
            case '*': {
                int count = Integer.parseInt(readLine());
                if (count == -1) return null;
                List<Object> list = new ArrayList<>(count);
                for (int i = 0; i < count; i++) list.add(readReply());
                return list;
            }
            default:
                throw new IOException("unexpected reply type");
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\r') {
            if (b < 0) throw new IOException("unexpected EOF");
            buffer.write(b);
        }
        in.read(); // '\n'
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }
}
