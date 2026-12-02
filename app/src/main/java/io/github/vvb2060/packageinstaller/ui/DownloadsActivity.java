package io.github.vvb2060.packageinstaller.ui;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.vvb2060.packageinstaller.R;
import io.github.vvb2060.packageinstaller.apk.ZipParser;
import io.github.vvb2060.packageinstaller.datamodel.DownloadProbe;
import io.github.vvb2060.packageinstaller.datamodel.DownloadStore;
import io.github.vvb2060.packageinstaller.datamodel.DownloadTask;
import io.github.vvb2060.packageinstaller.datamodel.FileDataSource;
import io.github.vvb2060.packageinstaller.datamodel.ResumableDownload;
import io.github.vvb2060.packageinstaller.service.DownloadService;
import io.github.vvb2060.packageinstaller.service.InstallService;
import io.github.vvb2060.packageinstaller.ui.CardDialog;

/** 下载任务列表：进行中 / 未完成（可继续）/ 已完成。 */
public class DownloadsActivity extends FragmentActivity {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout container;
    private TextView empty;
    private EditText input;
    private CardDialog confirmDialog;
    private boolean probing;
    private TextView addButton;

    private TextView title;
    private TextView selectButton;
    private View selectionBar;
    private TextView selectAllButton;
    private TextView deleteSelectedButton;

    /** 批量选择模式：点标题栏「选择」或长按任意任务进入。 */
    private boolean selecting;
    private final Set<String> selected = new HashSet<>();
    private final Map<String, View> rowsByKey = new HashMap<>();
    private List<DownloadTask> shownTasks = new ArrayList<>();
    private List<ResumableDownload.Pending> shownOrphans = new ArrayList<>();

    private ScrollView scroll;
    private final Map<String, View> rowsById = new HashMap<>();
    private final Map<String, Drawable> iconCache = new HashMap<>();
    private final Map<String, Boolean> existsCache = new HashMap<>();
    private final Set<String> iconTried = new HashSet<>();
    private String lastSignature = "";
    private boolean loading;

    /** 列表页的进度跟随下载服务：每 800ms 读一次任务文件，只刷新变化的文字。 */
    private boolean hasActive;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            reload();
            main.postDelayed(this, hasActive ? 800 : 3000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_downloads);
        setupInsets();
        container = findViewById(R.id.download_list);
        empty = findViewById(R.id.download_empty);
        title = findViewById(R.id.downloads_title);
        selectButton = findViewById(R.id.downloads_select);
        selectionBar = findViewById(R.id.download_select_bar);
        selectAllButton = findViewById(R.id.download_select_all);
        deleteSelectedButton = findViewById(R.id.download_select_delete);

        findViewById(R.id.btn_back).setOnClickListener(v -> {
            if (selecting) exitSelection();
            else finish();
        });
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (selecting) {
                    exitSelection();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
        selectButton.setOnClickListener(v -> {
            if (selecting) exitSelection();
            else enterSelection(null);
        });
        selectAllButton.setOnClickListener(v -> toggleSelectAll());
        deleteSelectedButton.setOnClickListener(v -> confirmDeleteSelected());

        scroll = findViewById(R.id.download_scroll);
        input = findViewById(R.id.download_input);
        addButton = findViewById(R.id.download_add);
        addButton.setOnClickListener(v -> submit());
        input.setOnEditorActionListener((v, actionId, event) -> {
            submit();
            return true;
        });
        prefillFromClipboard();
    }

