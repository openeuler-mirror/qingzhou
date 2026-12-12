package qingzhou.store.impl.redis;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 极简 Redis RESP 客户端：只实现本模块需要的几条命令，无第三方依赖。
 * 单连接串行化（Redis 连接不并发复用）；只在"命令确定未送达"时重连重试，
 * 已写出后失败直接上报，避免 INCR 这类非幂等命令被执行两次。
 * 长度头按 UTF-8 字节数计算：按字符数会与中文等多字节内容不符，导致协议错位。
 */
public final class RespClient {
    private static final byte[] CRLF = {'\r', '\n'};
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private static final int MAX_BULK_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ARRAY_LENGTH = 1_000_000;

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
        for (int attempt = 0; ; attempt++) {
            boolean sent = false;
            try {
                if (socket == null) connect();
                write(args);
                sent = true;
                return readReply();
            } catch (IOException e) {
                close();
                if (sent || attempt == 1) throw e; // 已送达或重试过：不再重发，避免非幂等命令重复执行
            }
        }
    }

    public synchronized void close() {
        closeQuietly(socket);
        socket = null;
        in = null;
        out = null;
    }

    private void connect() throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMillis);
            s.setSoTimeout(timeoutMillis);
            s.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            out = s.getOutputStream();
            socket = s;
            handshake();
        } catch (IOException e) {
            closeQuietly(s);
            socket = null;
            in = null;
            out = null;
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(s);
            socket = null;
            in = null;
            out = null;
            throw new IOException("redis handshake failed: " + e.getMessage(), e);
        }
    }

    private void handshake() throws IOException {
        if (!password.isEmpty()) {
            write("AUTH", password);
            requireOk(readReply());
        }
        if (db != 0) {
            write("SELECT", String.valueOf(db));
            requireOk(readReply());
        }
    }

    private static void requireOk(Object reply) throws IOException {
        if (!"OK".equals(reply)) throw new IOException("unexpected handshake reply: " + reply);
    }

    private void write(String... args) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        appendLine(buffer, "*" + args.length);
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            appendLine(buffer, "$" + bytes.length);
            buffer.write(bytes);
            buffer.write(CRLF);
        }
        out.write(buffer.toByteArray());
        out.flush();
    }

    private static void appendLine(ByteArrayOutputStream buffer, String line) {
        byte[] bytes = line.getBytes(StandardCharsets.US_ASCII);
        buffer.write(bytes, 0, bytes.length);
        buffer.write(CRLF, 0, CRLF.length);
    }

    private Object readReply() throws IOException {
        int type = in.read();
        if (type < 0) throw new EOFException("unexpected EOF");
        switch (type) {
            case '+':
                return readLine();
            case '-':
                throw new ErrorReplyException(readLine());
            case ':':
                return Long.parseLong(readLine());
            case '$': {
                int length = Integer.parseInt(readLine());
                if (length == -1) return null;
                if (length < 0 || length > MAX_BULK_BYTES) throw new IOException("invalid bulk length: " + length);
                byte[] bytes = new byte[length];
                in.readFully(bytes);
                expectCrlf();
                return new String(bytes, StandardCharsets.UTF_8);
            }
            case '*': {
                int count = Integer.parseInt(readLine());
                if (count == -1) return null;
                if (count < 0 || count > MAX_ARRAY_LENGTH) throw new IOException("invalid array length: " + count);
                List<Object> list = new ArrayList<>(count);
                for (int i = 0; i < count; i++) list.add(readReply());
                return list;
            }
            default:
                throw new IOException("unexpected reply type: " + (char) type);
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(32);
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("unexpected EOF while reading reply line");
            if (b == '\r') {
                if (in.read() != '\n') throw new IOException("malformed reply line ending");
                return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
            if (buffer.size() >= MAX_LINE_BYTES) throw new IOException("reply line too long");
            buffer.write(b);
        }
    }

    private void expectCrlf() throws IOException {
        if (in.read() != '\r' || in.read() != '\n') throw new IOException("malformed bulk string ending");
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * 服务端返回的错误回复：连接仍是同步的，不重连、不重试，保留原始错误信息。
     */
    static final class ErrorReplyException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        ErrorReplyException(String reply) {
            super("redis error reply: " + reply);
        }
    }
}
