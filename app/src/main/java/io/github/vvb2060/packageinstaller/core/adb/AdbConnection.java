package io.github.vvb2060.packageinstaller.core.adb;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * 精简版 adb 客户端：只做「连上 WiFi adbd → 认证 → 跑命令 / 往 stdin 灌数据」。
 *
 * <p>协议是 adb 的传输层报文（24 字节头 + 负载），每个服务（exec: 等）是一条流，
 * 靠 local id 区分。所有读取集中在一个后台线程里，写操作等它的 OKAY 授信。
 */
public final class AdbConnection implements Closeable {
    public static final int DEFAULT_PORT = 5555;

    /** 认证进度回显：设备弹出了授权确认，界面可以提示用户去点允许。 */
    public interface Status {
        void onWaitingApproval();
    }

    /** 设备没认我们的密钥，需要用户在电视上点允许。 */
    public static final class AuthException extends IOException {
        AuthException(String message) {
            super(message);
        }
    }

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int VERSION = 0x01000000;
    private static final int MAX_DATA = 256 * 1024;
    private static final int WRITE_CHUNK = 64 * 1024;
    private static final byte[] EMPTY = new byte[0];

    private final Socket socket;
    private final DataInputStream input;
    private final OutputStream output;
    private final Object writeLock = new Object();
    private final Object streamsLock = new Object();
    private final Map<Integer, AdbStream> streams = new HashMap<>();
    private final int maxData;
    private int nextId = 1;
    private volatile boolean closed;
    private volatile IOException failure;

    private AdbConnection(Socket socket, DataInputStream input, OutputStream output, int maxData) {
        this.socket = socket;
        this.input = input;
        this.output = output;
        this.maxData = maxData;
    }

