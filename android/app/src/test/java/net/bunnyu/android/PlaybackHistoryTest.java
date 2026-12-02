package net.bunnyu.android;

import static org.junit.Assert.*;

import java.util.*;
import org.junit.Test;

public class PlaybackHistoryTest {
  @Test
  public void legacyHistoryEntriesParseCleanlyAndUpgradeWithChapterProgress() {
    String legacyJson = "[{\"id\":\"1241\",\"name\":\"挽凤 全一季\"}]";
    List<PlaybackHistory.AlbumRecord> parsed = PlaybackHistory.parseAlbums(legacyJson);
    assertEquals(1, parsed.size());
    assertEquals(1241L, parsed.get(0).albumId());
    assertEquals("挽凤 全一季", parsed.get(0).albumTitle());
    assertEquals(0L, parsed.get(0).chapterId());
    assertEquals("", parsed.get(0).progressText());

    PlaybackHistory.AlbumRecord enriched =
        new PlaybackHistory.AlbumRecord(
            1241L, "挽凤 全一季", 8016L, "挽凤·第二集", 332_000L, 651_000L, 1_796_000_000_000L);
    assertEquals(332_000L, enriched.resumePositionMs());
    assertEquals("5:32 / 10:51", enriched.progressText());

    String serialized = PlaybackHistory.serializeAlbums(List.of(enriched));
    List<PlaybackHistory.AlbumRecord> roundTrip = PlaybackHistory.parseAlbums(serialized);
    assertEquals(1, roundTrip.size());
    assertEquals(8016L, roundTrip.get(0).chapterId());
    assertEquals("挽凤·第二集", roundTrip.get(0).chapterTitle());
    assertEquals(332_000L, roundTrip.get(0).resumePositionMs());
  }

  @Test
  public void resumeThresholdsIgnoreStartNoiseAndCompletedTail() {
    // Under 2 seconds -> start from 0
    assertEquals(0L, PlaybackHistory.computeResumePositionMs(1_500L, 600_000L));
    // Mid-chapter -> exact resume position
    assertEquals(185_000L, PlaybackHistory.computeResumePositionMs(185_000L, 600_000L));
    // Within last 4 seconds of episode -> treated as finished (start from 0 next time)
    assertEquals(0L, PlaybackHistory.computeResumePositionMs(597_000L, 600_000L));

    PlaybackHistory.AlbumRecord finished =
        new PlaybackHistory.AlbumRecord(
            1296L, "黄金岛 全一季", 9002L, "黄金岛·第二集", 600_000L, 600_000L, 1_796_000_000_000L);
    assertEquals(0L, finished.resumePositionMs());
    assertEquals("已听完", finished.progressText());
  }

  @Test
  public void chapterProgressMapRoundTripsCleanly() {
    Map<Long, PlaybackHistory.ChapterProgress> map = new LinkedHashMap<>();
    map.put(8016L, new PlaybackHistory.ChapterProgress(123_456L, 651_000L, 999L));
    String json = PlaybackHistory.serializeChapterProgress(map);
    Map<Long, PlaybackHistory.ChapterProgress> restored =
        PlaybackHistory.parseChapterProgress(json);
    assertEquals(123_456L, restored.get(8016L).positionMs());
    assertEquals(651_000L, restored.get(8016L).durationMs());
  }
}
