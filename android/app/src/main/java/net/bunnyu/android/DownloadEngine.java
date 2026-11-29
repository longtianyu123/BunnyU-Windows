package net.bunnyu.android;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/**
 * Port of BunnyU.Core DownloadHistory + ChapterDownloader + BunnyU.WinForms DownloadRegistry.
 * Supports 1-5 concurrent downloads, batch cancellation, magic-byte audio verification,
 * SAF custom folder per-album organization, and quiet progress updates.
 */
public final class DownloadEngine {
  public enum State {
    WAITING("等待下载"),
    RUNNING("正在下载"),
    COMPLETED("已完成"),
    FAILED("失败"),
    CANCELED("已取消"),
    INTERRUPTED("已中断");

    public final String label;

    State(String label) {
      this.label = label;
    }
  }

  public record Record(
      String id,
      String batchId,
      long albumId,
      String albumName,
      long chapterId,
      String chapterName,
      String location,
      String fileUri,
      State state,
      long bytes,
      long total,
      String message,
      long updatedAt) {}

  public record SavedAudio(String fileUri, String locationLabel, boolean alreadyExists) {}

  public interface StorageTarget {
    boolean isAvailable();

    String locationLabel(String safeAlbumName);

    SavedAudio findExisting(String safeAlbumName, String fileName);

    SavedAudio commit(String safeAlbumName, String fileName, String ext, File tempFile)
        throws IOException;
  }

  public static final class FileStorageTarget implements StorageTarget {
    private final File rootDir;

    public FileStorageTarget(File rootDir) {
      this.rootDir = rootDir;
    }

    @Override
    public boolean isAvailable() {
      return rootDir != null && (rootDir.exists() || rootDir.mkdirs());
    }

    @Override
    public String locationLabel(String safeAlbumName) {
      return new File(rootDir, safeAlbumName).getAbsolutePath();
    }

    @Override
    public SavedAudio findExisting(String safeAlbumName, String fileName) {
      File f = new File(new File(rootDir, safeAlbumName), fileName);
      if (f.exists() && f.length() > 0) {
        return new SavedAudio(f.toURI().toString(), f.getAbsolutePath(), true);
      }
      return null;
    }

    @Override
    public SavedAudio commit(String safeAlbumName, String fileName, String ext, File tempFile)
        throws IOException {
      File albumDir = new File(rootDir, safeAlbumName);
      java.nio.file.Files.createDirectories(albumDir.toPath());
      File dest = new File(albumDir, fileName);
      if (dest.exists() && dest.length() > 0) {
        return new SavedAudio(dest.toURI().toString(), dest.getAbsolutePath(), true);
      }
      try (InputStream in = new FileInputStream(tempFile);
          OutputStream out = new FileOutputStream(dest)) {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
      }
      return new SavedAudio(dest.toURI().toString(), dest.getAbsolutePath(), false);
    }
  }

  public static final class SafStorageTarget implements StorageTarget {
    private final Context context;
    private final Uri treeUri;

    public SafStorageTarget(Context context, Uri treeUri) {
      this.context = context.getApplicationContext();
      this.treeUri = treeUri;
    }

    @Override
    public boolean isAvailable() {
      try {
        Uri rootDoc =
            DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        try (Cursor c =
            context
                .getContentResolver()
                .query(
                    rootDoc,
                    new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                    null,
                    null,
                    null)) {
          return c != null && c.moveToFirst();
        }
      } catch (Exception e) {
        return false;
      }
    }

    @Override
    public String locationLabel(String safeAlbumName) {
      return AppSettings.readableLocation(treeUri.toString()) + "/" + safeAlbumName;
    }

