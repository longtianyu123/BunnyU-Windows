package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;
import java.io.File;

final class UpdateUi {
  static final int NOTIFICATION_PERMISSION = 401, INSTALL_PERMISSION = 402;
  private final Activity activity;
  private boolean waitingInstall;
  private String prompted = "";

  UpdateUi(Activity activity) {
    this.activity = activity;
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
    } else {
      explainInstallPermission();
    }
  }

  void explainInstallPermission() {
    if (activity.getPackageManager().canRequestPackageInstalls()) return;
    new AlertDialog.Builder(activity)
        .setTitle("允许安装更新")
        .setMessage("用于安装自动下载的新版本。")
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

  boolean hasReadyUpdate() {
    String raw = activity.getSharedPreferences("updater", 0).getString("readyManifest", "");
    if (raw.isEmpty()) return false;
    try {
      return UpdateManifest.parse(raw).versionCode() > UpdateService.installed(activity);
    } catch (Exception e) {
      return false;
    }
  }

  void maybePrompt() {
    String raw = activity.getSharedPreferences("updater", 0).getString("readyManifest", "");
    if (raw.isEmpty() || raw.equals(prompted) || activity.isFinishing()) return;
    prompted = raw;
    try {
      UpdateManifest m = UpdateManifest.parse(raw);
      if (m.versionCode() <= UpdateService.installed(activity)) return;
      new AlertDialog.Builder(activity)
          .setTitle("发现新版本 " + m.versionName())
          .setMessage(m.notes())
          .setPositiveButton("安装", (d, w) -> install())
          .setNegativeButton("稍后", null)
          .show();
    } catch (Exception ignored) {
    }
  }

  void checkOrInstall(Runnable onStateChanged) {
    if (hasReadyUpdate()) {
      install();
      return;
    }
    UpdateService.checkQuietly(
        activity,
        () ->
            activity.runOnUiThread(
                () -> {
                  if (activity.isFinishing()) return;
                  if (onStateChanged != null) onStateChanged.run();
                  if (hasReadyUpdate()) {
                    maybePrompt();
                  } else {
                    String status =
                        activity
                            .getSharedPreferences("updater", 0)
                            .getString("status", "当前已是最新版本");
                    toast(status);
                  }
                }));
  }

  private void install() {
    if (!activity.getPackageManager().canRequestPackageInstalls()) {
      waitingInstall = true;
      explainInstallPermission();
      return;
    }
    // Recheck bytes and APK signer immediately before handing the file to the installer.
    new Thread(
            () -> {
              try {
                UpdateManifest m =
                    UpdateManifest.parse(
                        activity.getSharedPreferences("updater", 0).getString("readyManifest", ""));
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
                activity.runOnUiThread(() -> toast("安装包校验未通过，正在重新获取"));
                UpdateService.start(activity);
              }
            },
            "bunny-update-verify")
        .start();
  }

  private void toast(String text) {
    if (!activity.isFinishing()) Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
  }
}
