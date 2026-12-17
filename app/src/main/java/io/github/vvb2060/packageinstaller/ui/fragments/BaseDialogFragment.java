package io.github.vvb2060.packageinstaller.ui.fragments;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ViewModelProvider;

import io.github.vvb2060.packageinstaller.core.Privilege;
import io.github.vvb2060.packageinstaller.installmodel.InstallStage;
import io.github.vvb2060.packageinstaller.ui.CardDialog;
import io.github.vvb2060.packageinstaller.ui.InstallLaunch;
import io.github.vvb2060.packageinstaller.viewmodel.InstallViewModel;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public abstract sealed class BaseDialogFragment extends DialogFragment permits
    InstallConfirmationFragment, InstallErrorFragment, InstallFailedFragment,
    InstallInstallingFragment, InstallParseFragment, InstallSuccessFragment,
    UninstallConfirmationFragment, SettingsFragment, DownloadConfirmFragment {

    private static final ExecutorService ACTION_EXECUTOR = Executors.newSingleThreadExecutor();

    public final int stageCode;
    InstallViewModel mViewModel;
    private CardDialog card;

    /** 特权操作会阻塞（su 起进程），统一丢到后台线程。 */
    protected static void runAction(Runnable task) {
        ACTION_EXECUTOR.execute(task);
    }

    public BaseDialogFragment(InstallStage dialogData) {
        stageCode = dialogData.stageCode;
    }

    protected abstract void onBuild(CardDialog card);

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mViewModel = new ViewModelProvider(requireActivity())
            .get(InstallViewModel.class);
    }

    @NonNull
    @Override
    public final Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        card = CardDialog.create(requireContext());
        onBuild(card);
        return card.dialog();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (card != null) card.constrainHeight();
    }

    @Override
    public void onCancel(@NonNull DialogInterface dialog) {
        super.onCancel(dialog);
        // 从主界面打开的弹窗按返回只应关自己，不能把首页也关掉
        finishOrDismiss();
    }

    protected void finish() {
        dismissAllowingStateLoss();
        var activity = getActivity();
        if (activity == null) return;
        finishHost(activity);
    }

    private static void finishHost(Activity activity) {
        var intent = activity.getIntent();
        // 外部（浏览器/文件管理器）带着 NEW_TASK 打开时独占一个 task，需要连 task 一起清掉；
        // 从主界面用 startActivity 进来的和主界面同 task，只 finish 自己。
        var removeTask = intent != null
            && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0;
        var handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            if (removeTask) {
                activity.finishAndRemoveTask();
            } else {
                activity.finish();
            }
        }, 100);
    }

    /**
     * 拉起别的应用后收起自己：不能马上 finish——HyperOS 拦截跨应用启动时会弹
     * 「是否允许打开」确认框，它挂在发起方的任务上，发起方一 finish 确认框就跟着没了。
     * 所以这里只关掉自己的卡片，等宿主真的被压到后台（弹窗或目标应用接管），
     * 或者用户又回到这里（拒绝了 / 没拉起来）时再 finish。
     */
    protected void launchAndFinish(Intent intent, boolean safeMode) {
        var activity = getActivity();
        if (activity == null || intent == null) {
            finish();
            return;
        }
        startActivitySafe(intent, safeMode);
        dismissDialog();
        var lifecycle = activity.getLifecycle();
        lifecycle.addObserver(new LifecycleEventObserver() {
            private boolean paused;
            private boolean done;

            @Override
            public void onStateChanged(@NonNull LifecycleOwner source, @NonNull Lifecycle.Event event) {
                if (done) return;
                if (event == Lifecycle.Event.ON_PAUSE) {
                    paused = true;
                } else if (event == Lifecycle.Event.ON_RESUME) {
                    if (!paused) return;
                    done = true;
                    lifecycle.removeObserver(this);
                    if (!activity.isFinishing() && !activity.isDestroyed()) finishHost(activity);
                } else if (event == Lifecycle.Event.ON_DESTROY) {
                    done = true;
                    lifecycle.removeObserver(this);
                }
            }
        });
    }

    /** 仅关闭弹窗本身（主界面打开的子弹窗用）。 */
    protected void dismissDialog() {
        dismissAllowingStateLoss();
    }

    /** 宿主是安装器弹窗页时顺手关掉宿主，从主界面打开时只关子弹窗。 */
    protected void finishOrDismiss() {
        if (getActivity() instanceof InstallLaunch) {
            finish();
        } else {
            dismissDialog();
        }
    }

    protected void startActivitySafe(Intent intent, boolean safeMode) {
        if (intent == null) return;
        if (safeMode) {
            Privilege.startActivity(intent);
            return;
        }
        try {
            requireActivity().startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
    }
}
