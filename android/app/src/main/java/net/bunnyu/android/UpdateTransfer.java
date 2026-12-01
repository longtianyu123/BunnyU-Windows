package net.bunnyu.android;

import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.LongConsumer;

/** Strict HTTP byte ranges, bounded fallback, and final hash verification. */
public final class UpdateTransfer {
  static HttpURLConnection connect(String url, String range) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(10000);
    c.setReadTimeout(20000);
    c.setRequestProperty("User-Agent", "BunnyUAndroid-Updater/1");
    c.setRequestProperty("Accept-Encoding", "identity");
    c.setRequestProperty("Cache-Control", "no-cache");
    if (range != null) c.setRequestProperty("Range", range);
    return c;
  }

  public static String manifest(String url) throws IOException {
    HttpURLConnection c = connect(url, null);
    try {
      if (c.getResponseCode() != 200) throw new IOException("更新通道 HTTP " + c.getResponseCode());
      try (InputStream in = c.getInputStream();
          ByteArrayOutputStream out = new ByteArrayOutputStream()) {
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) != -1) {
          if (out.size() + n > 262144) throw new IOException("更新清单过大");
          out.write(b, 0, n);
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
      }
    } finally {
      c.disconnect();
    }
  }

  public static int download(String url, File target, long size, String sha, LongConsumer progress)
      throws Exception {
    boolean ranges = false;
    HttpURLConnection probe = connect(url, "bytes=0-0");
    try {
      ranges =
          probe.getResponseCode() == 206
              && ("bytes 0-0/" + size).equals(probe.getHeaderField("Content-Range"));
    } finally {
      probe.disconnect();
    }
    int threads = ranges ? (int) Math.min(16, Math.max(1, size / (256 * 1024))) : 1;
    if (threads > 1) {
      try {
        parallel(url, target, size, threads, progress);
        verify(target, size, sha);
        return threads;
      } catch (Exception error) {
        if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
          if (error instanceof InterruptedException) Thread.currentThread().interrupt();
          throw error;
        }
        progress.accept(0);
      }
    }
    sequential(url, target, size, progress);
    verify(target, size, sha);
    return 1;
  }

  private static void parallel(
      String url, File target, long size, int threads, LongConsumer progress) throws Exception {
    try (RandomAccessFile file = new RandomAccessFile(target, "rw")) {
      file.setLength(size);
    }
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> jobs = new ArrayList<>();
    List<HttpURLConnection> active = new CopyOnWriteArrayList<>();
    AtomicLong done = new AtomicLong();
    AtomicBoolean cancelled = new AtomicBoolean();
    try {
      for (int i = 0; i < threads; i++) {
        final long first = size * i / threads, last = size * (i + 1) / threads - 1;
        jobs.add(
            pool.submit(
                () -> {
                  HttpURLConnection c = null;
                  try {
                    c = connect(url, "bytes=" + first + "-" + last);
                    active.add(c);
                    if (c.getResponseCode() != 206
                        || !("bytes " + first + "-" + last + "/" + size)
                            .equals(c.getHeaderField("Content-Range")))
                      throw new IOException("服务器不支持准确分段");
                    try (InputStream in = c.getInputStream();
                        RandomAccessFile out = new RandomAccessFile(target, "rw")) {
                      out.seek(first);
                      byte[] b = new byte[65536];
                      long read = 0;
                      int n;
                      long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
                      while ((n = in.read(b)) != -1) {
                        if (cancelled.get()
                            || Thread.currentThread().isInterrupted()
                            || System.nanoTime() > deadline) throw new IOException("分段下载已取消或超时");
                        if (read + n > last - first + 1) throw new IOException("分段长度异常");
                        out.write(b, 0, n);
                        read += n;
                        progress.accept(done.addAndGet(n));
                      }
                      if (read != last - first + 1) throw new IOException("分段数据不完整");
                    }
                    return null;
                  } finally {
                    if (c != null) {
                      active.remove(c);
                      c.disconnect();
                    }
                  }
                }));
      }
      for (Future<?> job : jobs) job.get(4, TimeUnit.MINUTES);
    } finally {
      cancelled.set(true);
      for (Future<?> f : jobs) f.cancel(true);
      for (HttpURLConnection c : active) c.disconnect();
      pool.shutdownNow();
      if (!pool.awaitTermination(25, TimeUnit.SECONDS)) throw new IOException("下载线程未能安全结束");
    }
  }

  private static void sequential(String url, File target, long size, LongConsumer progress)
      throws Exception {
    HttpURLConnection c = connect(url, null);
    try {
      if (c.getResponseCode() != 200) throw new IOException("安装包下载 HTTP " + c.getResponseCode());
      try (InputStream in = c.getInputStream();
          FileOutputStream out = new FileOutputStream(target)) {
        byte[] b = new byte[65536];
        long total = 0;
        int n;
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
        while ((n = in.read(b)) != -1) {
          if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline)
            throw new IOException("下载已取消或超时");
          total += n;
          if (total > size) throw new IOException("安装包长度异常");
          out.write(b, 0, n);
          progress.accept(total);
        }
        if (total != size) throw new IOException("安装包未完整下载");
      }
    } finally {
      c.disconnect();
    }
  }

  public static void verify(File file, long size, String sha) throws Exception {
    if (file.length() != size) throw new SecurityException("安装包长度校验失败");
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new FileInputStream(file)) {
      byte[] b = new byte[65536];
      int n;
      while ((n = in.read(b)) != -1) digest.update(b, 0, n);
    }
    StringBuilder hex = new StringBuilder();
    for (byte value : digest.digest())
      hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
    if (!hex.toString().equals(sha)) throw new SecurityException("安装包 SHA-256 校验失败");
  }

  /** Sliding-window download speed calculator (~1.8s window) for smooth live speed display. */
  static final class SpeedTracker {
    private record Sample(long timeMs, long bytes) {}

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private long lastSpeed = 0;

    synchronized long onProgress(long nowMs, long doneBytes) {
      if (doneBytes <= 0 || (!samples.isEmpty() && doneBytes < samples.peekLast().bytes())) {
        samples.clear();
        samples.addLast(new Sample(nowMs, Math.max(0, doneBytes)));
        lastSpeed = 0;
        return 0;
      }
      if (samples.isEmpty()) {
        samples.addLast(new Sample(nowMs, doneBytes));
        return 0;
      }
      samples.addLast(new Sample(nowMs, doneBytes));
      while (samples.size() > 2 && nowMs - samples.peekFirst().timeMs() > 1800L) {
        samples.removeFirst();
      }
      Sample base = samples.peekFirst();
      long dtMs = nowMs - base.timeMs();
      long dBytes = doneBytes - base.bytes();
      if (dtMs < 60 || dBytes <= 0) {
        return lastSpeed;
      }
      lastSpeed = dBytes * 1000L / dtMs;
      return lastSpeed;
    }
  }
}