    public static AdbConnection connect(String host, int port, AdbKey key,
                                        int timeoutMs, Status status) throws IOException {
        var socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(host, port), 8000);
        } catch (IOException e) {
            socket.close();
            throw new IOException("连不上 " + host + ":" + port + "，确认电视已开启无线调试且在同一网络", e);
        }
        try {
            return handshake(socket, key, timeoutMs, status);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private static AdbConnection handshake(Socket socket, AdbKey key, int timeoutMs,
                                           Status status) throws IOException {
        socket.setSoTimeout(2000);
        var in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
        var out = socket.getOutputStream();
        var hello = "host::".getBytes(StandardCharsets.UTF_8);
        sendRaw(out, A_CNXN, VERSION, MAX_DATA, hello, 0, hello.length);

        var deadline = System.currentTimeMillis() + timeoutMs;
        boolean signed = false;
        boolean sentKey = false;
        while (true) {
            Packet packet;
            try {
                packet = readPacket(in);
            } catch (SocketTimeoutException e) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AuthException(sentKey
                        ? "没等到电视确认：请在电视上点「允许 USB 调试」后重试"
                        : "设备没有响应认证请求");
                }
                continue;
            } catch (java.io.EOFException e) {
                throw new AuthException(sentKey
                    ? "电视关掉了连接：授权没通过，重试时记得在电视上点「允许 USB 调试」"
                    : "电视提前关闭了连接");
            }
            if (packet.command == A_CNXN) {
                socket.setSoTimeout(0);
                // 用设备给的最大负载，但不要超过我们自己的缓冲上限
                int max = Math.min(packet.arg1 > 0 ? packet.arg1 : MAX_DATA, MAX_DATA);
                var connection = new AdbConnection(socket, in, out, max);
                connection.startReader();
                return connection;
            }
            if (packet.command != A_AUTH) continue;
            if (packet.arg0 == AUTH_TOKEN) {
                if (!signed) {
                    signed = true;
                    try {
                        var signature = key.sign(packet.data);
                        sendRaw(out, A_AUTH, AUTH_SIGNATURE, 0, signature, 0, signature.length);
                    } catch (Exception e) {
                        throw new IOException("生成签名失败：" + e.getMessage(), e);
                    }
                } else if (!sentKey) {
                    sentKey = true;
                    if (status != null) status.onWaitingApproval();
                    var payload = key.publicKeyPayload();
                    sendRaw(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, payload, 0, payload.length);
                } else {
                    // 再收到 token 说明电视那边还没点允许，继续等
                    if (status != null) status.onWaitingApproval();
                }
            }
        }
    }

    private void startReader() {
        var thread = new Thread(this::readLoop, "adb-reader");
        thread.setDaemon(true);
        thread.start();
    }

    // ---------------------------------------------------------------- 传输层

    private static final class Packet {
        int command;
        int arg0;
        int arg1;
        byte[] data;
    }

    private static Packet readPacket(DataInputStream in) throws IOException {
        var header = new byte[24];
        in.readFully(header);
        var packet = new Packet();
        packet.command = le32(header, 0);
        packet.arg0 = le32(header, 4);
        packet.arg1 = le32(header, 8);
        int length = le32(header, 12);
        int magic = le32(header, 20);
        if ((packet.command ^ 0xFFFFFFFF) != magic) throw new IOException("adb 报文校验失败");
        if (length < 0 || length > 16 * 1024 * 1024) throw new IOException("adb 报文长度异常：" + length);
        packet.data = new byte[length];
        in.readFully(packet.data);
        return packet;
    }

    private static void sendRaw(OutputStream out, int command, int arg0, int arg1,
                                byte[] data, int offset, int length) throws IOException {
        var header = new byte[24];
        putLe32(header, 0, command);
        putLe32(header, 4, arg0);
        putLe32(header, 8, arg1);
        putLe32(header, 12, length);
        var crc = new CRC32();
        crc.update(data, offset, length);
        putLe32(header, 16, (int) crc.getValue());
        putLe32(header, 20, command ^ 0xFFFFFFFF);
        out.write(header);
        if (length > 0) out.write(data, offset, length);
        out.flush();
    }

    private void send(int command, int arg0, int arg1, byte[] data, int offset, int length)
        throws IOException {
        synchronized (writeLock) {
            sendRaw(output, command, arg0, arg1, data, offset, length);
        }
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | (b[off + 1] & 0xFF) << 8
            | (b[off + 2] & 0xFF) << 16 | (b[off + 3] & 0xFF) << 24;
    }

    private static void putLe32(byte[] b, int off, int value) {
        b[off] = (byte) value;
        b[off + 1] = (byte) (value >>> 8);
        b[off + 2] = (byte) (value >>> 16);
        b[off + 3] = (byte) (value >>> 24);
    }

    private void readLoop() {
        try {
            while (!closed) {
                var packet = readPacket(input);
                switch (packet.command) {
                    case A_OKAY -> {
                        var stream = stream(packet.arg1);
                        if (stream != null) stream.onOkay(packet.arg0);
                    }
                    case A_WRTE -> {
                        var stream = stream(packet.arg1);
                        if (stream != null) {
                            stream.onData(packet.data);
                            send(A_OKAY, packet.arg1, packet.arg0, EMPTY, 0, 0);
                        } else {
                            send(A_CLSE, packet.arg1, packet.arg0, EMPTY, 0, 0);
                        }
                    }
                    case A_CLSE -> {
                        var stream = removeStream(packet.arg1);
                        if (stream != null) stream.onClosed();
                    }
                    default -> {
                    }
                }
            }
        } catch (IOException e) {
            failure = e;
            closed = true;
            synchronized (streamsLock) {
                for (var stream : streams.values()) stream.onClosed();
                streams.clear();
            }
            closeQuietly();
        }
    }

    private AdbStream stream(int id) {
        synchronized (streamsLock) {
            return streams.get(id);
        }
    }

    private AdbStream removeStream(int id) {
        synchronized (streamsLock) {
            return streams.remove(id);
        }
    }

    private AdbStream open(String service, long timeoutMs) throws IOException {
        if (closed) throw new IOException("adb 连接已断开");
        AdbStream stream;
        int id;
        synchronized (streamsLock) {
            id = nextId++;
            if (nextId <= 0) nextId = 1;
            stream = new AdbStream(this, id);
            streams.put(id, stream);
        }
        var payload = (service + "\0").getBytes(StandardCharsets.UTF_8);
        send(A_OPEN, id, 0, payload, 0, payload.length);
        stream.awaitOpen(timeoutMs, service);
        return stream;
    }

    // ---------------------------------------------------------------- 对外接口

    /** 跑一条命令，返回合并后的 stdout / stderr。 */
    public String exec(String command, long timeoutMs) throws IOException {
        try (var stream = open("exec:" + command, 20_000)) {
            return new String(stream.readUntilClosed(timeoutMs), StandardCharsets.UTF_8);
        }
    }

    /** 打开一个 exec 流，可以一边往里写 stdin 一边读输出（cmd package install -S 用）。 */
    public AdbStream execStream(String command, long timeoutMs) throws IOException {
        return open("exec:" + command, timeoutMs);
    }

    public void close() {
        closed = true;
        synchronized (streamsLock) {
            for (var stream : streams.values()) stream.onClosed();
            streams.clear();
        }
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- 流

    public static final class AdbStream implements Closeable {
        private final AdbConnection connection;
        private final int localId;
        private int remoteId;
        private int credit;
        private boolean opened;
        private boolean remoteClosed;
        private boolean localClosed;
        private byte[] buffer = new byte[4096];
        private int head;
        private int tail;

        AdbStream(AdbConnection connection, int localId) {
            this.connection = connection;
            this.localId = localId;
        }

        synchronized void awaitOpen(long timeoutMs, String service) throws IOException {
            var deadline = System.currentTimeMillis() + timeoutMs;
            while (!opened) {
                if (remoteClosed) throw new IOException("设备拒绝了服务请求：" + service);
                if (connection.failure != null) throw connection.failure;
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new IOException("等待设备响应超时：" + service);
                waitQuietly(remaining);
            }
        }

        synchronized void onOkay(int peerId) {
            if (peerId != 0) remoteId = peerId;
            opened = true;
            credit++;
            notifyAll();
        }

        synchronized void onData(byte[] data) {
            if (data.length == 0) return;
            int need = tail + data.length;
            if (need > buffer.length) {
                if (head > 0) {
                    System.arraycopy(buffer, head, buffer, 0, tail - head);
                    tail -= head;
                    head = 0;
                    need = tail + data.length;
                }
                if (need > buffer.length) {
                    buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, need));
                }
            }
            System.arraycopy(data, 0, buffer, tail, data.length);
            tail += data.length;
            // 命令输出可能很长，只留最后 512KB
            if (tail - head > 512 * 1024) head = tail - 512 * 1024;
            notifyAll();
        }

        synchronized void onClosed() {
            remoteClosed = true;
            notifyAll();
        }

        public synchronized void write(byte[] data, int offset, int length) throws IOException {
            while (length > 0) {
                long deadline = System.currentTimeMillis() + 60_000;
                while (credit == 0 && !localClosed && !remoteClosed) {
                    if (connection.failure != null) throw connection.failure;
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) throw new IOException("写入设备超时");
                    waitQuietly(remaining);
                }
                if (connection.failure != null) throw connection.failure;
                if (remoteClosed) throw new IOException("设备已关闭连接");
                int chunk = Math.min(length, Math.min(connection.maxData, WRITE_CHUNK));
                credit--;
                connection.send(A_WRTE, localId, remoteId, data, offset, chunk);
                offset += chunk;
                length -= chunk;
            }
        }

        public synchronized byte[] readUntilClosed(long timeoutMs) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!remoteClosed) {
                if (connection.failure != null) throw connection.failure;
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new IOException("等待命令结果超时");
                waitQuietly(remaining);
            }
            return Arrays.copyOfRange(buffer, head, tail);
        }

        public synchronized void readFully(byte[] destination, int offset, int length, long timeoutMs)
            throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (tail - head < length) {
                if (remoteClosed && tail - head < length) throw new IOException("设备提前关闭了传输");
                if (connection.failure != null) throw connection.failure;
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new IOException("等待设备响应超时");
                waitQuietly(remaining);
            }
            System.arraycopy(buffer, head, destination, offset, length);
            head += length;
        }

        private void waitQuietly(long millis) throws IOException {
            try {
                wait(Math.max(1, millis));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("操作被中断", e);
            }
        }

        @Override
        public void close() throws IOException {
            synchronized (this) {
                if (localClosed) return;
                localClosed = true;
                notifyAll();
            }
            if (remoteClosed || !opened) return;
            connection.send(A_CLSE, localId, remoteId, EMPTY, 0, 0);
        }
    }

}
