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
  public enum State {
    IDLE,
    CHECKING,
    AVAILABLE,
    DOWNLOADING,
    VERIFYING,
    READY,
    FAILED
  }

  public record Snapshot(
      State state,
      UpdateManifest manifest,
      String rawManifest,
      long bytesDone,
      long totalBytes,
      long speedBytesPerSec,
      String message) {
    public int percent() {
      if (totalBytes <= 0) return 0;
      return (int) Math.max(0, Math.min(100, bytesDone * 100L / totalBytes));
    }
  }

  private static final String CHANNEL = "bunnyu_updates";
  private static final int NOTIFICATION = 200;
  private static final AtomicBoolean CHECKING = new AtomicBoolean();
  private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean();
  private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static volatile Snapshot snapshot =
      new Snapshot(State.IDLE, null, "", 0, 0, 0, "");
  private static volatile Future<?> activeDownloadFuture;

  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final AtomicBoolean running = new AtomicBoolean();
  private long lastProgressTimeMs;

  public static Snapshot snapshot() {
    return snapshot;
  }

  public static void addListener(Runnable listener) {
    if (listener != null && !LISTENERS.contains(listener)) LISTENERS.add(listener);
  }

  public static void removeListener(Runnable listener) {
    LISTENERS.remove(listener);
  }

  private static void publish(Snapshot next) {
    snapshot = next;
    MAIN.post(
        () -> {
          for (Runnable r : LISTENERS) r.run();
        });
  }

  /**
   * Checks update manifest without downloading automatically; publishes AVAILABLE (or READY if APK
   * is already verified on disk) so UI can prompt the user first.
   */
  public static void checkQuietly(Context context, Runnable onFinished) {
    Context app = context.getApplicationContext();
    Snapshot cur = snapshot;
    if (cur.state() == State.DOWNLOADING || cur.state() == State.VERIFYING) {
      if (onFinished != null) MAIN.post(onFinished);
      return;
    }
    if (!CHECKING.compareAndSet(false, true)) {
      if (onFinished != null) MAIN.post(onFinished);
      return;
    }
    Executors.newSingleThreadExecutor()
        .execute(
            () -> {
              try {
                UpdateManifest release = null;
                String raw = "";
                for (String url : UpdateManifest.channels(UpdateManifest.CHANNEL)) {
                  try {
                    String json =
                        UpdateTransfer.manifest(url + "?t=" + System.currentTimeMillis());
                    release = UpdateManifest.parse(json);
                    raw = json;
                    break;
                  } catch (Exception ignored) {
                  }
                }
                if (release != null) {
                  if (release.versionCode() > installed(app)) {
                    File apk = new File(app.getFilesDir(), "updates/update.apk");
                    boolean alreadyReady = false;
                    if (apk.exists()) {
                      try {
                        UpdateTransfer.verify(apk, release.size(), release.sha256());
                        verifyPackage(app, apk, release);
                        alreadyReady = true;
                      } catch (Exception ignored) {
                      }
                    }
                    if (alreadyReady) {
                      app.getSharedPreferences("updater", 0)
                          .edit()
                          .putString("availableManifest", raw)
                          .putString("readyManifest", raw)
                          .putString("status", "新版本 v" + release.versionName() + " 已就绪")
                          .apply();
                      publish(
                          new Snapshot(
                              State.READY,
                              release,
                              raw,
                              release.size(),
                              release.size(),
                              0,
                              "新版本 v" + release.versionName() + " 已下载完成"));
                    } else {
                      app.getSharedPreferences("updater", 0)
                          .edit()
                          .putString("availableManifest", raw)
                          .remove("readyManifest")
                          .putString("status", "发现新版本 v" + release.versionName())
                          .apply();
                      publish(
                          new Snapshot(
                              State.AVAILABLE,
                              release,
                              raw,
                              0,
                              release.size(),
                              0,
                              "发现新版本 v" + release.versionName()));
                    }
                  } else {
                    String msg = "当前已是最新版本 v" + installedName(app);
                    app.getSharedPreferences("updater", 0)
                        .edit()
                        .remove("availableManifest")
                        .remove("readyManifest")
                        .putString("status", msg)
                        .apply();
                    publish(new Snapshot(State.IDLE, null, "", 0, 0, 0, msg));
                  }
                } else {
                  String msg = "检查更新失败，请检查网络后重试";
                  app.getSharedPreferences("updater", 0).edit().putString("status", msg).apply();
                  if (snapshot.manifest() == null) {
                    publish(new Snapshot(State.IDLE, null, "", 0, 0, 0, msg));
                  }
                }
              } catch (Exception ignored) {
              } finally {
                CHECKING.set(false);
                if (onFinished != null) MAIN.post(onFinished);
              }
            });
  }

  public static void startDownload(
      Context context, UpdateManifest manifest, String rawManifest) {
    Context app = context.getApplicationContext();
    Snapshot cur = snapshot;
    if (cur.state() == State.DOWNLOADING || cur.state() == State.VERIFYING) return;
    CANCEL_REQUESTED.set(false);
    app.getSharedPreferences("updater", 0)
        .edit()
        .putString("availableManifest", rawManifest)
        .remove("readyManifest")
        .putString("status", "正在下载 v" + manifest.versionName())
        .apply();
    publish(
        new Snapshot(
            State.DOWNLOADING,
            manifest,
            rawManifest,
            0,
            manifest.size(),
            0,
            "正在连接下载通道…"));
    app.startForegroundService(new Intent(app, UpdateService.class));
  }

  public static void cancelDownload(Context context) {
    CANCEL_REQUESTED.set(true);
    Future<?> f = activeDownloadFuture;
    if (f != null) f.cancel(true);
    Snapshot cur = snapshot;
    if (cur.manifest() != null) {
      publish(
          new Snapshot(
              State.AVAILABLE,
              cur.manifest(),
              cur.rawManifest(),
              0,
              cur.manifest().size(),
              0,
              "已取消下载"));
    } else {
      publish(new Snapshot(State.IDLE, null, "", 0, 0, 0, "已取消下载"));
    }
    context.getApplicationContext().stopService(new Intent(context, UpdateService.class));
  }

  public static long installed(Context context) throws PackageManager.NameNotFoundException {
    PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
    return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
  }

  public static String installedName(Context context) {
    try {
      String v =
          context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
      return v == null ? "" : v;
    } catch (Exception e) {
      return "";
    }
  }

  private Notification notification(String text, int progress) {
    Intent open = new Intent(this, MainActivity.class).putExtra("showUpdates", true);
    PendingIntent pending =
        PendingIntent.getActivity(
            this, 200, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder b =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(net.bunnyu.android.R.drawable.ic_bunny)
            .setContentTitle("兔U更新")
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
          NOTIFICATION,
          notification("正在准备下载更新…", 0),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    else startForeground(NOTIFICATION, notification("正在准备下载更新…", 0));

    if (running.compareAndSet(false, true)) {
      activeDownloadFuture =
          worker.submit(
              () -> {
                try {
                  performDownload();
                } catch (Exception e) {
                  if (!CANCEL_REQUESTED.get() && !Thread.currentThread().isInterrupted()) {
                    Snapshot cur = snapshot;
                    String err = "更新下载失败，请检查网络后重试";
                    saveStatus(err);
                    publish(
                        new Snapshot(
                            State.FAILED,
                            cur.manifest(),
                            cur.rawManifest(),
                            0,
                            cur.totalBytes(),
                            0,
                            err));
                  }
                } finally {
                  activeDownloadFuture = null;
                  running.set(false);
                  stopForeground(STOP_FOREGROUND_REMOVE);
                  stopSelf();
                }
              });
    }
    return START_NOT_STICKY;
  }

  private void saveStatus(String value) {
    getSharedPreferences("updater", 0).edit().putString("status", value).apply();
  }

  private void performDownload() throws Exception {
    String raw = getSharedPreferences("updater", 0).getString("availableManifest", "");
    UpdateManifest release = null;
    if (!raw.isEmpty()) {
      try {
        release = UpdateManifest.parse(raw);
      } catch (Exception ignored) {
      }
    }
    if (release == null) {
      for (String url : UpdateManifest.channels(UpdateManifest.CHANNEL)) {
        try {
          String json = UpdateTransfer.manifest(url + "?t=" + System.currentTimeMillis());
          release = UpdateManifest.parse(json);
          raw = json;
          break;
        } catch (Exception ignored) {
        }
      }
    }
    if (release == null) throw new IOException("更新通道暂不可用");
    if (release.versionCode() <= installed(this)) {
      String msg = "当前已是最新版本 v" + installedName(this);
      saveStatus(msg);
      getSharedPreferences("updater", 0)
          .edit()
          .remove("availableManifest")
          .remove("readyManifest")
          .apply();
      publish(new Snapshot(State.IDLE, null, "", 0, 0, 0, msg));
      return;
    }

    File directory = new File(getFilesDir(), "updates");
    if (!directory.exists() && !directory.mkdirs()) throw new IOException("无法建立更新目录");
    File apk = new File(directory, "update.apk");
    File part = new File(directory, "update.apk.part");

    final UpdateManifest expected = release;
    final String expectedRaw = raw;
    Exception failure = null;

    for (String url : UpdateManifest.channels(release.apkUrl())) {
      if (CANCEL_REQUESTED.get() || Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("已取消");
      }
      UpdateTransfer.SpeedTracker tracker = new UpdateTransfer.SpeedTracker();
      lastProgressTimeMs = 0;
      try {
        tracker.onProgress(SystemClock.elapsedRealtime(), 0);
        publish(
            new Snapshot(
                State.DOWNLOADING, expected, expectedRaw, 0, expected.size(), 0, ""));
        int threads =
            UpdateTransfer.download(
                url,
                part,
                release.size(),
                release.sha256(),
                done -> {
                  synchronized (this) {
                    long now = SystemClock.elapsedRealtime();
                    long speed = tracker.onProgress(now, done);
                    if (now - lastProgressTimeMs < 200 && done < expected.size()) return;
                    lastProgressTimeMs = now;
                    int percent =
                        expected.size() > 0 ? (int) (done * 100L / expected.size()) : 0;
                    String notifText =
                        "正在下载 v"
                            + expected.versionName()
                            + " · "
                            + percent
                            + "%"
                            + (speed > 0 ? "（" + Protocol.formatSpeed(speed) + "）" : "");
                    saveStatus(notifText);
                    publish(
                        new Snapshot(
                            State.DOWNLOADING,
                            expected,
                            expectedRaw,
                            done,
                            expected.size(),
                            speed,
                            ""));
                    getSystemService(NotificationManager.class)
                        .notify(NOTIFICATION, notification(notifText, percent));
                  }
                });

        publish(
            new Snapshot(
                State.VERIFYING,
                expected,
                expectedRaw,
                expected.size(),
                expected.size(),
                0,
                "正在校验安装包签名…"));
        verifyPackage(this, part, release);
        if (apk.exists() && !apk.delete()) throw new IOException("无法替换旧更新文件");
        if (!part.renameTo(apk)) throw new IOException("无法保存更新文件");
        getSharedPreferences("updater", 0).edit().putInt("lastThreads", threads).apply();
        markReady(expectedRaw, release);
        return;
      } catch (Exception e) {
        failure = e;
        if (part.exists()) part.delete();
        if (CANCEL_REQUESTED.get()
            || e instanceof InterruptedException
            || Thread.currentThread().isInterrupted()) {
          throw e;
        }
      }
    }
    throw new IOException("下载更新失败", failure);
  }

  private void markReady(String raw, UpdateManifest release) {
    getSharedPreferences("updater", 0)
        .edit()
        .putString("availableManifest", raw)
        .putString("readyManifest", raw)
        .putString("status", "新版本 v" + release.versionName() + " 已就绪")
        .apply();
    publish(
        new Snapshot(
            State.READY,
            release,
            raw,
            release.size(),
            release.size(),
            0,
            "新版本 v" + release.versionName() + " 已就绪"));
    getSystemService(NotificationManager.class)
        .notify(201, notification("新版本 v" + release.versionName() + " 下载完成，点击安装", -1));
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
    saveStatus("更新下载已暂停");
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onDestroy() {
    worker.shutdownNow();
    super.onDestroy();
  }
}