    /** 剪贴板里正好是链接就替用户填上，省一次粘贴。 */
    private void prefillFromClipboard() {
        var clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null || !clipboard.hasPrimaryClip()) return;
        var clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        var text = clip.getItemAt(0).coerceToText(this).toString().trim();
        if (isLink(text) && input.getText().length() == 0) input.setText(text);
    }

    /** 剪贴板里的第一段 http(s) 链接，没有就返回 null。 */
    private String clipboardLink() {
        var clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
        var clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return null;
        var text = clip.getItemAt(0).coerceToText(this).toString();
        var url = io.github.vvb2060.packageinstaller.datamodel.Urls.first(text);
        if (url != null) return url;
        var trimmed = text.trim();
        return isLink(trimmed) ? trimmed : null;
    }

    private static boolean isLink(String text) {
        return text.startsWith("http://") || text.startsWith("https://");
    }

    private void submit() {
        var url = input.getText().toString().trim();
        if (url.isEmpty()) {
            // 输入框空着就直接用剪贴板里的链接，省一步粘贴
            url = clipboardLink();
            if (url == null) {
                toast(R.string.download_need_link);
                return;
            }
            input.setText(url);
        }
        if (!isLink(url)) {
            toast(R.string.error_parse);
            return;
        }
        probeAndConfirm(url);
    }

    /** 探测链接 → 弹确认框；安装包直接交回安装流程。任务卡片的「重新下载」也走这里。 */
    private void probeAndConfirm(String url) {
        if (probing) return;
        probing = true;
        // 探测最长要几十秒（禁 HEAD 的站会退到 Range GET），按钮不给反馈的话
        // 用户会以为没点上，一直重复点
        setBusy(true);
        var imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);

        final var target = url;
        executor.execute(() -> {
            DownloadProbe probe;
            try {
                probe = DownloadProbe.probe(target);
            } catch (Exception e) {
                // 探测失败也允许下，文件名退化成 URL 最后一段
                probe = DownloadProbe.guess(target);
            }
            final var result = probe;
            main.post(() -> {
                if (isDestroyed()) return;
                probing = false;
                setBusy(false);
                showConfirm(result);
            });
        });
    }

    /** 探测期间把「下载」按钮改成「获取中…」并禁用，不然用户以为没点上。 */
    private void setBusy(boolean busy) {
        if (addButton == null) return;
        addButton.setEnabled(!busy);
        addButton.setText(busy ? R.string.download_probing : R.string.download_start);
    }

    private void showConfirm(DownloadProbe probe) {
        if (confirmDialog != null) confirmDialog.dismiss();
        var dialog = CardDialog.create(this);
        confirmDialog = dialog;
        dialog.icon(R.drawable.ic_download)
            .title(probe.name);
        var dest = probe.clearlyApk()
            ? getString(R.string.download_install_after)
            : getString(R.string.download_field_path, DownloadStore.displayPath(probe.name));
        dialog.message(getString(R.string.download_field_size, Format.size(probe.size)) + "\n"
            + getString(R.string.download_field_type, typeLabel(probe.mime)) + "\n"
            + (probe.host().isEmpty() ? ""
                : getString(R.string.download_field_host, probe.host()) + "\n")
            + dest);
        dialog.button(getString(android.R.string.cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.button(getString(R.string.download_start), R.style.Button_Pill, v -> {
            dialog.dismiss();
            if (probe.clearlyApk()) {
                // 安装包也进下载队列：先下载，下完直接进安装流程，任务照常留在列表里
                InstallService.resume(this, probe.url, probe.name);
            } else {
                DownloadService.start(this, probe.url, probe.name, probe.mime, probe.size);
            }
            input.setText("");
            toast(R.string.download_started);
            main.postDelayed(this::reload, 600);
        });
        dialog.show();
    }

    private String typeLabel(String mime) {
        if (mime == null || mime.isEmpty()) return getString(R.string.download_type_unknown);
        var value = mime.toLowerCase(java.util.Locale.ROOT);
        if (value.contains("package-archive")) return getString(R.string.download_type_apk);
        if (value.contains("zip")) return getString(R.string.download_type_archive);
        if (value.startsWith("image/")) return getString(R.string.download_type_image);
        if (value.startsWith("video/")) return getString(R.string.download_type_video);
        if (value.startsWith("audio/")) return getString(R.string.download_type_audio);
        if (value.startsWith("text/")) return getString(R.string.download_type_text);
        if (value.contains("pdf")) return getString(R.string.download_type_pdf);
        if (value.contains("octet-stream")) return getString(R.string.download_type_unknown);
        return value;
    }

    private void setupInsets() {
        var root = findViewById(R.id.root);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        var baseTop = root.getPaddingTop();
        var baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(view.getPaddingLeft(), baseTop + bars.top,
                view.getPaddingRight(), baseBottom + bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        main.removeCallbacks(ticker);
        main.postDelayed(ticker, 800);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(ticker);
    }

    @Override
    protected void onDestroy() {
        if (confirmDialog != null) confirmDialog.dismiss();
        main.removeCallbacks(ticker);
        main.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void reload() {
        if (loading) return;
        loading = true;
        executor.execute(() -> {
            var tasks = DownloadTask.all(this);
            repairStale(tasks);
            var pending = ResumableDownload.pending(this);
            main.post(() -> {
                loading = false;
                if (isDestroyed()) return;
                render(tasks, pending);
            });
        });
    }

    /**
     * 进程被系统杀掉或本应用被覆盖安装后，记录会停在「下载中 / 安装中」，
     * 但对应的前台服务已经不在了，继续等就是一个取消不掉的僵尸任务。
     * 心跳停了 30 秒以上、服务又没在跑，就降级成「已中断」。
     */
    private void repairStale(List<DownloadTask> tasks) {
        var now = System.currentTimeMillis();
        for (var task : tasks) {
            if (!DownloadTask.STATE_ACTIVE.equals(task.state)
                && !DownloadTask.STATE_INSTALLING.equals(task.state)) continue;
            var alive = (task.isInstall() ? InstallService.RUNNING : DownloadService.RUNNING) > 0;
            if (alive && now - task.updatedAt < 30_000L) continue;
            Log.w("DownloadsActivity", "stale task " + task.id + " state=" + task.state
                + " alive=" + alive + " age=" + (now - task.updatedAt));
            DownloadTask.setState(this, task.id, DownloadTask.STATE_FAILED,
                task.target, null, -1, -1);
            task.state = DownloadTask.STATE_FAILED;
            task.error = null;
            task.updatedAt = now;
        }
    }

    private void render(List<DownloadTask> tasks, List<ResumableDownload.Pending> pending) {
        // 缓存里还有 .part 但没有记录的（例如安装包下载中断），也算未完成
        var known = new java.util.HashSet<String>();
        for (var task : tasks) known.add(task.url);
        var orphans = new ArrayList<ResumableDownload.Pending>();
        for (var item : pending) {
            if (!known.contains(item.url)) orphans.add(item);
        }
        shownTasks = new ArrayList<>(tasks);
        shownOrphans = orphans;

        var signature = signature(tasks, pending);
        if (signature.equals(lastSignature)) {
            // 结构没变（还在下载中），只就地更新进度文字，不重建视图
            for (var task : tasks) {
                var row = rowsById.get(task.id);
                if (row == null) continue;
                ((TextView) row.findViewById(R.id.download_meta)).setText(metaOf(task));
                applyProgress((android.widget.ProgressBar) row.findViewById(R.id.download_progress),
                    task);
            }
            return;
        }
        lastSignature = signature;
        rowsById.clear();
        rowsByKey.clear();
        existsCache.clear();
        var scrollY = scroll == null ? 0 : scroll.getScrollY();
        container.removeAllViews();
        var now = System.currentTimeMillis();
        var active = new ArrayList<DownloadTask>();
        var unfinished = new ArrayList<DownloadTask>();
        var done = new ArrayList<DownloadTask>();
        for (var task : tasks) {
            switch (bucket(task, now)) {
                case BUCKET_ACTIVE -> active.add(task);
                case BUCKET_DONE -> done.add(task);
                default -> unfinished.add(task);
            }
        }

        var total = active.size() + unfinished.size() + done.size() + orphans.size();
        empty.setVisibility(total == 0 ? View.VISIBLE : View.GONE);

        hasActive = !active.isEmpty() || !orphans.isEmpty();
        addSection(R.string.downloads_section_active, active);
        addSection(R.string.downloads_section_unfinished, unfinished);
        for (var item : orphans) addOrphan(item);
        addSection(R.string.downloads_section_done, done);

        if (selecting && total == 0) exitSelection();
        applySelectionUi();

        if (scroll != null) {
            main.post(() -> scroll.scrollTo(0, Math.min(scrollY, scroll.getChildAt(0) == null
                ? 0 : Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight()))));
        }
    }

    /** 只反映结构：分组归属 + 状态；进度变化不算，免得每 800ms 重建一次。 */
    private String signature(List<DownloadTask> tasks, List<ResumableDownload.Pending> pending) {
        var builder = new StringBuilder();
        var known = new HashSet<String>();
        for (var task : tasks) {
            known.add(task.url);
            builder.append(task.id).append(':').append(bucket(task, System.currentTimeMillis()))
                .append(';');
        }
        for (var item : pending) {
            if (!known.contains(item.url)) builder.append('p').append(item.url).append(';');
        }
        return builder.toString();
    }

    private static final int BUCKET_ACTIVE = 0;
    private static final int BUCKET_UNFINISHED = 1;
    private static final int BUCKET_DONE = 2;

    private static int bucket(DownloadTask task, long now) {
        if (DownloadTask.STATE_DONE.equals(task.state)) return BUCKET_DONE;
        if ((DownloadTask.STATE_ACTIVE.equals(task.state)
                || DownloadTask.STATE_INSTALLING.equals(task.state))
            && now - task.updatedAt < 20_000L) {
            return BUCKET_ACTIVE;
        }
        return BUCKET_UNFINISHED;
    }

    private void addSection(int titleRes, List<DownloadTask> items) {
        if (items.isEmpty()) return;
        var header = new TextView(this, null, 0, R.style.Text_Caption);
        header.setText(titleRes);
        header.setPadding(0, dp(14), 0, dp(6));
        container.addView(header);
        for (var task : items) addRow(task);
    }

    private void addRow(DownloadTask task) {
        var row = getLayoutInflater().inflate(R.layout.item_download, container, false);
        ((TextView) row.findViewById(R.id.download_name)).setText(task.name);

        ((TextView) row.findViewById(R.id.download_meta)).setText(metaOf(task));
        applyProgress((android.widget.ProgressBar) row.findViewById(R.id.download_progress), task);
        applyIcon(row, task);
        rowsById.put(task.id, row);
        rowsByKey.put(task.id, row);

        // 一律两个按钮：查看详情 + 删除（下载中的第二格换成暂停）。打开 / 继续 / 取消都在详情里
        row.findViewById(R.id.download_detail).setOnClickListener(v -> {
            if (selecting) toggleSelection(task.id);
            else showDetail(task);
        });
        var secondary = (TextView) row.findViewById(R.id.download_delete);
        if (bucket(task, System.currentTimeMillis()) == BUCKET_ACTIVE) {
            secondary.setText(R.string.download_pause);
            secondary.setOnClickListener(v -> pause(task));
        } else {
            secondary.setText(R.string.download_delete);
            secondary.setOnClickListener(v -> confirmDelete(task));
        }
        row.setOnClickListener(v -> {
            if (selecting) toggleSelection(task.id);
            else showDetail(task);
        });
        // 长按任意任务直接进入批量选择，并选中这一条
        row.setOnLongClickListener(v -> {
            if (selecting) return false;
            enterSelection(task.id);
            return true;
        });
        bindSelection(row, selected.contains(task.id));
        container.addView(row);
    }

    /** 文件还在不在：安装包类下完就删了，普通下载要按 URI 探一下。结果按任务缓存。 */
    private boolean fileAvailable(DownloadTask task) {
        var cached = existsCache.get(task.id);
        if (cached != null) return cached;
        boolean exists;
        if (task.isInstall() || task.target == null || task.target.isEmpty()) {
            exists = false;
        } else {
            try (var pfd = getContentResolver().openFileDescriptor(Uri.parse(task.target), "r")) {
                exists = pfd != null;
            } catch (Exception e) {
                exists = false;
            }
        }
        existsCache.put(task.id, exists);
        return exists;
    }

    /** 按文件类型给图标；拿不到类型就退回通用文件图标。 */
    private void applyIcon(View row, DownloadTask task) {
        var icon = (ImageView) row.findViewById(R.id.download_icon);
        if (icon == null) return;
        // 文件已经不在的，图标调淡，一眼能看出来
        icon.setAlpha(DownloadTask.STATE_DONE.equals(task.state) && !fileAvailable(task)
            ? 0.35f : 1f);
        var cached = iconCache.get(task.id);
        if (cached != null) {
            icon.setImageDrawable(cached);
            icon.setImageTintList(null);
            return;
        }
        // 已装应用的图标最准：解析出过包名就直接问系统要
        if (task.packageName != null && !task.packageName.isEmpty()) {
            try {
                var appIcon = getPackageManager().getApplicationIcon(task.packageName);
                if (appIcon != null) {
                    iconCache.put(task.id, appIcon);
                    icon.setImageDrawable(appIcon);
                    icon.setImageTintList(null);
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        icon.setImageResource(iconFor(task));
        icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_on_surface_variant)));
        // 本地还留着 APK 的，从包里把 launcher 图标抠出来（异步，拿到会覆盖类型图标）
        if (task.target != null && !task.target.isEmpty() && task.looksLikeApk()
            && iconTried.add(task.id)) {
            loadApkIcon(task);
        }
    }

    /** 从本地 APK 文件里取应用图标；失败就保持类型图标。 */
    private void loadApkIcon(DownloadTask task) {
        executor.execute(() -> {
            Drawable drawable = null;
            try (var pfd = getContentResolver().openFileDescriptor(Uri.parse(task.target), "r")) {
                if (pfd != null) {
                    var parser = new ZipParser(FileDataSource.asDataSource(pfd));
                    drawable = parser.parse().getIcon();
                }
            } catch (Exception | LinkageError ignored) {
            }
            if (drawable == null) return;
            final var loaded = drawable;
            main.post(() -> {
                iconCache.put(task.id, loaded);
                var row = rowsById.get(task.id);
                if (row == null) return;
                var iv = (ImageView) row.findViewById(R.id.download_icon);
                if (iv != null) {
                    iv.setImageDrawable(loaded);
                    iv.setImageTintList(null);
                }
            });
        });
    }

    private static int iconFor(DownloadTask task) {
        var name = task.name == null ? "" : task.name.toLowerCase(Locale.ROOT);
        var mime = task.mime == null ? "" : task.mime.toLowerCase(Locale.ROOT);
        if (task.looksLikeApk()) return R.drawable.ic_file_apk;
        if (mime.startsWith("image/") || name.matches(".*\\.(jpg|jpeg|png|gif|webp|bmp|heic)$")) {
            return R.drawable.ic_file_image;
        }
        if (mime.startsWith("video/") || name.matches(".*\\.(mp4|mkv|mov|avi|webm|flv|ts)$")) {
            return R.drawable.ic_file_video;
        }
        if (mime.startsWith("audio/") || name.matches(".*\\.(mp3|flac|wav|m4a|aac|ogg|ape)$")) {
            return R.drawable.ic_file_audio;
        }
        if (mime.contains("pdf") || name.endsWith(".pdf")) return R.drawable.ic_file_pdf;
        if (mime.contains("zip") || mime.contains("rar") || mime.contains("compressed")
            || name.matches(".*\\.(zip|rar|7z|tar|gz|xz|bz2)$")) {
            return R.drawable.ic_file_zip;
        }
        if (mime.startsWith("text/") || name.matches(".*\\.(txt|md|log|json|xml|csv|ini)$")) {
            return R.drawable.ic_file_text;
        }
        return R.drawable.ic_file_generic;
    }

    /** 暂停：停掉下载但保留 .part，任务变成「已中断」，随时可以继续。 */
    private void pause(DownloadTask task) {
        if (task.isInstall()) {
            InstallService.requestPause();
        } else {
            DownloadService.requestPause();
        }
        toast(R.string.download_paused);
        main.postDelayed(this::reload, 600);
    }

    private void applyProgress(android.widget.ProgressBar progress, DownloadTask task) {
        if (progress == null) return;
        var state = bucket(task, System.currentTimeMillis());
        if (state == BUCKET_DONE) {
            progress.setVisibility(View.GONE);
            return;
        }
        progress.setVisibility(View.VISIBLE);
        if (DownloadTask.STATE_INSTALLING.equals(task.state)) {
            // 包已经下完，安装本身没有字节进度
            progress.setIndeterminate(true);
            progress.setProgress(0);
            return;
        }
        if (task.size > 0) {
            progress.setIndeterminate(false);
            progress.setProgress((int) Math.min(100, task.downloaded * 100 / task.size));
        } else {
            progress.setIndeterminate(state == BUCKET_ACTIVE);
            progress.setProgress(0);
        }
    }

    /** 删正在下载的任务前先让服务停下，免得它继续往已删的 .part 里写。 */
    private void cancelIfActive(DownloadTask task) {
        if (bucket(task, System.currentTimeMillis()) != BUCKET_ACTIVE) return;
        if (task.isInstall()) {
            InstallService.requestCancel();
        } else {
            DownloadService.requestCancel();
        }
    }

    /** 删除前问一句：只删任务，还是连文件一起删。安装包没有留下文件，就只问任务。 */
    private void confirmDelete(DownloadTask task) {
        var done = bucket(task, System.currentTimeMillis()) == BUCKET_DONE;
        // 只有真正落到 Download 目录的记录才有文件可删
        var hasFile = done && !task.isInstall() && task.target != null;
        var dialog = CardDialog.create(this);
        dialog.icon(R.drawable.ic_trash)
            .title(R.string.delete_task_title)
            .message(getString(!done ? R.string.delete_task_unfinished_msg
                : hasFile ? R.string.delete_task_done_msg
                : R.string.delete_task_no_file_msg, task.name));
        dialog.button(getString(android.R.string.cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.button(getString(R.string.delete_task_only), R.style.Button_Pill_Tonal, v -> {
            dialog.dismiss();
            deleteRecord(task);
        });
        if (hasFile) {
            dialog.button(getString(R.string.delete_task_and_file),
                R.style.Button_Pill_Danger, v -> {
                dialog.dismiss();
                deleteWithFile(task, true);
            });
        } else if (!done) {
            dialog.button(getString(R.string.delete_task_and_rest),
                R.style.Button_Pill_Danger, v -> {
                dialog.dismiss();
                deleteWithFile(task, false);
            });
        }
        dialog.show();
    }

    private void deleteRecord(DownloadTask task) {
        cancelIfActive(task);
        executor.execute(() -> {
            if (!DownloadTask.STATE_DONE.equals(task.state)) {
                ResumableDownload.delete(this, task.url);
            }
            DownloadTask.remove(this, task.id);
            main.post(this::reload);
        });
    }

    private void deleteWithFile(DownloadTask task, boolean done) {
        cancelIfActive(task);
        executor.execute(() -> {
            if (done) {
                if (task.target != null) {
                    try {
                        getContentResolver().delete(android.net.Uri.parse(task.target), null, null);
                    } catch (RuntimeException ignored) {
                    }
                }
            } else {
                ResumableDownload.delete(this, task.url);
            }
            DownloadTask.remove(this, task.id);
            main.post(this::reload);
        });
    }

    private String metaOf(DownloadTask task) {
        var meta = new StringBuilder();
        var install = task.isInstall();
        if (DownloadTask.STATE_DONE.equals(task.state)) {
            if (install) {
                // 安装包下完就删了，直接说明白，别让人以为还能点开
                meta.append(getString(R.string.downloads_state_installed_nofile));
            } else if (fileAvailable(task)) {
                meta.append(getString(R.string.downloads_state_done));
            } else {
                meta.append(getString(R.string.downloads_state_file_deleted));
            }
            if (task.size > 0) meta.append(" · ").append(Format.size(task.size));
        } else if (DownloadTask.STATE_PAUSED.equals(task.state)) {
            meta.append(getString(R.string.downloads_state_paused));
            if (task.size > 0) {
                meta.append(" · ").append((int) (task.downloaded * 100 / task.size)).append('%');
            }
        } else if (DownloadTask.STATE_FAILED.equals(task.state)) {
            if (task.error == null || task.error.isEmpty()) {
                // 取消 / 中断：不带原因，当「未完成」看
                meta.append(getString(R.string.downloads_state_interrupted));
            } else {
                meta.append(getString(install ? R.string.downloads_state_install_failed
                    : R.string.downloads_state_failed)).append(" · ").append(task.error);
            }
        } else if (DownloadTask.STATE_INSTALLING.equals(task.state)
            && bucket(task, System.currentTimeMillis()) == BUCKET_ACTIVE) {
            meta.append(getString(R.string.downloads_state_installing));
        } else if (bucket(task, System.currentTimeMillis()) == BUCKET_ACTIVE) {
            meta.append(getString(R.string.notify_downloading)).append(" · ")
                .append(Format.size(task.downloaded));
            if (task.size > 0) {
                meta.append(" / ").append(Format.size(task.size))
                    .append(" · ").append((int) (task.downloaded * 100 / task.size)).append('%');
            }
        } else {
            meta.append(Format.size(task.downloaded));
            if (task.size > 0) {
                meta.append(" / ").append(Format.size(task.size))
                    .append(" · ").append((int) (task.downloaded * 100 / task.size)).append('%');
            }
        }
        return meta.toString();
    }

    private void addOrphan(ResumableDownload.Pending item) {
        var row = getLayoutInflater().inflate(R.layout.item_download, container, false);
        ((TextView) row.findViewById(R.id.download_name)).setText(item.label);
        ((TextView) row.findViewById(R.id.download_meta)).setText(
            getString(R.string.resume_downloaded, Format.size(item.downloaded)));
        // 孤儿记录（有 .part 没任务行）也走详情：临时造一条任务数据
        var task = new DownloadTask(DownloadTask.idOf(item.url), item.url, item.label,
            DownloadProbe.mimeFromName(item.label), DownloadTask.STATE_FAILED);
        task.downloaded = item.downloaded;
        applyIcon(row, task);
        var key = orphanKey(item.url);
        rowsByKey.put(key, row);
        row.findViewById(R.id.download_detail).setOnClickListener(v -> {
            if (selecting) toggleSelection(key);
            else showDetail(task);
        });
        row.findViewById(R.id.download_delete).setOnClickListener(v -> executor.execute(() -> {
            ResumableDownload.delete(this, item.url);
            main.post(this::reload);
        }));
        row.setOnClickListener(v -> {
            if (selecting) toggleSelection(key);
            else showDetail(task);
        });
        row.setOnLongClickListener(v -> {
            if (selecting) return false;
            enterSelection(key);
            return true;
        });
        bindSelection(row, selected.contains(key));
        container.addView(row);
    }

    private static String orphanKey(String url) {
        return "p:" + url;
    }

    /** 进入批量选择；key 不为空时顺带选中这一条（长按进入）。 */
    private void enterSelection(String key) {
        selecting = true;
        selected.clear();
        if (key != null) selected.add(key);
        bindAllRows();
        applySelectionUi();
    }

    private void exitSelection() {
        selecting = false;
        selected.clear();
        bindAllRows();
        applySelectionUi();
    }

    private void toggleSelection(String key) {
        if (!selecting) return;
        if (!selected.remove(key)) selected.add(key);
        var row = rowsByKey.get(key);
        if (row != null) bindSelection(row, selected.contains(key));
        applySelectionUi();
    }

    /** 全选 / 取消全选，包含缓存里还有 .part 的孤儿任务。 */
    private void toggleSelectAll() {
        var all = allKeys();
        if (!all.isEmpty() && selected.containsAll(all)) selected.clear();
        else selected.addAll(all);
        bindAllRows();
        applySelectionUi();
    }

    private void bindAllRows() {
        for (var entry : rowsByKey.entrySet()) {
            bindSelection(entry.getValue(), selected.contains(entry.getKey()));
        }
    }

    /** 选择模式下：左侧显示勾选圈，选中整行换底色，右侧两个按钮先收起；退出时还原。 */
    private void bindSelection(View row, boolean checked) {
        var check = (ImageView) row.findViewById(R.id.download_check);
        if (check != null) {
            check.setVisibility(selecting ? View.VISIBLE : View.GONE);
            if (selecting) {
                check.setImageResource(checked ? R.drawable.ic_check_circle
                    : R.drawable.ic_circle_outline);
                check.setImageTintList(ColorStateList.valueOf(
                    getColor(checked ? R.color.ui_primary : R.color.ui_outline)));
            }
        }
        row.setBackgroundResource(selecting && checked
            ? R.drawable.bg_card_selected : R.drawable.bg_card);
        var actions = row.findViewById(R.id.download_actions);
        if (actions != null) actions.setVisibility(selecting ? View.GONE : View.VISIBLE);
    }

    /** 列表里所有可选项的 key：任务 id，孤儿任务用 p:url。 */
    private Set<String> allKeys() {
        var keys = new HashSet<String>();
        for (var task : shownTasks) keys.add(task.id);
        for (var item : shownOrphans) keys.add(orphanKey(item.url));
        return keys;
    }

    private void applySelectionUi() {
        // 任务被别处删掉时，顺手把失效的选择项清掉
        selected.retainAll(allKeys());
        var count = selected.size();
        if (title != null) {
            title.setText(selecting
                ? getString(R.string.downloads_selected_title, count)
                : getString(R.string.downloads_title));
        }
        if (selectButton != null) {
            selectButton.setText(selecting
                ? R.string.downloads_select_done : R.string.downloads_select);
            selectButton.setVisibility(selecting || !rowsByKey.isEmpty()
                ? View.VISIBLE : View.GONE);
        }
        if (selectionBar != null) {
            selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        }
        if (selectAllButton != null) {
            var all = allKeys();
            selectAllButton.setText(!all.isEmpty() && selected.containsAll(all)
                ? R.string.downloads_select_none : R.string.downloads_select_all);
        }
        if (deleteSelectedButton != null) {
            deleteSelectedButton.setEnabled(count > 0);
            deleteSelectedButton.setAlpha(count > 0 ? 1f : 0.45f);
            deleteSelectedButton.setText(count > 0
                ? getString(R.string.downloads_delete_count, count)
                : getString(R.string.downloads_delete_selected));
        }
    }

    /** 批量删除确认：和单条删除一样，问清要不要连 Download 里的文件一起删。 */
    private void confirmDeleteSelected() {
        var tasks = new ArrayList<DownloadTask>();
        for (var task : shownTasks) {
            if (selected.contains(task.id)) tasks.add(task);
        }
        var orphans = new ArrayList<ResumableDownload.Pending>();
        for (var item : shownOrphans) {
            if (selected.contains(orphanKey(item.url))) orphans.add(item);
        }
        if (tasks.isEmpty() && orphans.isEmpty()) return;

        var now = System.currentTimeMillis();
        var doneFiles = 0;
        var active = 0;
        for (var task : tasks) {
            if (DownloadTask.STATE_DONE.equals(task.state)) {
                if (!task.isInstall() && task.target != null) doneFiles++;
            }
            if (bucket(task, now) == BUCKET_ACTIVE) active++;
        }
        var count = tasks.size() + orphans.size();

        var dialog = CardDialog.create(this);
        dialog.icon(R.drawable.ic_trash)
            .title(getString(R.string.delete_tasks_title, count));
        var message = new StringBuilder(getString(doneFiles > 0
            ? R.string.delete_tasks_msg_file : R.string.delete_tasks_msg_record, doneFiles));
        if (active > 0) {
            message.append('\n').append(getString(R.string.delete_tasks_msg_active, active));
        }
        dialog.message(message.toString());
        dialog.button(getString(android.R.string.cancel), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        dialog.button(getString(R.string.delete_task_only), R.style.Button_Pill_Tonal, v -> {
            dialog.dismiss();
            deleteSelectedTasks(tasks, orphans, false);
        });
        if (doneFiles > 0 || active > 0) {
            dialog.button(getString(doneFiles > 0
                    ? R.string.delete_task_and_file : R.string.delete_task_and_rest),
                R.style.Button_Pill_Danger, v -> {
                dialog.dismiss();
                deleteSelectedTasks(tasks, orphans, true);
            });
        }
        dialog.show();
    }

    /**
     * 批量删除：进行中的先让服务停下，未完成的清掉 .part，
     * 有文件的按需删文件，最后一次性重写任务记录。
     */
    private void deleteSelectedTasks(List<DownloadTask> tasks,
                                     List<ResumableDownload.Pending> orphans,
                                     boolean withFile) {
        var count = tasks.size() + orphans.size();
        var now = System.currentTimeMillis();
        executor.execute(() -> {
            var ids = new HashSet<String>();
            for (var task : tasks) {
                ids.add(task.id);
                if (bucket(task, now) == BUCKET_ACTIVE) {
                    if (task.isInstall()) InstallService.requestCancel();
                    else DownloadService.requestCancel();
                }
                if (!DownloadTask.STATE_DONE.equals(task.state)) {
                    ResumableDownload.delete(this, task.url);
                } else if (withFile && !task.isInstall() && task.target != null) {
                    try {
                        getContentResolver().delete(Uri.parse(task.target), null, null);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            for (var item : orphans) {
                ResumableDownload.delete(this, item.url);
            }
            DownloadTask.removeAll(this, ids);
            main.post(() -> {
                if (isDestroyed()) return;
                exitSelection();
                reload();
                toast(getString(R.string.downloads_deleted, count));
            });
        });
    }

    private void resume(DownloadTask task) {
        if (task.looksLikeApk()) {
            InstallService.resume(this, task.url, task.name);
            toast(R.string.resume_started);
            return;
        }
        DownloadService.start(this, task.url, task.name, task.mime, task.size);
        toast(R.string.resume_started);
    }

    /**
     * 点任务卡片看详情：状态、保存位置、原始链接（可长按复制），底部「重新下载」和「打开」。
     * 安装包下载完临时文件就删了，所以这类没有「打开」，只能重新下载（会重新走安装流程）。
     */
    private void showDetail(DownloadTask task) {
        var dialog = CardDialog.create(this);
        var detailIcon = iconCache.get(task.id);
        if (detailIcon != null) {
            dialog.icon(detailIcon);
        } else {
            var typeIcon = getDrawable(iconFor(task)).mutate();
            typeIcon.setTint(getColor(R.color.ui_on_surface_variant));
            dialog.icon(typeIcon);
        }
        dialog.title(task.name);

        var info = new StringBuilder(metaOf(task));
        if (task.updatedAt > 0) {
            info.append('\n').append(new SimpleDateFormat("yyyy-MM-dd HH:mm",
                Locale.getDefault()).format(new Date(task.updatedAt)));
        }
        dialog.message(info.toString());

        var label = new TextView(this);
        label.setText(R.string.download_detail_link);
        label.setTextSize(11.5f);
        label.setTextColor(getColor(R.color.ui_on_surface_variant));
        dialog.addContent(label);

        var link = new TextView(this);
        link.setText(task.url);
        link.setTextSize(11.5f);
        link.setTextColor(getColor(R.color.ui_primary));
        link.setTextIsSelectable(true);
        // 长直链（带 token）会撑满整个弹窗，限制 4 行；点一下复制的是完整链接
        link.setMaxLines(4);
        link.setEllipsize(android.text.TextUtils.TruncateAt.END);
        link.setOnClickListener(v -> copyLink(task.url));
        link.setPadding(0, dp(3), 0, dp(3));
        dialog.addContent(link);

        var done = DownloadTask.STATE_DONE.equals(task.state);
        var active = bucket(task, System.currentTimeMillis()) == BUCKET_ACTIVE;

        dialog.button(getString(R.string.notify_close), R.style.Button_Pill_Outline,
            v -> dialog.dismiss());
        if (active) {
            dialog.button(getString(R.string.notify_cancel), R.style.Button_Pill_Danger, v -> {
                dialog.dismiss();
                if (task.isInstall()) {
                    InstallService.requestCancel();
                } else {
                    DownloadService.requestCancel();
                }
                toast(R.string.notify_cancelled);
            });
        } else {
            dialog.button(getString(R.string.download_redownload), R.style.Button_Pill_Tonal,
                v -> {
                    dialog.dismiss();
                    redownload(task);
                });
            if (done) {
                if (!task.isInstall() && task.target != null) {
                    dialog.button(getString(R.string.download_open), R.style.Button_Pill, v -> {
                        dialog.dismiss();
                        openFile(task);
                    });
                }
            } else {
                dialog.button(getString(R.string.resume_action), R.style.Button_Pill, v -> {
                    dialog.dismiss();
                    resume(task);
                });
            }
        }
        dialog.show();
    }

    /** 点链接直接复制到剪贴板，比长按选词再点复制快。 */
    private void copyLink(String url) {
        var clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("url", url));
        toast(R.string.download_link_copied);
    }

    /** 重新下载：清掉旧记录和残留的 .part，再走一遍探测 + 确认。 */
    private void redownload(DownloadTask task) {
        var url = task.url;
        var id = task.id;
        executor.execute(() -> {
            ResumableDownload.delete(this, url);
            DownloadTask.remove(this, id);
            main.post(() -> {
                reload();
                probeAndConfirm(url);
            });
        });
    }

    private void openFile(DownloadTask task) {
        // 服务器给的 mime 经常是 octet-stream，APK 要按安装包类型打开，否则系统找不到安装器
        var mime = task.looksLikeApk()
            ? "application/vnd.android.package-archive" : task.mime;
        var intent = DownloadStore.openIntent(this, task.target, mime);
        if (intent == null) {
            toast(R.string.download_open_failed);
            return;
        }
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            toast(R.string.download_open_failed);
        }
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
