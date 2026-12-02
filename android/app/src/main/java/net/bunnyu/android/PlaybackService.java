package net.bunnyu.android;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import androidx.media3.common.*;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.*;
import java.util.Objects;

public final class PlaybackService extends MediaSessionService {
  private MediaSession session;
  private PlaybackHistory history;
  private int tickCount = 0;
  private final android.os.Handler handler =
      new android.os.Handler(android.os.Looper.getMainLooper());

  private final Runnable serviceTick =
      new Runnable() {
        @Override
        public void run() {
          if (session != null) {
            Player p = session.getPlayer();
            long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
            if (end > 0 && System.currentTimeMillis() >= end) {
              p.pause();
              getSharedPreferences("settings", 0).edit().remove("sleepEnd").apply();
            }
            tickCount++;
            if (tickCount % 2 == 0
                && p.isPlaying()
                && p.getPlaybackState() == Player.STATE_READY) {
              saveLiveProgress(p);
            }
          }
          handler.postDelayed(this, 1000);
        }
      };

  @Override
  @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
  public void onCreate() {
    super.onCreate();
    history = PlaybackHistory.get(this);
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

    player.addListener(
        new Player.Listener() {
          @Override
          public void onIsPlayingChanged(boolean isPlaying) {
            if (!isPlaying && player.getPlaybackState() == Player.STATE_READY) {
              saveLiveProgress(player);
            }
          }

          @Override
          public void onPlaybackStateChanged(int playbackState) {
            if (playbackState == Player.STATE_ENDED) {
              markItemFinished(player.getCurrentMediaItem(), player.getDuration());
            }
          }

          @Override
          public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            if (mediaItem != null
                && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
              saveItemAt(mediaItem, Math.max(0L, player.getCurrentPosition()), 0L);
            }
          }

          @Override
          public void onPositionDiscontinuity(
              Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
            MediaItem oldItem = oldPosition.mediaItem;
            MediaItem newItem = newPosition.mediaItem;
            boolean sameItem =
                oldItem != null
                    && newItem != null
                    && Objects.equals(oldItem.mediaId, newItem.mediaId);

            if (oldItem != null && !sameItem) {
              if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                markItemFinished(oldItem, 0L);
              } else if (oldPosition.positionMs >= PlaybackHistory.MIN_RESUME_MS) {
                saveItemAt(oldItem, oldPosition.positionMs, 0L);
              }
            }
            if (newItem != null && reason == Player.DISCONTINUITY_REASON_SEEK) {
              long liveDur = sameItem ? player.getDuration() : 0L;
              saveItemAt(newItem, Math.max(0L, newPosition.positionMs), liveDur);
            }
          }
        });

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
    handler.post(serviceTick);
  }

  private void saveLiveProgress(Player p) {
    MediaItem item = p.getCurrentMediaItem();
    if (item == null) return;
    saveItemAt(item, p.getCurrentPosition(), p.getDuration());
  }

  private void saveItemAt(MediaItem item, long positionMs, long liveDurationMs) {
    if (history == null || item == null || item.mediaId == null) return;
    if (!item.mediaId.startsWith("chapter:")) return;
    MediaMetadata meta = item.mediaMetadata;
    Bundle ex = meta.extras;
    if (ex == null || ex.getBoolean("trial", false)) return;
    long albumId = ex.getLong("albumId", 0L);
    long chapterId = ex.getLong("chapterId", 0L);
    if (albumId <= 0 || chapterId <= 0) return;
    long fallbackDur = ex.getLong("durationMs", 0L);
    long dur = liveDurationMs > 0 && liveDurationMs != C.TIME_UNSET ? liveDurationMs : fallbackDur;
    String chTitle = meta.title != null ? meta.title.toString() : "";
    String alTitle = meta.artist != null ? meta.artist.toString() : "";
    history.saveProgress(albumId, alTitle, chapterId, chTitle, positionMs, dur);
  }

  private void markItemFinished(MediaItem item, long liveDurationMs) {
    if (history == null || item == null || item.mediaId == null) return;
    if (!item.mediaId.startsWith("chapter:")) return;
    MediaMetadata meta = item.mediaMetadata;
    Bundle ex = meta.extras;
    if (ex == null || ex.getBoolean("trial", false)) return;
    long albumId = ex.getLong("albumId", 0L);
    long chapterId = ex.getLong("chapterId", 0L);
    if (albumId <= 0 || chapterId <= 0) return;
    long fallbackDur = ex.getLong("durationMs", 0L);
    long dur = liveDurationMs > 0 && liveDurationMs != C.TIME_UNSET ? liveDurationMs : fallbackDur;
    String chTitle = meta.title != null ? meta.title.toString() : "";
    String alTitle = meta.artist != null ? meta.artist.toString() : "";
    history.markChapterFinished(albumId, alTitle, chapterId, chTitle, dur);
  }

  @Override
  public MediaSession onGetSession(MediaSession.ControllerInfo info) {
    return session;
  }

  @Override
  public void onTaskRemoved(Intent rootIntent) {
    if (session != null) {
      Player p = session.getPlayer();
      if (p.getPlaybackState() == Player.STATE_READY) {
        saveLiveProgress(p);
      }
    }
    super.onTaskRemoved(rootIntent);
  }

  @Override
  public void onDestroy() {
    handler.removeCallbacksAndMessages(null);
    if (session != null) {
      Player p = session.getPlayer();
      if (p.getPlaybackState() == Player.STATE_READY) {
        saveLiveProgress(p);
      }
      p.release();
      session.release();
    }
    super.onDestroy();
  }
}
