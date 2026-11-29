package net.bunnyu.android;

import static org.junit.Assert.*;

import android.content.*;
import androidx.media3.common.*;
import androidx.media3.session.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.*;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class PlaybackInstrumentedTest {
  @Test
  public void servicePlaysClipsAndHonorsSleepTimerWithoutActivity() throws Exception {
    var instrumentation = InstrumentationRegistry.getInstrumentation();
    Context context = instrumentation.getTargetContext();
    File audio = new File(context.getCacheDir(), "playback-test.wav");
    // Ten seconds of PCM silence: deterministic local media, no external account/network needed.
    int samples = 80000;
    ByteBuffer wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
    wav.put("RIFF".getBytes())
        .putInt(36 + samples * 2)
        .put("WAVEfmt ".getBytes())
        .putInt(16)
        .putShort((short) 1)
        .putShort((short) 1)
        .putInt(8000)
        .putInt(16000)
        .putShort((short) 2)
        .putShort((short) 16)
        .put("data".getBytes())
        .putInt(samples * 2);
    try (FileOutputStream out = new FileOutputStream(audio)) {
      out.write(wav.array());
    }
    AtomicReference<com.google.common.util.concurrent.ListenableFuture<MediaController>> future =
        new AtomicReference<>();
    instrumentation.runOnMainSync(
        () ->
            future.set(
                new MediaController.Builder(
                        context,
                        new SessionToken(
                            context, new ComponentName(context, PlaybackService.class)))
                    .buildAsync()));
    MediaController player = future.get().get(10, TimeUnit.SECONDS);
    CountDownLatch ended = new CountDownLatch(1);
    AtomicReference<PlaybackException> failure = new AtomicReference<>();
    AtomicLong duration = new AtomicLong();
    try {
      instrumentation.runOnMainSync(
          () -> {
            player.addListener(
                new Player.Listener() {
                  @Override
                  public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY) duration.set(player.getDuration());
                    if (state == Player.STATE_ENDED) ended.countDown();
                  }

                  @Override
                  public void onPlayerError(PlaybackException e) {
                    failure.set(e);
                    ended.countDown();
                  }
                });
            player.setMediaItem(
                new MediaItem.Builder()
                    .setUri(android.net.Uri.fromFile(audio))
                    .setClippingConfiguration(
                        new MediaItem.ClippingConfiguration.Builder()
                            .setEndPositionMs(1000)
                            .build())
                    .build());
            player.prepare();
            player.play();
          });
      assertTrue("Clipped media must end", ended.await(15, TimeUnit.SECONDS));
      assertNull(failure.get());
      assertTrue(
          "Trial timeline must be <= 1 second", duration.get() > 0 && duration.get() <= 1000);
      CountDownLatch started = new CountDownLatch(1), paused = new CountDownLatch(1);
      instrumentation.runOnMainSync(
          () -> {
            player.addListener(
                new Player.Listener() {
                  @Override
                  public void onIsPlayingChanged(boolean playing) {
                    if (playing) started.countDown();
                    else if (started.getCount() == 0) paused.countDown();
                  }
                });
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(audio)));
            player.prepare();
            player.play();
          });
      assertTrue("Background playback starts", started.await(10, TimeUnit.SECONDS));
      context
          .getSharedPreferences("settings", 0)
          .edit()
          .putLong("sleepEnd", System.currentTimeMillis() + 1000)
          .commit();
      assertTrue("Service timer pauses without activity", paused.await(5, TimeUnit.SECONDS));
    } finally {
      instrumentation.runOnMainSync(
          () -> {
            player.stop();
            player.clearMediaItems();
            player.release();
          });
      context.getSharedPreferences("settings", 0).edit().remove("sleepEnd").commit();
      audio.delete();
    }
  }

  @Test
  public void keystorePersistsAndClearsCredentials() throws Exception {
    Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    SessionStore store = new SessionStore(context);
    try {
      store.save(new Protocol.Session(42, "instrumentation-test-token", "测试账号"));
      assertEquals(42, store.load().id());
      String raw = context.getSharedPreferences("auth", 0).getString("session", "");
      assertFalse(raw.contains("instrumentation-test-token"));
      store.clear();
      assertNull(store.load());
    } finally {
      store.clear();
    }
  }
}
