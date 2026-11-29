package net.bunnyu.android;

import android.app.PendingIntent;
import android.content.Intent;
import androidx.media3.common.*;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.*;

public final class PlaybackService extends MediaSessionService {
  private MediaSession session;
  private final android.os.Handler handler =
      new android.os.Handler(android.os.Looper.getMainLooper());
  private final Runnable sleepTimer =
      new Runnable() {
        public void run() {
          long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
          if (end > 0 && System.currentTimeMillis() >= end) {
            if (session != null) session.getPlayer().pause();
            getSharedPreferences("settings", 0).edit().remove("sleepEnd").apply();
          }
          handler.postDelayed(this, 1000);
        }
      };

  @Override
  @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
  public void onCreate() {
    super.onCreate();
    ExoPlayer player = new ExoPlayer.Builder(this).build();
    player.setAudioAttributes(
        new AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build(),
        true);
    player.setHandleAudioBecomingNoisy(true);
    player.setWakeMode(C.WAKE_MODE_LOCAL);
    int savedVol = new AppSettings(this).load().volume();
    player.setVolume(savedVol / 100f);

    PendingIntent open =
        PendingIntent.getActivity(
            this,
            0,
            new Intent(this, MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    session =
        new MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(
                new MediaSession.Callback() {
                  @Override
                  public MediaSession.ConnectionResult onConnect(
                      MediaSession session, MediaSession.ControllerInfo controller) {
                    if (controller.getUid() != android.os.Process.myUid()
                        && !controller.isTrusted()) return MediaSession.ConnectionResult.reject();
                    return MediaSession.Callback.super.onConnect(session, controller);
                  }
                })
            .build();
    handler.post(sleepTimer);
  }

  @Override
  public MediaSession onGetSession(MediaSession.ControllerInfo info) {
    return session;
  }

  @Override
  public void onDestroy() {
    handler.removeCallbacksAndMessages(null);
    if (session != null) {
      session.getPlayer().release();
      session.release();
    }
    super.onDestroy();
  }
}
