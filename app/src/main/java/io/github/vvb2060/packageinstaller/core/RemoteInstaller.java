package io.github.vvb2060.packageinstaller.core;

import android.content.Context;
import android.util.Base64;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.regex.Pattern;

import io.github.vvb2060.packageinstaller.apk.ZipParser;
import io.github.vvb2060.packageinstaller.core.adb.AdbConnection;
import io.github.vvb2060.packageinstaller.core.adb.AdbKey;

/**
 * 通过 WiFi ADB 把 APK 装到另一台设备（电视/盒子）。
 *
 * <p>流程：连 adbd → 认证 → <code>cmd package install-create</code> → 每个 APK 用
 * <code>install-write -S 大小 ... -</code> 把内容从 stdin 直接流进去 →
 * <code>install-commit</code>。不在设备上落临时文件，也不需要本机 Root。
 */
public final class RemoteInstaller {
    private static final String PREFS = "adb_key";
    private static final String KEY_PKCS8 = "pkcs8";
    private static final long INSTALL_TIMEOUT = 10 * 60_000L;
    private static final Pattern SESSION_ID = Pattern.compile("install session \\[(\\d+)]");
    private static final Pattern FAILURE = Pattern.compile("Failure \\[([^\\]]+)]");

    public interface Status {
        /** 设备在等用户点「允许 USB 调试」。 */
        void onWaitingApproval();

        /** 内容推完，正在提交安装。 */
        void onInstalling();
    }

    public interface Progress {
        void onProgress(int percent);
    }

    private RemoteInstaller() {
    }

    /** 认证密钥只生成一次，存在应用私有目录里。 */
    public static AdbKey key(Context context) throws IOException {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        var saved = prefs.getString(KEY_PKCS8, null);
        if (saved != null) {
            try {
                return AdbKey.fromPkcs8(Base64.decode(saved, Base64.NO_WRAP));
            } catch (Exception e) {
                // 密钥坏了就重新生成，大不了电视上再点一次允许
                prefs.edit().remove(KEY_PKCS8).apply();
            }
        }
        try {
            var key = AdbKey.generate();
            prefs.edit().putString(KEY_PKCS8, Base64.encodeToString(key.pkcs8(), Base64.NO_WRAP)).apply();
            return key;
        } catch (Exception e) {
            throw new IOException("生成 ADB 密钥失败：" + e.getMessage(), e);
        }
    }

    /** 连接并读一下设备型号，用来测连通性。返回 "厂商 / 型号 / 版本" 之类的描述。 */
    public static String probe(Context context, RemoteDevices.Device device, Status status)
        throws IOException {
        try (var connection = AdbConnection.connect(device.host, device.port, key(context),
            90_000, status::onWaitingApproval)) {
            var output = connection.exec(
                "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release",
                30_000);
            var parts = new ArrayList<String>();
            for (var line : output.split("\n")) {
                var text = line.trim();
                if (!text.isEmpty()) parts.add(text);
            }
            return String.join(" / ", parts);
        }
    }

    public static void install(Context context, RemoteDevices.Device device, ZipParser parser,
                               Status status, Progress progress) throws IOException {
        var key = key(context);
        try (var connection = AdbConnection.connect(device.host, device.port, key,
            180_000, status::onWaitingApproval)) {
            var created = connection.exec("cmd package install-create -r -d -t -S "
                + parser.totalSize(), 60_000);
            var matcher = SESSION_ID.matcher(created);
            if (!created.contains("Success") || !matcher.find()) {
                throw new IOException(explain(created, "无法在设备上创建安装会话"));
            }
            var session = matcher.group(1);

            try {
                parser.writeTo((name, size) -> new StdinSink(connection,
                    "cmd package install-write -S " + size + " " + session + " "
                        + shellQuote(sanitize(name)) + " -"), progress::onProgress);

                status.onInstalling();
                progress.onProgress(100);
                var commit = connection.exec("cmd package install-commit " + session,
                    INSTALL_TIMEOUT);
                if (!commit.contains("Success")) {
                    throw new IOException(explain(commit, "安装失败"));
                }
            } catch (IOException e) {
                try {
                    connection.exec("cmd package install-abandon " + session, 30_000);
                } catch (IOException ignored) {
                }
                throw e;
            }
        }
    }

    /**
     * 把写进来的内容当 stdin 送进 exec 流。close() 时等命令结束并取回输出 ——
     * 不能先发 CLSE，否则 adbd 会把 stdout 一起关掉，看不到 Success。
     */
    private static final class StdinSink extends OutputStream {
        private final AdbConnection.AdbStream stream;
        private final byte[] buffer = new byte[64 * 1024];
        private int count;
        private boolean closed;

        StdinSink(AdbConnection connection, String command) throws IOException {
            stream = connection.execStream(command, 20_000);
        }

        @Override
        public void write(int b) throws IOException {
            if (count == buffer.length) flushBuffer();
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int offset, int length) throws IOException {
            while (length > 0) {
                if (count == buffer.length) flushBuffer();
                int chunk = Math.min(length, buffer.length - count);
                System.arraycopy(b, offset, buffer, count, chunk);
                count += chunk;
                offset += chunk;
                length -= chunk;
            }
        }

        private void flushBuffer() throws IOException {
            if (count == 0) return;
            stream.write(buffer, 0, count);
            count = 0;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                flushBuffer();
                var output = new String(stream.readUntilClosed(INSTALL_TIMEOUT),
                    StandardCharsets.UTF_8);
                if (!output.contains("Success")) {
                    throw new IOException(explain(output, "写入安装会话失败"));
                }
            } finally {
                stream.close();
            }
        }
    }

    private static String explain(String output, String fallback) {
        var matcher = FAILURE.matcher(output);
        if (matcher.find()) return matcher.group(1).trim();
        for (var line : output.split("\n")) {
            var text = line.trim();
            if (text.startsWith("Failure") || text.startsWith("Error")
                || text.startsWith("Exception")) {
                return text;
            }
        }
        var trimmed = output.trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    /** 拆分包的条目名可能带路径，压成文件名。 */
    private static String sanitize(String name) {
        var file = name;
        int slash = Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\'));
        if (slash >= 0) file = file.substring(slash + 1);
        file = file.replaceAll("[^A-Za-z0-9._-]", "_");
        return file.isEmpty() ? "base.apk" : file;
    }

    private static String shellQuote(String value) {
        if (value.matches("[A-Za-z0-9._/:-]+")) return value;
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
