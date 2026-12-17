package io.github.vvb2060.packageinstaller.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import io.github.vvb2060.packageinstaller.core.adb.AdbConnection;

/**
 * 「远程设备」：能用 WiFi ADB 装应用的电视/盒子。地址和别名存在 SharedPreferences 里，
 * 首次使用时塞一台默认的 192.168.0.123:5555。
 */
public final class RemoteDevices {
    private static final String PREFS = "remote_devices";
    private static final String KEY_LIST = "list";
    private static final String KEY_SEEDED = "seeded";

    public static final class Device {
        public String id;
        public String alias;
        public String host;
        public int port = AdbConnection.DEFAULT_PORT;
        public long lastUsed;

        public String address() {
            return host + ":" + port;
        }
    }

    private RemoteDevices() {
    }

    public static List<Device> list(Context context) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        var devices = new ArrayList<Device>();
        var raw = prefs.getString(KEY_LIST, null);
        if (raw != null) {
            try {
                var array = new JSONArray(raw);
                for (int i = 0; i < array.length(); i++) {
                    var item = array.optJSONObject(i);
                    if (item == null) continue;
                    var device = new Device();
                    device.id = item.optString("id", UUID.randomUUID().toString());
                    device.alias = item.optString("alias", "");
                    device.host = item.optString("host", "");
                    device.port = item.optInt("port", AdbConnection.DEFAULT_PORT);
                    device.lastUsed = item.optLong("lastUsed", 0);
                    if (!device.host.isEmpty()) devices.add(device);
                }
            } catch (JSONException ignored) {
            }
        }
        if (!prefs.getBoolean(KEY_SEEDED, false)) {
            prefs.edit().putBoolean(KEY_SEEDED, true).apply();
            if (devices.isEmpty()) {
                var device = new Device();
                device.id = UUID.randomUUID().toString();
                device.alias = "我的电视";
                device.host = "192.168.0.123";
                device.port = AdbConnection.DEFAULT_PORT;
                devices.add(device);
                save(context, device);
            }
        }
        devices.sort((a, b) -> {
            if (a.lastUsed != b.lastUsed) return Long.compare(b.lastUsed, a.lastUsed);
            return a.alias.compareTo(b.alias);
        });
        return devices;
    }

    public static Device get(Context context, String id) {
        for (var device : list(context)) {
            if (device.id.equals(id)) return device;
        }
        return null;
    }

    public static void save(Context context, Device device) {
        if (device.id == null || device.id.isEmpty()) {
            device.id = UUID.randomUUID().toString();
        }
        var devices = list(context);
        boolean replaced = false;
        for (int i = 0; i < devices.size(); i++) {
            if (devices.get(i).id.equals(device.id)) {
                devices.set(i, device);
                replaced = true;
                break;
            }
        }
        if (!replaced) devices.add(device);
        persist(context, devices);
    }

    public static void delete(Context context, String id) {
        var devices = list(context);
        devices.removeIf(device -> device.id.equals(id));
        persist(context, devices);
    }

    public static void touch(Context context, String id) {
        var device = get(context, id);
        if (device == null) return;
        device.lastUsed = System.currentTimeMillis();
        save(context, device);
    }

    /** 解析 "192.168.0.123" / "192.168.0.123:5555" / "tv.local:6000"。 */
    public static Device parse(String alias, String address) {
        var text = address.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("地址不能为空");
        var host = text;
        int port = AdbConnection.DEFAULT_PORT;
        int colon = text.lastIndexOf(':');
        if (colon > 0 && colon < text.length() - 1) {
            host = text.substring(0, colon);
            try {
                port = Integer.parseInt(text.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("端口不是数字");
            }
            if (port <= 0 || port > 65535) throw new IllegalArgumentException("端口超出范围");
        }
        if (host.isEmpty() || !host.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("地址格式不对");
        }
        var device = new Device();
        device.alias = alias.trim().isEmpty() ? host : alias.trim();
        device.host = host;
        device.port = port;
        return device;
    }

    private static void persist(Context context, List<Device> devices) {
        var array = new JSONArray();
        for (var device : devices) {
            var item = new JSONObject();
            try {
                item.put("id", device.id);
                item.put("alias", device.alias);
                item.put("host", device.host);
                item.put("port", device.port);
                item.put("lastUsed", device.lastUsed);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(item);
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, array.toString()).apply();
    }
}
