package net.bunnyu.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.*;
import org.json.*;

/**
 * Thread-safe store for "Recently Played" albums and per-chapter resume positions. Backward
 * compatible with legacy {"id","name"} entries stored in "library" SharedPreferences.
 */
public final class PlaybackHistory {
  public static final long MIN_RESUME_MS = 2_000L;
  public static final long FINISH_TAIL_MS = 4_000L;
  private static final int MAX_ALBUMS = 30;
  private static final int MAX_CHAPTERS = 300;

  public record AlbumRecord(
      long albumId,
      String albumTitle,
      long chapterId,
      String chapterTitle,
      long positionMs,
      long durationMs,
      long updatedAtMs) {
    public long resumePositionMs() {
      return computeResumePositionMs(positionMs, durationMs);
    }

    public String progressText() {
      if (chapterId <= 0) return "";
      long resume = resumePositionMs();
      if (resume > 0) {
        return durationMs > 0
            ? formatTimeMs(resume) + " / " + formatTimeMs(durationMs)
            : "已听 " + formatTimeMs(resume);
      }
      if (durationMs > 0 && positionMs >= Math.max(MIN_RESUME_MS, durationMs - FINISH_TAIL_MS)) {
        return "已听完";
      }
      return "";
    }
  }

  public record ChapterProgress(long positionMs, long durationMs, long updatedAtMs) {}

  private static volatile PlaybackHistory instance;
  private final SharedPreferences prefs;

  private PlaybackHistory(Context context) {
    this.prefs = context.getApplicationContext().getSharedPreferences("library", 0);
  }

  public static PlaybackHistory get(Context context) {
    if (instance == null) {
      synchronized (PlaybackHistory.class) {
        if (instance == null) {
          instance = new PlaybackHistory(context);
        }
      }
    }
    return instance;
  }

  public static long computeResumePositionMs(long savedPositionMs, long durationMs) {
    if (savedPositionMs < MIN_RESUME_MS) return 0L;
    if (durationMs > 10_000L && savedPositionMs >= durationMs - FINISH_TAIL_MS) return 0L;
    if (durationMs > 0L && savedPositionMs > durationMs) return 0L;
    return savedPositionMs;
  }

  public static String formatTimeMs(long ms) {
    long totalSec = Math.max(0L, ms) / 1000L;
    long mins = totalSec / 60L;
    long secs = totalSec % 60L;
    return mins >= 60L
        ? String.format(Locale.ROOT, "%d:%02d:%02d", mins / 60L, mins % 60L, secs)
        : String.format(Locale.ROOT, "%d:%02d", mins, secs);
  }

  public synchronized List<AlbumRecord> listAlbums() {
    return parseAlbums(prefs.getString("history", "[]"));
  }

  public synchronized long getChapterResumeMs(long chapterId, long fallbackDurationMs) {
    if (chapterId <= 0) return 0L;
    Map<Long, ChapterProgress> map = parseChapterProgress(prefs.getString("chapterProgress", "{}"));
    ChapterProgress cp = map.get(chapterId);
    if (cp != null) {
      long dur = cp.durationMs() > 0 ? cp.durationMs() : fallbackDurationMs;
      return computeResumePositionMs(cp.positionMs(), dur);
    }
    for (AlbumRecord r : listAlbums()) {
      if (r.chapterId() == chapterId) {
        long dur = r.durationMs() > 0 ? r.durationMs() : fallbackDurationMs;
        return computeResumePositionMs(r.positionMs(), dur);
      }
    }
    return 0L;
  }

