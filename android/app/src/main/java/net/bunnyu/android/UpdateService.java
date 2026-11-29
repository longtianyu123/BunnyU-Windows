package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class UpdateService extends Service {
  private static final String CHANNEL = "bunnyu_updates";
  private static final int NOTIFICATION = 200;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final AtomicBoolean running = new AtomicBoolean();
  private long lastProgress;

  public static void start(Context context) {
    context.startForegroundService(new Intent(context, UpdateService.class));
  }

  public static long installed(Context context) throws PackageManager.NameNotFoundException {
    PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
    return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
  }

  private Notification notification(String text, int progress) {
    Intent open = new Intent(this, MainActivity.class).putExtra("showUpdates", true);
    PendingIntent pending =
        PendingIntent.getActivity(
            this, 200, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder b =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(net.bunnyu.android.R.drawable.ic_bunny)
            .setContentTitle("兔U软件更新")
            .setContentText(text)
            .setContentIntent(pending)
            .setOnlyAlertOnce(true)
            .setOngoing(progress >= 0);
    if (progress >= 0) b.setProgress(100, progress, false);
    return b.build();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    NotificationManager manager = getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel(CHANNEL, "软件更新", NotificationManager.IMPORTANCE_LOW));
    if (Build.VERSION.SDK_INT >= 29)
      startForeground(
          NOTIFICATION, notification("正在检查更新", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    else startForeground(NOTIFICATION, notification("正在检查更新", 0));
    if (running.compareAndSet(false, true))
      worker.submit(
          () -> {
            try {
              check();
            } catch (Exception e) {
              state("检查或下载失败，可在我的 → 软件更新重试：" + e.getMessage());
            } finally {
              running.set(false);
              stopForeground(STOP_FOREGROUND_REMOVE);
              stopSelf();
            }
          });
    return START_NOT_STICKY;
  }

  private void state(String value) {
    getSharedPreferences("updater", 0).edit().putString("status", value).apply();
  }

  private void check() throws Exception {
    state("正在通过代理检查更新…");
    UpdateManifest release = null;
    String raw = null;
    Exception failure = null;
    for (String url : UpdateManifest.channels(UpdateManifest.CHANNEL)) {
      try {
        String json = UpdateTransfer.manifest(url + "?t=" + System.currentTimeMillis());
        UpdateManifest candidate = UpdateManifest.parse(json);
        release = candidate;
        raw = json;
        break;
      } catch (Exception e) {
        failure = e;
      }
    }
    if (release == null) throw new IOException("代理及直连通道均不可用", failure);
    if (release.versionCode() <= installed(this)) {
      state("已是最新版本 " + release.versionName());
      getSharedPreferences("updater", 0).edit().remove("readyManifest").apply();
      return;
    }
    File directory = new File(getFilesDir(), "updates");
    if (!directory.exists() && !directory.mkdirs()) throw new IOException("无法建立更新目录");
    File apk = new File(directory, "update.apk");
    try {
      UpdateTransfer.verify(apk, release.size(), release.sha256());
      verifyPackage(this, apk, release);
      ready(raw, release);
      return;
    } catch (Exception ignored) {
    }
    File part = new File(directory, "update.apk.part");
    final UpdateManifest expected = release;
    for (String url : UpdateManifest.channels(release.apkUrl())) {
      try {
        state("发现 " + release.versionName() + "，正在自动下载（最多 8 线程）…");
        int threads =
            UpdateTransfer.download(
                url,
                part,
                release.size(),
                release.sha256(),
                done -> {
                  synchronized (this) {
                    long time = SystemClock.elapsedRealtime();
                    if (time - lastProgress < 500 && done < expected.size()) return;
                    lastProgress = time;
                    int percent = (int) (done * 100 / expected.size());
                    state("正在下载 " + expected.versionName() + "：" + percent + "%");
                    getSystemService(NotificationManager.class)
                        .notify(
                            NOTIFICATION, notification("正在下载 " + expected.versionName(), percent));
                  }
                });
        verifyPackage(this, part, release);
        if (apk.exists() && !apk.delete()) throw new IOException("无法替换旧更新文件");
        if (!part.renameTo(apk)) throw new IOException("无法保存更新文件");
        getSharedPreferences("updater", 0).edit().putInt("lastThreads", threads).apply();
        ready(raw, release);
        return;
      } catch (Exception e) {
        failure = e;
        if (part.exists()) part.delete();
      }
    }
    throw new IOException("所有下载通道均失败，请稍后重试", failure);
  }

  private void ready(String raw, UpdateManifest release) {
    getSharedPreferences("updater", 0)
        .edit()
        .putString("readyManifest", raw)
        .putString("status", "新版 " + release.versionName() + " 已下载并验证，等待系统安装确认")
        .apply();
    getSystemService(NotificationManager.class)
        .notify(201, notification("新版 " + release.versionName() + " 已就绪，点击安装", -1));
  }

  static void verifyPackage(Context context, File apk, UpdateManifest release) throws Exception {
    PackageManager pm = context.getPackageManager();
    int flags =
        Build.VERSION.SDK_INT >= 28
            ? PackageManager.GET_SIGNING_CERTIFICATES
            : PackageManager.GET_SIGNATURES;
    PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags),
        current = pm.getPackageInfo(context.getPackageName(), flags);
    if (candidate == null
        || !context.getPackageName().equals(candidate.packageName)
        || !release.versionName().equals(candidate.versionName))
      throw new SecurityException("APK 包名或版本不匹配");
    long version =
        Build.VERSION.SDK_INT >= 28 ? candidate.getLongVersionCode() : candidate.versionCode;
    if (version != release.versionCode() || version <= installed(context))
      throw new SecurityException("APK 版本无效或不是新版");
    android.content.pm.Signature[] own =
        Build.VERSION.SDK_INT >= 28
            ? current.signingInfo.getApkContentsSigners()
            : current.signatures;
    android.content.pm.Signature[] remote =
        Build.VERSION.SDK_INT >= 28
            ? candidate.signingInfo.getApkContentsSigners()
            : candidate.signatures;
    if (own == null
        || remote == null
        || own.length == 0
        || !new HashSet<>(Arrays.asList(own)).equals(new HashSet<>(Arrays.asList(remote))))
      throw new SecurityException("APK 发布签名与当前应用不一致");
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onTimeout(int startId, int fgsType) {
    worker.shutdownNow();
    state("系统已暂停更新下载，请下次启动重试");
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onDestroy() {
    worker.shutdownNow();
    super.onDestroy();
  }
}
