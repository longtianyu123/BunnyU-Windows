package net.bunnyu.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;

/** Port of BunnyU.Core DownloadSettings / UserPreferences. */
public final class AppSettings {
  private static final String PREFS = "preferences";

  public record Values(
      String downloadTreeUri,
      boolean downloadCompleteSound,
      int volumeStepPercent,
      int concurrentDownloads,
      boolean autoCheckUpdates,
      Protocol.PlaybackQuality playbackQuality,
      Protocol.DownloadQuality downloadQuality,
      int volume) {}

  private final Context context;

  public AppSettings(Context context) {
    this.context = context.getApplicationContext();
  }

  public Values load() {
    SharedPreferences p = context.getSharedPreferences(PREFS, 0);
    String tree = p.getString("downloadTreeUri", "");
    boolean sound = p.getBoolean("downloadCompleteSound", false);
    int step = clamp(p.getInt("volumeStepPercent", 5), 1, 100);
    int concurrent = clamp(p.getInt("concurrentDownloads", 1), 1, 5);
    boolean autoUpdate = p.getBoolean("autoCheckUpdates", true);
    Protocol.PlaybackQuality playQ =
        Protocol.PlaybackQuality.fromOrdinal(p.getInt("playbackQuality", 0));
    Protocol.DownloadQuality dlQ =
        Protocol.DownloadQuality.fromOrdinal(p.getInt("downloadQuality", 0));
    int vol = clamp(p.getInt("volume", 100), 0, 100);
    return new Values(tree, sound, step, concurrent, autoUpdate, playQ, dlQ, vol);
  }

  public void save(Values v) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putString("downloadTreeUri", v.downloadTreeUri() == null ? "" : v.downloadTreeUri())
        .putBoolean("downloadCompleteSound", v.downloadCompleteSound())
        .putInt("volumeStepPercent", clamp(v.volumeStepPercent(), 1, 100))
        .putInt("concurrentDownloads", clamp(v.concurrentDownloads(), 1, 5))
        .putBoolean("autoCheckUpdates", v.autoCheckUpdates())
        .putInt("playbackQuality", v.playbackQuality().ordinal())
        .putInt("downloadQuality", v.downloadQuality().ordinal())
        .putInt("volume", clamp(v.volume(), 0, 100))
        .apply();
  }

  public void saveVolume(int volume) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putInt("volume", clamp(volume, 0, 100))
        .apply();
  }

  public void saveDownloadTreeUri(String uri) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putString("downloadTreeUri", uri == null ? "" : uri)
        .apply();
  }

  public void saveDownloadQuality(Protocol.DownloadQuality quality) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putInt("downloadQuality", quality.ordinal())
        .apply();
  }

  public void savePlaybackQuality(Protocol.PlaybackQuality quality) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putInt("playbackQuality", quality.ordinal())
        .putBoolean("playbackQualityCustomized", true)
        .apply();
  }

  public boolean isPlaybackQualityCustomized() {
    return context.getSharedPreferences(PREFS, 0).getBoolean("playbackQualityCustomized", false);
  }

  public Protocol.PlaybackQuality effectivePlaybackQuality(Protocol.Session session) {
    if (isPlaybackQualityCustomized()) {
      return load().playbackQuality();
    }
    return Protocol.defaultPlaybackQuality(session);
  }

  public int pageSize() {
    return clamp(context.getSharedPreferences(PREFS, 0).getInt("pageSize", 50), 10, 100);
  }

  public void savePageSize(int size) {
    context
        .getSharedPreferences(PREFS, 0)
        .edit()
        .putInt("pageSize", clamp(size, 10, 100))
        .apply();
  }

  public static String readableLocation(String treeUri) {
    if (treeUri == null || treeUri.isEmpty()) return "未设置（首次下载时选择）";
    try {
      String id = DocumentsContract.getTreeDocumentId(Uri.parse(treeUri));
      if (id.startsWith("primary:")) {
        String sub = id.substring("primary:".length());
        return sub.isEmpty() ? "内部存储根目录" : "内部存储/" + sub;
      }
      return id;
    } catch (Exception e) {
      return "已选择文件夹";
    }
  }

  public static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }
}