  public synchronized void saveProgress(
      long albumId,
      String albumTitle,
      long chapterId,
      String chapterTitle,
      long positionMs,
      long durationMs) {
    long now = System.currentTimeMillis();
    long cleanPos = Math.max(0L, positionMs);
    long cleanDur = Math.max(0L, durationMs);
    SharedPreferences.Editor editor = prefs.edit();

    if (albumId > 0) {
      List<AlbumRecord> existing = parseAlbums(prefs.getString("history", "[]"));
      AlbumRecord prev = null;
      for (AlbumRecord r : existing) {
        if (r.albumId() == albumId) {
          prev = r;
          break;
        }
      }
      String resolvedAlbumTitle =
          (albumTitle != null && !albumTitle.isBlank())
              ? albumTitle.trim()
              : (prev != null ? prev.albumTitle() : "");
      long resolvedChapterId = chapterId > 0 ? chapterId : (prev != null ? prev.chapterId() : 0L);
      String resolvedChapterTitle =
          (chapterTitle != null && !chapterTitle.isBlank())
              ? chapterTitle.trim()
              : (prev != null && prev.chapterId() == resolvedChapterId ? prev.chapterTitle() : "");
      if (cleanDur <= 0 && prev != null && prev.chapterId() == resolvedChapterId) {
        cleanDur = prev.durationMs();
      }

      List<AlbumRecord> updated = new ArrayList<>(MAX_ALBUMS);
      updated.add(
          new AlbumRecord(
              albumId,
              resolvedAlbumTitle,
              resolvedChapterId,
              resolvedChapterTitle,
              cleanPos,
              cleanDur,
              now));
      for (AlbumRecord r : existing) {
        if (r.albumId() != albumId && updated.size() < MAX_ALBUMS) {
          updated.add(r);
        }
      }
      editor.putString("history", serializeAlbums(updated));
    }

    if (chapterId > 0) {
      Map<Long, ChapterProgress> map =
          parseChapterProgress(prefs.getString("chapterProgress", "{}"));
      ChapterProgress prevCp = map.get(chapterId);
      if (cleanDur <= 0 && prevCp != null) {
        cleanDur = prevCp.durationMs();
      }
      if (cleanDur > 10_000L && cleanPos >= cleanDur - FINISH_TAIL_MS) {
        map.remove(chapterId);
      } else if (cleanPos >= MIN_RESUME_MS) {
        map.put(chapterId, new ChapterProgress(cleanPos, cleanDur, now));
        trimChapters(map);
      }
      editor.putString("chapterProgress", serializeChapterProgress(map));
    }

    editor.apply();
  }

  public synchronized void markChapterFinished(
      long albumId, String albumTitle, long chapterId, String chapterTitle, long durationMs) {
    long cleanDur = Math.max(0L, durationMs);
    long finalPos = cleanDur > 0 ? cleanDur : MIN_RESUME_MS;
    SharedPreferences.Editor editor = prefs.edit();

    if (chapterId > 0) {
      Map<Long, ChapterProgress> map =
          parseChapterProgress(prefs.getString("chapterProgress", "{}"));
      ChapterProgress prevCp = map.remove(chapterId);
      if (cleanDur <= 0 && prevCp != null && prevCp.durationMs() > 0) {
        cleanDur = prevCp.durationMs();
        finalPos = cleanDur;
      }
      editor.putString("chapterProgress", serializeChapterProgress(map));
    }

    if (albumId > 0) {
      List<AlbumRecord> existing = parseAlbums(prefs.getString("history", "[]"));
      AlbumRecord prev = null;
      for (AlbumRecord r : existing) {
        if (r.albumId() == albumId) {
          prev = r;
          break;
        }
      }
      String resolvedAlbumTitle =
          (albumTitle != null && !albumTitle.isBlank())
              ? albumTitle.trim()
              : (prev != null ? prev.albumTitle() : "");
      String resolvedChapterTitle =
          (chapterTitle != null && !chapterTitle.isBlank())
              ? chapterTitle.trim()
              : (prev != null && prev.chapterId() == chapterId ? prev.chapterTitle() : "");
      if (cleanDur <= 0 && prev != null && prev.chapterId() == chapterId && prev.durationMs() > 0) {
        cleanDur = prev.durationMs();
        finalPos = cleanDur;
      }

      List<AlbumRecord> updated = new ArrayList<>(MAX_ALBUMS);
      updated.add(
          new AlbumRecord(
              albumId,
              resolvedAlbumTitle,
              chapterId,
              resolvedChapterTitle,
              finalPos,
              cleanDur,
              System.currentTimeMillis()));
      for (AlbumRecord r : existing) {
        if (r.albumId() != albumId && updated.size() < MAX_ALBUMS) {
          updated.add(r);
        }
      }
      editor.putString("history", serializeAlbums(updated));
    }

    editor.apply();
  }

