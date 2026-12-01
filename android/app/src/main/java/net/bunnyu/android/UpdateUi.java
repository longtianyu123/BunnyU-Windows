package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.*;
import java.io.File;
import java.util.Locale;

final class UpdateUi {
  static final int NOTIFICATION_PERMISSION = 401, INSTALL_PERMISSION = 402;
  private static final int INK = 0xFF1A1D1B;
  private static final int MUTED = 0xFF757A76;
  private static final int ACCENT = 0xFF2B5B42;
  private static final int DANGER = 0xFFB3261E;
  private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

  private final Activity activity;
  private final Runnable onStateChanged;
  private boolean waitingInstall = false;
  private boolean resumed = false;
  private boolean installTriggeredForCurrentDownload = false;
  private long autoPromptedVersionCode = -1;

  private AlertDialog promptDialog;
  private AlertDialog progressDialog;
  private ProgressBar progressBar;
  private TextView progressLine;
  private TextView speedLine;

  private final Runnable serviceListener = this::onSnapshotChanged;

  UpdateUi(Activity activity, Runnable onStateChanged) {
    this.activity = activity;
    this.onStateChanged = onStateChanged;
  }

  void attach() {
    UpdateService.addListener(serviceListener);
  }

  void detach() {
    UpdateService.removeListener(serviceListener);
    dismissQuietly(promptDialog);
    dismissQuietly(progressDialog);
  }

  void setResumed(boolean isResumed) {
    this.resumed = isResumed;
    if (isResumed) {
      onSnapshotChanged();
    }
  }

  void firstRun() {
    var settings = activity.getSharedPreferences("settings", 0);
    if (settings.getBoolean("permissionsExplained", false)) return;
    settings.edit().putBoolean("permissionsExplained", true).apply();
    if (Build.VERSION.SDK_INT >= 33
        && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
      activity.requestPermissions(
          new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
    }
  }

  void explainInstallPermission() {
    if (activity.getPackageManager().canRequestPackageInstalls()) return;
    new AlertDialog.Builder(activity)
        .setTitle("允许安装更新")
        .setMessage("下载已完成，需要授予安装未知应用权限以完成升级。")
        .setPositiveButton("去开启", (d, w) -> openInstallSettings())
        .setNegativeButton("稍后", null)
        .show();
  }

  private void openInstallSettings() {
    try {
      activity.startActivityForResult(
          new Intent(
              Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
              Uri.parse("package:" + activity.getPackageName())),
          INSTALL_PERMISSION);
    } catch (ActivityNotFoundException e) {
      toast("请在系统设置中允许安装未知应用");
    }
  }

  void returnedFromSettings() {
    if (waitingInstall) {
      waitingInstall = false;
      if (activity.getPackageManager().canRequestPackageInstalls()) install();
    }
  }

  String mineSummary() {
    UpdateService.Snapshot s = UpdateService.snapshot();
    return switch (s.state()) {
      case DOWNLOADING -> "下载中 " + s.percent() + "%";
      case VERIFYING -> "校验中…";
      case READY ->
          s.manifest() != null ? "点击安装 v" + s.manifest().versionName() : "点击安装新版";
      case AVAILABLE ->
          s.manifest() != null ? "发现新版 v" + s.manifest().versionName() : "发现新版本";
      default -> {
        String ver = UpdateService.installedName(activity);
        yield ver.isEmpty() ? "" : "v" + ver;
      }
    };
  }

  void handleNotificationIntent(Intent intent) {
    if (intent != null && intent.getBooleanExtra("showUpdates", false)) {
      intent.removeExtra("showUpdates");
      onUserTapCheckUpdate();
    }
  }

  void onUserTapCheckUpdate() {
    UpdateService.Snapshot s = UpdateService.snapshot();
    if (s.state() == UpdateService.State.DOWNLOADING
        || s.state() == UpdateService.State.VERIFYING) {
      showProgressDialog();
      return;
    }
    if (s.state() == UpdateService.State.READY && s.manifest() != null) {
      showReadyDialog(s.manifest(), s.rawManifest());
      return;
    }
    if (s.state() == UpdateService.State.AVAILABLE && s.manifest() != null) {
      showAskDownloadDialog(s.manifest(), s.rawManifest());
      return;
    }
    toast("正在检查更新…");
    UpdateService.checkQuietly(
        activity,
        () -> {
          if (activity.isFinishing()) return;
          if (onStateChanged != null) onStateChanged.run();
          UpdateService.Snapshot after = UpdateService.snapshot();
          if (after.state() == UpdateService.State.AVAILABLE && after.manifest() != null) {
            autoPromptedVersionCode = after.manifest().versionCode();
            showAskDownloadDialog(after.manifest(), after.rawManifest());
          } else if (after.state() == UpdateService.State.READY && after.manifest() != null) {
            autoPromptedVersionCode = after.manifest().versionCode();
            showReadyDialog(after.manifest(), after.rawManifest());
          } else {
            String msg = after.message().isEmpty() ? "当前已是最新版本" : after.message();
            toast(msg);
          }
        });
  }

  private void onSnapshotChanged() {
    if (activity.isFinishing()) return;
    if (onStateChanged != null) onStateChanged.run();
    UpdateService.Snapshot s = UpdateService.snapshot();

    if (progressDialog != null && progressDialog.isShowing()) {
      updateProgressViews(s);
    }

    if (s.state() == UpdateService.State.READY && s.manifest() != null) {
      if (progressDialog != null && progressDialog.isShowing()) {
        dismissQuietly(progressDialog);
        progressDialog = null;
        if (!installTriggeredForCurrentDownload) {
          installTriggeredForCurrentDownload = true;
          install();
        }
        return;
      }
      if (resumed && s.manifest().versionCode() != autoPromptedVersionCode) {
        autoPromptedVersionCode = s.manifest().versionCode();
        showReadyDialog(s.manifest(), s.rawManifest());
      }
      return;
    }

    if (s.state() == UpdateService.State.FAILED) {
      if (progressDialog != null && progressDialog.isShowing()) {
        dismissQuietly(progressDialog);
        progressDialog = null;
        showFailedDialog(s);
      }
      return;
    }

    if (s.state() == UpdateService.State.AVAILABLE
        && s.manifest() != null
        && resumed
        && s.manifest().versionCode() != autoPromptedVersionCode) {
      try {
        if (s.manifest().versionCode() > UpdateService.installed(activity)) {
          autoPromptedVersionCode = s.manifest().versionCode();
          showAskDownloadDialog(s.manifest(), s.rawManifest());
        }
      } catch (Exception ignored) {
      }
    }
  }

  private void showAskDownloadDialog(UpdateManifest m, String raw) {
    if (activity.isFinishing()) return;
    dismissQuietly(promptDialog);

    LinearLayout box = new LinearLayout(activity);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(14), dp(22), dp(6));

    box.addView(
        focusableItem("最新版本：v" + m.versionName() + "（" + Protocol.formatBytesSize(m.size()) + "）", INK, true));
    if (!m.notes().isBlank()) {
      TextView notes = focusableItem("更新内容：" + m.notes().trim(), INK, false);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
      lp.topMargin = dp(8);
      box.addView(notes, lp);
    }
    TextView ask = focusableItem("是否立即下载更新？", MUTED, false);
    LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(-1, -2);
    askLp.topMargin = dp(10);
    box.addView(ask, askLp);

    promptDialog =
        new AlertDialog.Builder(activity)
            .setTitle("发现新版本 v" + m.versionName())
            .setView(box)
            .setPositiveButton(
                "立即下载",
                (d, w) -> {
                  installTriggeredForCurrentDownload = false;
                  UpdateService.startDownload(activity, m, raw);
                  showProgressDialog();
                })
            .setNegativeButton("稍后", null)
            .create();
    promptDialog.show();
    styleButtons(promptDialog, ACCENT, MUTED, MUTED);
  }

