package io.github.vvb2060.packageinstaller.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.fragment.app.FragmentActivity;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.vvb2060.packageinstaller.R;
import io.github.vvb2060.packageinstaller.apk.ApkLite;
import io.github.vvb2060.packageinstaller.apk.ZipParser;
import io.github.vvb2060.packageinstaller.core.RemoteDevices;
import io.github.vvb2060.packageinstaller.datamodel.FileDataSource;
import io.github.vvb2060.packageinstaller.service.InstallService;

/**
 * 通过 WiFi ADB 把选中的安装包装到电视：先解析出应用信息让用户确认，
 * 再把活儿交给前台服务（通知栏有进度），本页只做一个进度弹窗。
 */
public class RemoteInstallActivity extends FragmentActivity {
    public static final String EXTRA_URI = "remote_uri";
    public static final String EXTRA_DEVICE_ID = "remote_device_id";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private RemoteDevices.Device device;
    private Uri uri;
    private ApkLite apk;
    private long size;
    private CardDialog dialog;
    private boolean started;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 弹窗背后不需要内容，这里放一个和主题背景同色的空 View
        var root = new android.view.View(this);
        root.setBackgroundColor(getColor(R.color.ui_surface));
        setContentView(root);

        var deviceId = getIntent().getStringExtra(EXTRA_DEVICE_ID);
        device = deviceId == null ? null : RemoteDevices.get(this, deviceId);
        var raw = getIntent().getStringExtra(EXTRA_URI);
        uri = raw == null ? null : Uri.parse(raw);
        if (device == null || uri == null) {
            Toast.makeText(this, R.string.remote_install_no_device, Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        dialog = CardDialog.create(this);
        dialog.icon(R.drawable.ic_power)
            .title(getString(R.string.remote_install_target, device.alias, device.address()))
            .status(R.string.remote_install_parsing);
        dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
            v -> {
                dialog.dismiss();
                finish();
            });
        dialog.dialog().setOnCancelListener(d -> finish());
        dialog.show();

        parse();
    }

    @Override
    protected void onDestroy() {
        InstallService.remoteObserver = null;
        main.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }

    private void parse() {
        executor.execute(() -> {
            ApkLite apk = null;
            String error = null;
            try {
                try (var afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                    if (afd == null) throw new java.io.IOException("打不开安装包");
                    var dataSource = FileDataSource.asDataSource(afd);
                    var parser = new ZipParser(dataSource);
                    apk = parser.parse();
                    size = parser.totalSize();
                }
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final var parsed = apk;
            final var failure = error;
            main.post(() -> {
                if (isDestroyed() || dialog == null) return;
                if (parsed == null) {
                    dialog.clearButtons();
                    dialog.status(getString(R.string.remote_install_failed, failure))
                        .message("");
                    dialog.button(getString(R.string.remote_install_cancel),
                        R.style.Button_Pill_Outline, v -> finish());
                    return;
                }
                showConfirm(parsed);
            });
        });
    }

    private void showConfirm(ApkLite apk) {
        this.apk = apk;
        dialog.clearButtons();
        if (apk.icon != null) {
            dialog.icon(apk.icon);
        } else {
            dialog.icon(R.drawable.ic_install);
        }
        dialog.title(getString(R.string.remote_install_target, device.alias, device.address()));
        dialog.status(apk.label == null ? apk.packageName : apk.label);
        dialog.message(summary(apk) + '\n' + getString(apk.isSplit()
            ? R.string.remote_install_split_hint : R.string.remote_install_confirm));
        dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
            v -> finish());
        dialog.button(getString(R.string.install), R.style.Button_Pill, v -> start());
    }

    /** 包名 / 版本 / 大小，确认和结果页共用。 */
    private String summary(ApkLite apk) {
        var text = new StringBuilder();
        text.append(getString(R.string.package_name)).append(apk.packageName)
            .append('\n').append(getString(R.string.version))
            .append(apk.versionName).append(" (").append(apk.versionCode).append(')');
        if (size > 0) text.append('\n').append(getString(R.string.size)).append(Format.size(size));
        return text.toString();
    }

    private void start() {
        if (started) return;
        started = true;
        dialog.clearButtons();
        dialog.message(apk == null ? "" : summary(apk));
        if (apk != null) {
            dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
                v -> {
                    InstallService.requestCancel();
                    finish();
                });
        }
        InstallService.remoteObserver = new InstallService.RemoteObserver() {
            @Override
            public void onStatus(String text, int percent) {
                main.post(() -> {
                    if (isDestroyed() || dialog == null) return;
                    if (percent >= 0) {
                        dialog.status(getString(R.string.remote_install_transfer, percent));
                    } else {
                        dialog.status(text);
                    }
                });
            }

            @Override
            public void onResult(boolean success, String message) {
                main.post(() -> {
                    if (isDestroyed() || dialog == null) return;
                    dialog.clearButtons();
                    if (success) {
                        dialog.status(getString(R.string.remote_install_success, device.alias));
                        dialog.message("");
                    } else {
                        dialog.status(getString(R.string.remote_install_failed, message));
                    }
                    dialog.button(getString(R.string.remote_install_done),
                        R.style.Button_Pill, v -> finish());
                });
            }
        };

        InstallService.startRemote(this, uri.toString(), device.id,
            apk != null && apk.label != null ? apk.label : getString(R.string.app_name));
        InstallService.remoteObserver.onStatus(getString(R.string.remote_install_connecting,
            device.address()), -1);
    }
}
