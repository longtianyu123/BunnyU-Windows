package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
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
    new AlertDialog.Builder(activity)
        .setTitle("首次使用设置")
        .setMessage("兔U需要通知权限，用于显示播放、下载和更新状态。自动下载新版后，还需要允许本应用安装更新。无需通讯录、麦克风、定位或所有文件权限。")
        .setPositiveButton(
            "开始设置",
            (d, w) -> {
              settings.edit().putBoolean("permissionsExplained", true).apply();
              if (Build.VERSION.SDK_INT >= 33
                  && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                      != PackageManager.PERMISSION_GRANTED)
                activity.requestPermissions(
                    new String[] {android.Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION);
              else explainInstallPermission();
            })
        .setNegativeButton(
            "稍后设置", (d, w) -> settings.edit().putBoolean("permissionsExplained", true).apply())
        .show();
  }

  void explainInstallPermission() {
    if (activity.getPackageManager().canRequestPackageInstalls()) return;
    new AlertDialog.Builder(activity)
        .setTitle("允许安装兔U更新")
        .setMessage("请在系统页面开启“允许来自此来源的应用”。此权限只用于安装已验证的兔U新版，每次安装仍由系统请你确认。")
        .setPositiveButton("前往设置", (d, w) -> openInstallSettings())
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
      showError("系统未提供此设置页，请在系统设置中允许兔U安装未知应用。");
    }
  }

  void returnedFromSettings() {
    if (waitingInstall) {
      waitingInstall = false;
      if (activity.getPackageManager().canRequestPackageInstalls()) install();
      else showError("尚未允许安装，下载的新版已保留，可稍后再安装。");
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
          .setTitle("新版已下载：" + m.versionName())
          .setMessage(m.notes() + "\n\n安装包已校验。点击安装后请完成系统确认。")
          .setPositiveButton("安装新版", (d, w) -> install())
          .setNegativeButton("稍后", null)
          .show();
    } catch (Exception e) {
      showError("更新信息校验失败，请重新检查更新。");
    }
  }

  void show() {
    var prefs = activity.getSharedPreferences("updater", 0);
    AlertDialog.Builder dialog =
        new AlertDialog.Builder(activity)
            .setTitle("软件更新")
            .setMessage(
                prefs.getString("status", "每次启动自动检查，发现新版后自动下载。")
                    + "\n\n代理优先，最多 8 线程；签名与 SHA-256 双重校验。")
            .setNegativeButton("关闭", null)
            .setNeutralButton("重新检查", (d, w) -> UpdateService.start(activity));
    if (!prefs.getString("readyManifest", "").isEmpty())
      dialog.setPositiveButton("安装新版", (d, w) -> install());
    dialog.show();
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
                        showError("无法打开系统安装器，请检查安装权限。");
                      }
                    });
              } catch (Exception e) {
                activity.runOnUiThread(() -> showError("无法安装：" + e.getMessage()));
              }
            },
            "bunny-update-verify")
        .start();
  }

  private void showError(String text) {
    if (!activity.isFinishing())
      new AlertDialog.Builder(activity)
          .setTitle("软件更新")
          .setMessage(text)
          .setPositiveButton("知道了", null)
          .show();
  }
}