    private Uri findChild(ContentResolver resolver, Uri parentDocUri, String name, boolean dir) {
      Uri children =
          DocumentsContract.buildChildDocumentsUriUsingTree(
              treeUri, DocumentsContract.getDocumentId(parentDocUri));
      try (Cursor c =
          resolver.query(
              children,
              new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
              },
              null,
              null,
              null)) {
        if (c == null) return null;
        while (c.moveToNext()) {
          String childName = c.getString(1);
          String mime = c.getString(2);
          long size = c.isNull(3) ? 0 : c.getLong(3);
          boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
          if (name.equals(childName) && isDir == dir && (dir || size > 0)) {
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0));
          }
        }
      } catch (Exception ignored) {
      }
      return null;
    }

    @Override
    public synchronized SavedAudio findExisting(String safeAlbumName, String fileName) {
      ContentResolver resolver = context.getContentResolver();
      Uri rootDoc =
          DocumentsContract.buildDocumentUriUsingTree(
              treeUri, DocumentsContract.getTreeDocumentId(treeUri));
      Uri albumDoc = findChild(resolver, rootDoc, safeAlbumName, true);
      if (albumDoc == null) return null;
      Uri existing = findChild(resolver, albumDoc, fileName, false);
      if (existing != null) {
        return new SavedAudio(existing.toString(), locationLabel(safeAlbumName) + "/" + fileName, true);
      }
      return null;
    }

    @Override
    public synchronized SavedAudio commit(
        String safeAlbumName, String fileName, String ext, File tempFile) throws IOException {
      ContentResolver resolver = context.getContentResolver();
      Uri rootDoc =
          DocumentsContract.buildDocumentUriUsingTree(
              treeUri, DocumentsContract.getTreeDocumentId(treeUri));
      Uri albumDoc = findChild(resolver, rootDoc, safeAlbumName, true);
      if (albumDoc == null) {
        albumDoc =
            DocumentsContract.createDocument(
                resolver, rootDoc, DocumentsContract.Document.MIME_TYPE_DIR, safeAlbumName);
      }
      if (albumDoc == null) throw new IOException("无法在所选目录创建专辑文件夹，请重新选择保存位置。");

      Uri existing = findChild(resolver, albumDoc, fileName, false);
      if (existing != null) {
        return new SavedAudio(existing.toString(), locationLabel(safeAlbumName) + "/" + fileName, true);
      }

      Uri created =
          DocumentsContract.createDocument(
              resolver, albumDoc, Protocol.mimeForExtension(ext), fileName);
      if (created == null) throw new IOException("无法创建音频文件，请检查目录写入权限。");

      boolean ok = false;
      try (InputStream in = new FileInputStream(tempFile);
          OutputStream out = resolver.openOutputStream(created, "w")) {
        if (out == null) throw new IOException("无法打开目标文件输出流");
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        out.flush();
        ok = true;
      } finally {
        if (!ok) {
          try {
            DocumentsContract.deleteDocument(resolver, created);
          } catch (Exception ignored) {
          }
        }
      }
      return new SavedAudio(created.toString(), locationLabel(safeAlbumName) + "/" + fileName, false);
    }
  }

  private static final class BatchControl {
    final AtomicBoolean canceled = new AtomicBoolean();
    final List<HttpURLConnection> connections = new CopyOnWriteArrayList<>();
    final List<Thread> workers = new CopyOnWriteArrayList<>();
    int remaining;
    boolean allSucceeded = true;

    BatchControl(int count) {
      this.remaining = count;
    }

    void cancel() {
      canceled.set(true);
      for (HttpURLConnection c : connections) {
        try {
          c.disconnect();
        } catch (Exception ignored) {
        }
      }
      for (Thread t : workers) {
        t.interrupt();
      }
    }
  }

  private record PendingTask(
      String recordId,
      String batchId,
      String safeAlbumName,
      String chapterName,
      String downloadUrl,
      StorageTarget storage,
      BatchControl batch) {}

  private static volatile DownloadEngine instance;

  public static DownloadEngine get(Context context) {
    if (instance == null) {
      synchronized (DownloadEngine.class) {
        if (instance == null) {
          Context app = context.getApplicationContext();
          AppSettings settings = new AppSettings(app);
          instance =
              new DownloadEngine(
                  new File(app.getFilesDir(), "downloads.json"),
                  app.getCacheDir(),
                  settings.load().concurrentDownloads(),
                  () -> {
                    if (settings.load().downloadCompleteSound()) {
                      try {
                        Uri tone =
                            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                        Ringtone r = RingtoneManager.getRingtone(app, tone);
                        if (r != null) r.play();
                      } catch (Exception ignored) {
                      }
                    }
                  });
        }
      }
    }
    return instance;
  }

  private final File historyFile;
  private final File tempDir;
  private final Runnable onBatchCompleted;
  private final List<Record> records = new ArrayList<>();
  private final ArrayDeque<PendingTask> queue = new ArrayDeque<>();
  private final Map<String, BatchControl> batches = new ConcurrentHashMap<>();
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
  private final ExecutorService pool = Executors.newCachedThreadPool();
  private final Object lock = new Object();
  private volatile int concurrency;
  private int activeWorkers = 0;
  private boolean historyReadFailed = false;

  public DownloadEngine(
      File historyFile, File tempDir, int concurrency, Runnable onBatchCompleted) {
    this.historyFile = historyFile;
    this.tempDir = tempDir;
    this.concurrency = AppSettings.clamp(concurrency, 1, 5);
    this.onBatchCompleted = onBatchCompleted;
    loadHistory();
  }

  public void addListener(Runnable listener) {
    listeners.add(listener);
  }

  public void removeListener(Runnable listener) {
    listeners.remove(listener);
  }

  private void notifyListeners() {
    try {
      if (Looper.myLooper() != null) {
        for (Runnable r : listeners) r.run();
        return;
      }
      Looper main = Looper.getMainLooper();
      if (main != null) {
        new Handler(main)
            .post(
                () -> {
                  for (Runnable r : listeners) r.run();
                });
        return;
      }
    } catch (Throwable ignored) {
    }
    for (Runnable r : listeners) r.run();
  }

  public void setConcurrency(int value) {
    synchronized (lock) {
      this.concurrency = AppSettings.clamp(value, 1, 5);
      pumpLocked();
    }
  }

  public List<Record> snapshot() {
    synchronized (lock) {
      return new ArrayList<>(records);
    }
  }

  public int activeCount() {
    synchronized (lock) {
      int n = 0;
      for (Record r : records) {
        if (r.state == State.WAITING || r.state == State.RUNNING) n++;
      }
      return n;
    }
  }

  public boolean canCancel(Record record) {
    return (record.state == State.WAITING || record.state == State.RUNNING)
        && batches.containsKey(record.batchId);
  }

  public void removeRecord(String id) {
    synchronized (lock) {
      for (int i = 0; i < records.size(); i++) {
        Record r = records.get(i);
        if (r.id.equals(id)) {
          if (r.state == State.WAITING || r.state == State.RUNNING) return;
          records.remove(i);
          saveHistoryLocked();
          break;
        }
      }
    }
    notifyListeners();
  }

  public void cancelBatch(String batchId) {
    BatchControl batch = batches.get(batchId);
    if (batch == null) return;
    batch.cancel();
    synchronized (lock) {
      Iterator<PendingTask> it = queue.iterator();
      while (it.hasNext()) {
        PendingTask p = it.next();
        if (p.batchId.equals(batchId)) {
          it.remove();
          updateRecordLocked(p.recordId, State.CANCELED, "已取消，未开始下载。", null, null, 0, -1, true);
          finishOneInBatchLocked(p.batch, false);
        }
      }
    }
    notifyListeners();
  }

  public record ChapterTask(long chapterId, String chapterName, String downloadUrl) {}

  public int enqueue(
      long albumId, String albumName, List<ChapterTask> chapters, StorageTarget storage) {
    if (chapters.isEmpty()) return 0;
    String safeAlbum = Protocol.safeName(albumName);
    String batchId = UUID.randomUUID().toString();
    BatchControl batch = new BatchControl(chapters.size());
    batches.put(batchId, batch);

    long now = System.currentTimeMillis();
    List<Record> added = new ArrayList<>(chapters.size());
    List<PendingTask> tasks = new ArrayList<>(chapters.size());
    for (ChapterTask c : chapters) {
      String id = UUID.randomUUID().toString();
      added.add(
          new Record(
              id,
              batchId,
              albumId,
              albumName,
              c.chapterId,
              c.chapterName,
              storage.locationLabel(safeAlbum),
              "",
              State.WAITING,
              0,
              -1,
              "等待下载",
              now));
      tasks.add(
          new PendingTask(
              id, batchId, safeAlbum, c.chapterName, c.downloadUrl, storage, batch));
    }

    synchronized (lock) {
      records.addAll(0, added);
      saveHistoryLocked();
      for (PendingTask t : tasks) queue.addLast(t);
      pumpLocked();
    }
    notifyListeners();
    return added.size();
  }

  private void pumpLocked() {
    while (activeWorkers < concurrency && !queue.isEmpty()) {
      PendingTask next = queue.removeFirst();
      activeWorkers++;
      pool.execute(() -> runTask(next));
    }
  }

  private void runTask(PendingTask task) {
    Thread currentThread = Thread.currentThread();
    task.batch.workers.add(currentThread);
    File tempFile = null;
    HttpURLConnection conn = null;
    boolean succeeded = false;
    try {
      if (task.batch.canceled.get()) {
        throw new InterruptedIOException();
      }
      synchronized (lock) {
        updateRecordLocked(task.recordId, State.RUNNING, "正在下载", null, null, 0, -1, true);
      }
      notifyListeners();

      java.nio.file.Files.createDirectories(tempDir.toPath());
      tempFile = new File(tempDir, ".bunny-" + UUID.randomUUID().toString().replace("-", "") + ".part");

      conn = (HttpURLConnection) new URL(task.downloadUrl).openConnection();
      conn.setInstanceFollowRedirects(true);
      conn.setConnectTimeout(20000);
      conn.setReadTimeout(30000);
      conn.setRequestProperty("User-Agent", "BunnyUAndroid/0.3");
      task.batch.connections.add(conn);

      int status = conn.getResponseCode();
      if (status < 200 || status >= 300) {
        throw new IOException("下载失败（HTTP " + status + "）");
      }
      String contentType = conn.getContentType();
      if (contentType != null) {
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (lower.contains("html") || lower.contains("json") || lower.contains("mpegurl")) {
          throw new IOException("服务器未返回有效音频文件");
        }
      }
      long expectedTotal = conn.getContentLengthLong();

      String ext;
      long downloaded = 0;
      try (InputStream in = conn.getInputStream()) {
        byte[] header = new byte[512];
        int headLen = 0;
        while (headLen < 512) {
          if (task.batch.canceled.get() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException();
          }
          int n = in.read(header, headLen, 512 - headLen);
          if (n < 0) break;
          headLen += n;
        }
        ext = Protocol.audioExtension(header, headLen);
        String stem = Protocol.stripAudioExtension(task.chapterName);
        String fileName = stem + ext;

        SavedAudio existing = task.storage.findExisting(task.safeAlbumName, fileName);
        if (existing != null) {
          synchronized (lock) {
            updateRecordLocked(
                task.recordId,
                State.COMPLETED,
                "已存在，跳过",
                existing.fileUri,
                existing.locationLabel,
                expectedTotal > 0 ? expectedTotal : headLen,
                expectedTotal > 0 ? expectedTotal : headLen,
                true);
          }
          succeeded = true;
          return;
        }

        try (FileOutputStream out = new FileOutputStream(tempFile)) {
          out.write(header, 0, headLen);
          downloaded = headLen;
          long lastReport = System.currentTimeMillis();
          synchronized (lock) {
            updateRecordLocked(
                task.recordId, State.RUNNING, "正在下载", null, null, downloaded, expectedTotal, false);
          }
          notifyListeners();

          byte[] buf = new byte[65536];
          int n;
          while ((n = in.read(buf)) != -1) {
            if (task.batch.canceled.get() || Thread.currentThread().isInterrupted()) {
              throw new InterruptedIOException();
            }
            out.write(buf, 0, n);
            downloaded += n;
            long now = System.currentTimeMillis();
            if (now - lastReport >= 300) {
              lastReport = now;
              synchronized (lock) {
                updateRecordLocked(
                    task.recordId,
                    State.RUNNING,
                    "正在下载",
                    null,
                    null,
                    downloaded,
                    expectedTotal,
                    false);
              }
              notifyListeners();
            }
          }
          out.flush();
        }
        if (expectedTotal > 0 && downloaded != expectedTotal) {
          throw new IOException("音频下载不完整，请重试");
        }

        if (task.batch.canceled.get() || Thread.currentThread().isInterrupted()) {
          throw new InterruptedIOException();
        }
        SavedAudio saved = task.storage.commit(task.safeAlbumName, fileName, ext, tempFile);
        long finalSize = tempFile.length();
        synchronized (lock) {
          updateRecordLocked(
              task.recordId,
              State.COMPLETED,
              saved.alreadyExists ? "已存在，跳过" : "下载完成",
              saved.fileUri,
              saved.locationLabel,
              finalSize,
              finalSize,
              true);
        }
        succeeded = true;
      }
    } catch (InterruptedIOException e) {
      synchronized (lock) {
        updateRecordLocked(
            task.recordId, State.CANCELED, "已取消，已完成的文件保留。", null, null, -1, -1, true);
      }
    } catch (Exception e) {
      if (task.batch.canceled.get()) {
        synchronized (lock) {
          updateRecordLocked(
              task.recordId, State.CANCELED, "已取消，已完成的文件保留。", null, null, -1, -1, true);
        }
      } else {
        String msg = e.getMessage() == null ? "下载失败" : e.getMessage();
        synchronized (lock) {
          updateRecordLocked(task.recordId, State.FAILED, msg, null, null, -1, -1, true);
        }
      }
    } finally {
      if (conn != null) {
        task.batch.connections.remove(conn);
        conn.disconnect();
      }
      task.batch.workers.remove(currentThread);
      Thread.interrupted(); // clear interrupt status for pooled thread reuse
      if (tempFile != null && tempFile.exists()) {
        tempFile.delete();
      }
      boolean fireComplete = false;
      synchronized (lock) {
        activeWorkers--;
        fireComplete = finishOneInBatchLocked(task.batch, succeeded);
        pumpLocked();
      }
      notifyListeners();
      if (fireComplete && onBatchCompleted != null) {
        onBatchCompleted.run();
      }
    }
  }

  private boolean finishOneInBatchLocked(BatchControl batch, boolean itemSucceeded) {
    if (!itemSucceeded) batch.allSucceeded = false;
    batch.remaining--;
    if (batch.remaining <= 0) {
      batches.values().remove(batch);
      return batch.allSucceeded && !batch.canceled.get();
    }
    return false;
  }

  private void updateRecordLocked(
      String id,
      State state,
      String message,
      String fileUri,
      String location,
      long bytes,
      long total,
      boolean persist) {
    for (int i = 0; i < records.size(); i++) {
      Record prev = records.get(i);
      if (prev.id.equals(id)) {
        records.set(
            i,
            new Record(
                prev.id,
                prev.batchId,
                prev.albumId,
                prev.albumName,
                prev.chapterId,
                prev.chapterName,
                location != null ? location : prev.location,
                fileUri != null ? fileUri : prev.fileUri,
                state,
                bytes >= 0 ? bytes : prev.bytes,
                total >= 0 ? total : prev.total,
                message,
                System.currentTimeMillis()));
        if (persist || prev.state != state) {
          saveHistoryLocked();
        }
        break;
      }
    }
  }

  private void loadHistory() {
    if (!historyFile.exists()) return;
    try {
      String raw = new String(java.nio.file.Files.readAllBytes(historyFile.toPath()), StandardCharsets.UTF_8);
      JSONArray arr = new JSONArray(raw);
      for (int i = 0; i < arr.length(); i++) {
        JSONObject o = arr.getJSONObject(i);
        State st = State.valueOf(o.getString("state"));
        String msg = o.optString("message", "");
        if (st == State.WAITING || st == State.RUNNING) {
          st = State.INTERRUPTED;
          msg = "上次运行未完成，请重新选择章节下载。";
        }
        records.add(
            new Record(
                o.getString("id"),
                o.optString("batchId", ""),
                o.optLong("albumId"),
                o.getString("albumName"),
                o.optLong("chapterId"),
                o.getString("chapterName"),
                o.optString("location", ""),
                o.optString("fileUri", ""),
                st,
                o.optLong("bytes", 0),
                o.optLong("total", -1),
                msg,
                o.optLong("updatedAt", 0)));
      }
    } catch (Exception e) {
      historyReadFailed = true;
    }
  }

  private void saveHistoryLocked() {
    if (historyReadFailed) return;
    File tmp = null;
    try {
      File parent = historyFile.getParentFile();
      if (parent != null && !parent.exists()) parent.mkdirs();
      tmp = new File(historyFile.getAbsolutePath() + "." + UUID.randomUUID() + ".tmp");
      JSONArray arr = new JSONArray();
      for (Record r : records) {
        arr.put(
            new JSONObject()
                .put("id", r.id)
                .put("batchId", r.batchId)
                .put("albumId", r.albumId)
                .put("albumName", r.albumName)
                .put("chapterId", r.chapterId)
                .put("chapterName", r.chapterName)
                .put("location", r.location)
                .put("fileUri", r.fileUri)
                .put("state", r.state.name())
                .put("bytes", r.bytes)
                .put("total", r.total)
                .put("message", r.message)
                .put("updatedAt", r.updatedAt));
      }
      try (FileOutputStream out = new FileOutputStream(tmp)) {
        out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
      if (historyFile.exists()) historyFile.delete();
      tmp.renameTo(historyFile);
    } catch (Exception ignored) {
    } finally {
      if (tmp != null && tmp.exists()) tmp.delete();
    }
  }

  public void shutdown() {
    for (String b : new ArrayList<>(batches.keySet())) {
      cancelBatch(b);
    }
    pool.shutdownNow();
  }
}