  static List<AlbumRecord> parseAlbums(String rawJson) {
    List<AlbumRecord> list = new ArrayList<>();
    if (rawJson == null || rawJson.isEmpty()) return list;
    try {
      JSONArray a = new JSONArray(rawJson);
      Set<Long> seen = new HashSet<>();
      for (int i = 0; i < a.length(); i++) {
        JSONObject o = a.optJSONObject(i);
        if (o == null) continue;
        long id = Protocol.number(o, "id", "albumId", "album_id");
        String title = Protocol.text(o, "name", "title");
        if (id > 0 && !title.isEmpty() && seen.add(id)) {
          list.add(
              new AlbumRecord(
                  id,
                  title,
                  o.optLong("chapterId", 0L),
                  o.optString("chapterName", ""),
                  Math.max(0L, o.optLong("positionMs", 0L)),
                  Math.max(0L, o.optLong("durationMs", 0L)),
                  Math.max(0L, o.optLong("updatedAt", 0L))));
        }
      }
    } catch (Exception ignored) {
    }
    return list;
  }

  static String serializeAlbums(List<AlbumRecord> records) {
    JSONArray a = new JSONArray();
    for (AlbumRecord r : records) {
      try {
        a.put(
            new JSONObject()
                .put("id", String.valueOf(r.albumId()))
                .put("name", r.albumTitle())
                .put("chapterId", r.chapterId())
                .put("chapterName", r.chapterTitle())
                .put("positionMs", r.positionMs())
                .put("durationMs", r.durationMs())
                .put("updatedAt", r.updatedAtMs()));
      } catch (JSONException ignored) {
      }
    }
    return a.toString();
  }

  static Map<Long, ChapterProgress> parseChapterProgress(String rawJson) {
    Map<Long, ChapterProgress> map = new LinkedHashMap<>();
    if (rawJson == null || rawJson.isEmpty()) return map;
    try {
      JSONObject o = new JSONObject(rawJson);
      Iterator<String> keys = o.keys();
      while (keys.hasNext()) {
        String k = keys.next();
        try {
          long cid = Long.parseLong(k);
          JSONObject v = o.optJSONObject(k);
          if (cid > 0 && v != null) {
            map.put(
                cid,
                new ChapterProgress(
                    Math.max(0L, v.optLong("pos", 0L)),
                    Math.max(0L, v.optLong("dur", 0L)),
                    Math.max(0L, v.optLong("ts", 0L))));
          }
        } catch (NumberFormatException ignored) {
        }
      }
    } catch (Exception ignored) {
    }
    return map;
  }

  static String serializeChapterProgress(Map<Long, ChapterProgress> map) {
    JSONObject o = new JSONObject();
    for (Map.Entry<Long, ChapterProgress> e : map.entrySet()) {
      try {
        ChapterProgress cp = e.getValue();
        o.put(
            String.valueOf(e.getKey()),
            new JSONObject()
                .put("pos", cp.positionMs())
                .put("dur", cp.durationMs())
                .put("ts", cp.updatedAtMs()));
      } catch (JSONException ignored) {
      }
    }
    return o.toString();
  }

  private static void trimChapters(Map<Long, ChapterProgress> map) {
    if (map.size() <= MAX_CHAPTERS) return;
    List<Map.Entry<Long, ChapterProgress>> entries = new ArrayList<>(map.entrySet());
    entries.sort(Comparator.comparingLong(e -> e.getValue().updatedAtMs()));
    int removeCount = entries.size() - MAX_CHAPTERS;
    for (int i = 0; i < removeCount; i++) {
      map.remove(entries.get(i).getKey());
    }
  }
}
