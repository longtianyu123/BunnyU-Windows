package net.bunnyu.android;

import static org.junit.Assert.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.*;

public class DownloadEngineTest {
  private ServerSocket server;
  private ExecutorService executor;
  private Path tempRoot;

  @Before
  public void setup() throws Exception {
    tempRoot = Files.createTempDirectory("bunny-dl-test");
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    executor = Executors.newCachedThreadPool();
  }

  @After
  public void cleanup() throws Exception {
    server.close();
    executor.shutdownNow();
  }

  @Test
  public void concurrentQueueDownloadsSkipsExistingAndFiresCompletion() throws Exception {
    AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
    byte[] mp3Payload = new byte[4096];
    mp3Payload[0] = 'I';
    mp3Payload[1] = 'D';
    mp3Payload[2] = '3';

    executor.submit(
        () -> {
          while (!server.isClosed()) {
            try {
              Socket s = server.accept();
              executor.submit(
                  () -> {
                    int cur = active.incrementAndGet();
                    peak.accumulateAndGet(cur, Math::max);
                    try (s) {
                      BufferedReader r =
                          new BufferedReader(
                              new InputStreamReader(
                                  s.getInputStream(), StandardCharsets.US_ASCII));
                      while (true) {
                        String line = r.readLine();
                        if (line == null || line.isEmpty()) break;
                      }
                      Thread.sleep(60);
                      OutputStream out = s.getOutputStream();
                      out.write(
                          ("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: "
                                  + mp3Payload.length
                                  + "\r\nConnection: close\r\n\r\n")
                              .getBytes(StandardCharsets.US_ASCII));
                      out.write(mp3Payload);
                      out.flush();
                    } catch (Exception ignored) {
                    } finally {
                      active.decrementAndGet();
                    }
                  });
            } catch (IOException e) {
              break;
            }
          }
        });

    String url = "http://127.0.0.1:" + server.getLocalPort() + "/ep.mp3";
    CountDownLatch batchDone = new CountDownLatch(1);
    File historyFile = tempRoot.resolve("downloads.json").toFile();
    File cacheDir = tempRoot.resolve("cache").toFile();
    File destDir = tempRoot.resolve("music").toFile();

    DownloadEngine engine =
        new DownloadEngine(historyFile, cacheDir, 3, batchDone::countDown);
    try {
      DownloadEngine.FileStorageTarget target = new DownloadEngine.FileStorageTarget(destDir);
      int count =
          engine.enqueue(
              101,
              "测试专辑:第一季",
              List.of(
                  new DownloadEngine.ChapterTask(1, "第一集", url),
                  new DownloadEngine.ChapterTask(2, "第二集", url),
                  new DownloadEngine.ChapterTask(3, "第三集", url)),
              target);
      assertEquals(3, count);
      assertTrue("Batch must complete", batchDone.await(10, TimeUnit.SECONDS));
      assertTrue("Concurrency=3 should run multiple tasks in parallel", peak.get() >= 2);

      List<DownloadEngine.Record> snap = engine.snapshot();
      assertEquals(3, snap.size());
      for (DownloadEngine.Record r : snap) {
        assertEquals(DownloadEngine.State.COMPLETED, r.state());
      }
      assertTrue(new File(new File(destDir, "测试专辑_第一季"), "第一集.mp3").exists());

      // Second enqueue of same chapter should skip existing file
      CountDownLatch secondDone = new CountDownLatch(1);
      DownloadEngine engine2 =
          new DownloadEngine(historyFile, cacheDir, 1, secondDone::countDown);
      try {
        engine2.enqueue(
            101,
            "测试专辑:第一季",
            List.of(new DownloadEngine.ChapterTask(1, "第一集", url)),
            target);
        assertTrue(secondDone.await(5, TimeUnit.SECONDS));
        assertEquals("已存在，跳过", engine2.snapshot().get(0).message());
      } finally {
        engine2.shutdown();
      }
    } finally {
      engine.shutdown();
    }
  }
}
