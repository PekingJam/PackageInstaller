package io.github.vvb2060.packageinstaller.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.vvb2060.packageinstaller.R;
import io.github.vvb2060.packageinstaller.core.RemoteDevices;
import io.github.vvb2060.packageinstaller.core.RemoteInstaller;

/** 远程设备管理：增删改查 + 设置别名 + 测试连接。 */
public class DevicesActivity extends FragmentActivity {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout list;
    private TextView empty;
    private CardDialog currentDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_devices);
        setupInsets();
        list = findViewById(R.id.device_list);
        empty = findViewById(R.id.device_empty);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.device_add).setOnClickListener(v -> showEdit(null));
        render();
    }

    private void setupInsets() {
        var root = findViewById(R.id.root);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        var baseLeft = root.getPaddingLeft();
        var baseTop = root.getPaddingTop();
        var baseRight = root.getPaddingRight();
        var baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(baseLeft + bars.left, baseTop + bars.top,
                baseRight + bars.right, baseBottom + bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    @Override
    protected void onDestroy() {
        if (currentDialog != null) currentDialog.dismiss();
        main.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void render() {
        list.removeAllViews();
        var devices = RemoteDevices.list(this);
        empty.setVisibility(devices.isEmpty() ? View.VISIBLE : View.GONE);
        for (var device : devices) {
            var row = getLayoutInflater().inflate(R.layout.item_action_row, list, false);
            ((ImageView) row.findViewById(R.id.action_icon)).setImageResource(R.drawable.ic_power);
            ((TextView) row.findViewById(R.id.action_label)).setText(device.alias);
            ((TextView) row.findViewById(R.id.action_note)).setText(device.address());
            row.setOnClickListener(v -> showActions(device));
            list.addView(row);
        }
    }

    private void showActions(RemoteDevices.Device device) {
        var dialog = CardDialog.create(this);
        dialog.icon(R.drawable.ic_power)
            .title(device.alias)
            .status(device.address());
        dialog.button(getString(R.string.remote_device_test), R.style.Button_Pill, v -> {
            dialog.dismiss();
            test(device);
        });
        dialog.button(getString(R.string.remote_device_edit), R.style.Button_Pill_Outline,
            v -> {
                dialog.dismiss();
                showEdit(device);
            });
        dialog.button(getString(R.string.remote_device_delete), R.style.Button_Pill_Danger,
            v -> {
                dialog.dismiss();
                confirmDelete(device);
            });
        dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.show();
    }

    private void confirmDelete(RemoteDevices.Device device) {
        var dialog = CardDialog.create(this);
        dialog.icon(R.drawable.ic_trash)
            .title(R.string.remote_device_delete_title)
            .message(getString(R.string.remote_device_delete_msg, device.alias));
        dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.button(getString(R.string.remote_device_delete), R.style.Button_Pill_Danger, v -> {
            dialog.dismiss();
            RemoteDevices.delete(this, device.id);
            Toast.makeText(this, R.string.remote_device_deleted, Toast.LENGTH_SHORT).show();
            render();
        });
        dialog.show();
    }

    /** 新建（device == null）或编辑：别名 + 地址。 */
    private void showEdit(RemoteDevices.Device device) {
        var dialog = CardDialog.create(this);
        currentDialog = dialog;
        dialog.icon(R.drawable.ic_power)
            .title(device == null ? R.string.remote_device_add : R.string.remote_device_edit)
            .status(device == null ? getString(R.string.remote_devices_hint) : device.address());

        var alias = new EditText(this);
        alias.setHint(R.string.remote_device_alias_hint);
        alias.setText(device == null ? "" : device.alias);
        alias.setTextSize(14);
        alias.setInputType(InputType.TYPE_CLASS_TEXT);
        alias.setSingleLine(true);
        dialog.addContent(label(R.string.remote_device_alias));
        dialog.addContent(alias);

        var address = new EditText(this);
        address.setHint(R.string.remote_device_address_hint);
        address.setText(device == null ? "" : device.address());
        address.setTextSize(14);
        address.setInputType(InputType.TYPE_CLASS_TEXT);
        address.setSingleLine(true);
        dialog.addContent(label(R.string.remote_device_address));
        dialog.addContent(address);

        dialog.button(getString(R.string.remote_install_cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.button(getString(R.string.remote_device_save), R.style.Button_Pill, v -> {
            RemoteDevices.Device parsed;
            try {
                parsed = RemoteDevices.parse(alias.getText().toString(),
                    address.getText().toString());
            } catch (IllegalArgumentException e) {
                Toast.makeText(this, R.string.remote_device_address_invalid, Toast.LENGTH_LONG).show();
                return;
            }
            if (device != null) {
                parsed.id = device.id;
                parsed.lastUsed = device.lastUsed;
            }
            RemoteDevices.save(this, parsed);
            dialog.dismiss();
            Toast.makeText(this, R.string.remote_device_saved, Toast.LENGTH_SHORT).show();
            render();
        });
        dialog.show();
    }

    private TextView label(int resId) {
        var view = new TextView(this);
        view.setText(resId);
        view.setTextSize(12);
        view.setTextColor(getColor(R.color.ui_on_surface_variant));
        var density = getResources().getDisplayMetrics().density;
        view.setPadding(0, Math.round(12 * density), 0, Math.round(2 * density));
        return view;
    }

    /** 连接一下读型号，顺便触发电视上的授权弹窗。 */
    private void test(RemoteDevices.Device device) {
        var dialog = CardDialog.create(this);
        currentDialog = dialog;
        dialog.icon(R.drawable.ic_power)
            .title(device.alias)
            .status(getString(R.string.remote_device_testing, device.address()))
            .message(getString(R.string.remote_devices_hint));
        var cancel = dialog.button(getString(R.string.remote_install_cancel),
            R.style.Button_Pill_Outline, v -> dialog.dismiss());
        dialog.show();

        executor.execute(() -> {
            String result = null;
            String error = null;
            try {
                result = RemoteInstaller.probe(this, device, new RemoteInstaller.Status() {
                    @Override
                    public void onWaitingApproval() {
                        main.post(() -> {
                            if (!dialog.dialog().isShowing()) return;
                            dialog.status(R.string.remote_install_wait_approve);
                        });
                    }

                    @Override
                    public void onInstalling() {
                    }
                });
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final var info = result;
            final var failure = error;
            main.post(() -> {
                if (isDestroyed() || !dialog.dialog().isShowing()) return;
                if (failure != null) {
                    dialog.status(getString(R.string.remote_device_test_failed, failure))
                        .message(getString(R.string.remote_devices_hint));
                } else {
                    dialog.status(getString(R.string.remote_device_test_ok, info == null ? "" : info))
                        .message("");
                    RemoteDevices.touch(this, device.id);
                }
                cancel.setText(failure == null ? R.string.remote_install_done : android.R.string.ok);
                cancel.setOnClickListener(v -> dialog.dismiss());
            });
        });
    }
}
