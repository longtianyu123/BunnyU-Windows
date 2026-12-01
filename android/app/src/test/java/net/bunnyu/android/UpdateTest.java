package net.bunnyu.android;

import static org.junit.Assert.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.junit.*;

public class UpdateTest {
  private ServerSocket server;
  private ExecutorService executor;
  private byte[] bytes;
  private String hash;
  private File target;
  private final AtomicInteger ranged = new AtomicInteger();
  private final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();

  @Before
  public void setup() throws Exception {
    bytes = new byte[2 * 1024 * 1024];
    new Random(42).nextBytes(bytes);
    StringBuilder hex = new StringBuilder();
    for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes))
      hex.append(String.format("%02x", b & 255));
    hash = hex.toString();
    target = Files.createTempFile("bunny-update-test", ".apk").toFile();
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    executor = Executors.newCachedThreadPool();
  }

  @After
  public void cleanup() throws Exception {
    server.close();
    executor.shutdownNow();
    target.delete();
  }

  private String endpoint(String mode) {
    executor.submit(()->{while(!server.isClosed()){try{Socket socket=server.accept();executor.submit(()->{
          int count = active.incrementAndGet();
          peak.accumulateAndGet(count, Math::max);
          try (socket) {
            BufferedReader reader=new BufferedReader(new InputStreamReader(socket.getInputStream(),java.nio.charset.StandardCharsets.US_ASCII));
            String line,range=null;while((line=reader.readLine())!=null&&!line.isEmpty())if(line.toLowerCase(Locale.ROOT).startsWith("range:"))range=line.substring(6).trim();
            OutputStream out=socket.getOutputStream();
            if (range != null && !mode.equals("ignore")) {
              ranged.incrementAndGet();
              String[] fields = range.substring(6).split("-");
              int first = Integer.parseInt(fields[0]), last = Integer.parseInt(fields[1]);
              String content = "bytes " + first + "-" + last + "/" + bytes.length;
              if (mode.equals("bad-range") && last > 0) content = "bytes 0-0/" + bytes.length;
              out.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\nContent-Range: "+content+"\r\nContent-Length: "+(last-first+1)+"\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
              if (last > 0)
                try {
                  Thread.sleep(25);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              out.write(bytes, first, last - first + 1);
            } else {
              out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: "+bytes.length+"\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
              out.write(bytes);
            }
          } catch(IOException ignored) {} finally {
            active.decrementAndGet();
          }
        });}catch(IOException e){break;}}});
    return "http://127.0.0.1:" + server.getLocalPort() + "/apk";
  }

  @Test
  public void eightParallelRangesReassembleExactBytes() throws Exception {
    int threads = UpdateTransfer.download(endpoint("range"), target, bytes.length, hash, n -> {});
    assertEquals(8, threads);
    assertEquals(9, ranged.get());
    assertTrue(peak.get() > 1);
    assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
  }

  @Test
  public void noRangeSupportFallsBackToSequential() throws Exception {
    assertEquals(
        1, UpdateTransfer.download(endpoint("ignore"), target, bytes.length, hash, n -> {}));
    assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
  }

  @Test
  public void malformedPartialResponseFallsBackSafely() throws Exception {
    assertEquals(
        1, UpdateTransfer.download(endpoint("bad-range"), target, bytes.length, hash, n -> {}));
    assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
  }

  @Test
  public void hashMismatchBlocksInstall() throws Exception {
    String url = endpoint("range");
    assertThrows(
        SecurityException.class,
        () -> UpdateTransfer.download(url, target, bytes.length, "0".repeat(64), n -> {}));
  }

  private String signed(KeyPair pair) throws Exception {
    JSONObject o =
        new JSONObject()
            .put("versionCode", 2)
            .put("versionName", "0.1.1")
            .put("packageName", "net.bunnyu.android")
            .put(
                "apkUrl",
                "https://github.com/longtianyu123/BunnyU-Windows/releases/download/android-v0.1.1/BunnyU-Android-0.1.1.apk")
            .put("size", bytes.length)
            .put("sha256", hash)
            .put("notes", "test");
    String payload =
        String.join(
            "\n",
            "2",
            "0.1.1",
            "net.bunnyu.android",
            o.getString("apkUrl"),
            Integer.toString(bytes.length),
            hash,
            "test");
    Signature signer = Signature.getInstance("SHA256withECDSA");
    signer.initSign(pair.getPrivate());
    signer.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    o.put("signature", Base64.getEncoder().encodeToString(signer.sign()));
    return o.toString();
  }

  private KeyPair keys() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(256);
    return g.generateKeyPair();
  }

  @Test
  public void acceptsAuthenticManifest() throws Exception {
    KeyPair k = keys();
    assertEquals(
        2,
        UpdateManifest.parse(
                signed(k), Base64.getEncoder().encodeToString(k.getPublic().getEncoded()))
            .versionCode());
  }

  @Test
  public void rejectsProxyTampering() throws Exception {
    KeyPair k = keys();
    String text = signed(k).replace("test", "altered");
    assertThrows(
        SecurityException.class,
        () ->
            UpdateManifest.parse(
                text, Base64.getEncoder().encodeToString(k.getPublic().getEncoded())));
  }

  @Test
  public void rejectsUntrustedSigningKey() throws Exception {
    assertThrows(
        SecurityException.class,
        () ->
            UpdateManifest.parse(
                signed(keys()),
                Base64.getEncoder().encodeToString(keys().getPublic().getEncoded())));
  }

  @Test
  public void speedTrackerComputesSlidingWindowRateAndResetsCleanly() {
    UpdateTransfer.SpeedTracker tracker = new UpdateTransfer.SpeedTracker();
    assertEquals(0, tracker.onProgress(1000, 0));
    assertEquals(2 * 1024 * 1024L, tracker.onProgress(1500, 1024 * 1024L));
    assertEquals(2 * 1024 * 1024L, tracker.onProgress(2000, 2 * 1024 * 1024L));
    // Fallback reset to 0 clears previous samples
    assertEquals(0, tracker.onProgress(2200, 0));
    assertEquals(512 * 1024L, tracker.onProgress(3200, 512 * 1024L));
  }
}