  private void showReadyDialog(UpdateManifest m, String raw) {
    if (activity.isFinishing()) return;
    dismissQuietly(promptDialog);

    LinearLayout box = new LinearLayout(activity);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(14), dp(22), dp(6));
    box.addView(focusableItem("新版本 v" + m.versionName() + " 已下载并校验通过。", INK, true));
    if (!m.notes().isBlank()) {
      TextView notes = focusableItem("更新内容：" + m.notes().trim(), MUTED, false);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
      lp.topMargin = dp(8);
      box.addView(notes, lp);
    }

    promptDialog =
        new AlertDialog.Builder(activity)
            .setTitle("安装新版本 v" + m.versionName())
            .setView(box)
            .setPositiveButton("立即安装", (d, w) -> install())
            .setNeutralButton(
                "重新下载",
                (d, w) -> {
                  File apk = new File(activity.getFilesDir(), "updates/update.apk");
                  if (apk.exists()) apk.delete();
                  installTriggeredForCurrentDownload = false;
                  UpdateService.startDownload(activity, m, raw);
                  showProgressDialog();
                })
            .setNegativeButton("稍后", null)
            .create();
    promptDialog.show();
    styleButtons(promptDialog, ACCENT, INK, MUTED);
  }

  private void showFailedDialog(UpdateService.Snapshot s) {
    if (activity.isFinishing()) return;
    AlertDialog.Builder b =
        new AlertDialog.Builder(activity)
            .setTitle("更新下载失败")
            .setMessage(s.message().isEmpty() ? "网络连接中断，是否重试？" : s.message())
            .setNegativeButton("关闭", null);
    if (s.manifest() != null) {
      b.setPositiveButton(
          "重试下载",
          (d, w) -> {
            installTriggeredForCurrentDownload = false;
            UpdateService.startDownload(activity, s.manifest(), s.rawManifest());
            showProgressDialog();
          });
    }
    AlertDialog d = b.create();
    d.show();
    styleButtons(d, ACCENT, MUTED, MUTED);
  }

  private void showProgressDialog() {
    if (activity.isFinishing()) return;
    if (progressDialog != null && progressDialog.isShowing()) {
      updateProgressViews(UpdateService.snapshot());
      return;
    }

    UpdateService.Snapshot s = UpdateService.snapshot();
    String verTitle =
        s.manifest() != null ? "正在下载更新 v" + s.manifest().versionName() : "正在下载更新";

    LinearLayout box = new LinearLayout(activity);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(16), dp(22), dp(8));

    progressBar =
        new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
    progressBar.setMax(1000);
    progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
    progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFFE6E4DF));
    progressBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    box.addView(progressBar, new LinearLayout.LayoutParams(-1, dp(8)));

    progressLine = focusableItem("下载进度：准备中…", INK, false);
    progressLine.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-1, -2);
    pLp.topMargin = dp(14);
    box.addView(progressLine, pLp);

    speedLine = focusableItem("下载速度：计算中…", MUTED, false);
    speedLine.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
    LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
    sLp.topMargin = dp(8);
    box.addView(speedLine, sLp);

    progressDialog =
        new AlertDialog.Builder(activity)
            .setTitle(verTitle)
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("后台下载", (d, w) -> progressDialog = null)
            .setNegativeButton(
                "取消下载",
                (d, w) -> {
                  progressDialog = null;
                  UpdateService.cancelDownload(activity);
                  toast("已取消更新下载");
                })
            .create();
    progressDialog.setCanceledOnTouchOutside(false);
    progressDialog.show();
    styleButtons(progressDialog, INK, MUTED, DANGER);
    updateProgressViews(s);
  }

  private void updateProgressViews(UpdateService.Snapshot s) {
    if (progressBar == null || progressLine == null || speedLine == null) return;
    if (s.state() == UpdateService.State.VERIFYING) {
      progressBar.setProgress(1000);
      progressLine.setText("下载进度：100%（" + Protocol.formatBytesSize(s.totalBytes()) + "）");
      speedLine.setText("当前状态：正在校验安装包签名…");
      return;
    }
    long total = s.totalBytes();
    long done = Math.max(0, s.bytesDone());
    int permille = total > 0 ? (int) Math.min(1000L, done * 1000L / total) : 0;
    progressBar.setProgress(permille);

    String pctText =
        total > 0
            ? String.format(
                Locale.ROOT,
                "%.1f%%（%s / %s）",
                Math.min(100d, done * 100d / total),
                Protocol.formatBytesSize(done),
                Protocol.formatBytesSize(total))
            : Protocol.formatBytesSize(done);
    progressLine.setText("下载进度：" + pctText);
    speedLine.setText("下载速度：" + Protocol.formatSpeed(s.speedBytesPerSec()));
  }

  private void install() {
    if (!activity.getPackageManager().canRequestPackageInstalls()) {
      waitingInstall = true;
      explainInstallPermission();
      return;
    }
    new Thread(
            () -> {
              try {
                String raw =
                    activity.getSharedPreferences("updater", 0).getString("readyManifest", "");
                UpdateManifest m = UpdateManifest.parse(raw);
                File apk = new File(activity.getFilesDir(), "updates/update.apk");
                UpdateTransfer.verify(apk, m.size(), m.sha256());
                UpdateService.verifyPackage(activity, apk, m);
                Uri uri =
                    androidx.core.content.FileProvider.getUriForFile(
                        activity, activity.getPackageName() + ".updates", apk);
                activity.runOnUiThread(
                    () -> {
                      try {
                        Intent install =
                            new Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, "application/vnd.android.package-archive")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        activity.startActivity(install);
                      } catch (Exception e) {
                        toast("无法打开系统安装器");
                      }
                    });
              } catch (Exception e) {
                activity.runOnUiThread(
                    () -> {
                      toast("安装包校验未通过，请重新下载");
                      UpdateService.Snapshot cur = UpdateService.snapshot();
                      if (cur.manifest() != null) {
                        showAskDownloadDialog(cur.manifest(), cur.rawManifest());
                      }
                    });
              }
            },
            "bunny-update-verify")
        .start();
  }

  private TextView focusableItem(String text, int color, boolean bold) {
    TextView tv = new TextView(activity);
    tv.setText(text);
    tv.setTextSize(15);
    tv.setTextColor(color);
    tv.setTypeface(bold ? MEDIUM : Typeface.DEFAULT);
    tv.setLineSpacing(dp(4), 1f);
    tv.setFocusable(true);
    return tv;
  }

  private static void styleButtons(AlertDialog d, int pos, int neu, int neg) {
    if (d.getButton(AlertDialog.BUTTON_POSITIVE) != null)
      d.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(pos);
    if (d.getButton(AlertDialog.BUTTON_NEUTRAL) != null)
      d.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(neu);
    if (d.getButton(AlertDialog.BUTTON_NEGATIVE) != null)
      d.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(neg);
  }

  private static void dismissQuietly(Dialog d) {
    if (d != null && d.isShowing()) {
      try {
        d.dismiss();
      } catch (Exception ignored) {
      }
    }
  }

  private int dp(int v) {
    return Math.round(v * activity.getResources().getDisplayMetrics().density);
  }

  private void toast(String text) {
    if (!activity.isFinishing()) Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
  }
}
