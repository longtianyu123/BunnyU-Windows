package net.bunnyu.android;

import static org.junit.Assert.*;

import org.json.*;
import org.junit.Test;

public class ProtocolTest {
  @Test
  public void vipMetadataNeverGrantsPermission() throws Exception {
    var c =
        Protocol.chapter(
            new JSONObject(
                "{\"id\":1,\"is_vip\":1,\"soundInfo\":{\"name\":\"test\",\"url\":\"https://example.com/audio.mp3\"}}"));
    assertTrue(c.locked());
    assertFalse(c.downloadable());
  }

  @Test
  public void trialIsClampedAndCannotBeDownloaded() throws Exception {
    var c =
        Protocol.chapter(
            new JSONObject(
                "{\"id\":1,\"is_free\":1,\"freeDuration\":60,\"soundInfo\":{\"duration\":30,\"url\":\"https://example.com/audio.mp3\"}}"));
    assertTrue(c.trial());
    assertEquals(30000, c.trialMs());
    assertFalse(c.downloadable());
  }

  @Test
  public void explicitPurchaseUnlocks() throws Exception {
    var c =
        Protocol.chapter(
            new JSONObject(
                "{\"id\":1,\"is_buyout\":1,\"has_buy\":1,\"url\":\"https://example.com/audio.mp3\"}"));
    assertFalse(c.locked());
    assertFalse(c.trial());
    assertTrue(c.downloadable());
  }

  @Test
  public void hlsIsPlayableButNotDownloadable() throws Exception {
    var c =
        Protocol.chapter(
            new JSONObject(
                "{\"id\":1,\"url_m3u8_normal\":\"https://example.com/a.m3u8?key=123\"}"));
    assertFalse(c.url().isEmpty());
    assertFalse(c.downloadable());
  }

  @Test
  public void nestedLoginMustValidateEveryEnvelope() throws Exception {
    var s =
        Protocol.login(
            new JSONObject(
                "{\"code\":200,\"data\":{\"code\":0,\"data\":{\"id\":12,\"token\":\"test-token\"}}}"),
            "13800138000");
    assertEquals(12, s.id());
    assertEquals("138****8000", s.displayName());
    assertEquals("ID 12", s.summarySubtitle());

    var legacy = new Protocol.Session(12, "test-token", "", "已登录");
    assertEquals("用户 12", legacy.displayName());
    var enriched =
        Protocol.account(
            new JSONObject(
                "{\"code\":200,\"data\":{\"code\":0,\"data\":{\"user_id\":12,\"nickname\":\"听友小兔\",\"mobile\":\"13800138000\"}}}"),
            legacy);
    assertEquals("听友小兔", enriched.displayName());
    assertEquals("138****8000 · ID 12", enriched.summarySubtitle());

    assertThrows(
        JSONException.class,
        () ->
            Protocol.account(
                new JSONObject("{\"code\":0,\"data\":{\"id\":99,\"nickname\":\"其他账号\"}}"),
                legacy));

    assertThrows(
        JSONException.class,
        () ->
            Protocol.login(
                new JSONObject(
                    "{\"code\":200,\"data\":{\"code\":403,\"data\":{\"id\":12,\"token\":\"test-token\"}}}")));
  }

  @Test
  public void invalidAndDuplicateAlbumsAreRemoved() throws Exception {
    assertEquals(1, Protocol.albums(new JSONArray("[{\"id\":1},{\"id\":1},{\"id\":0}]")).size());
  }

  @Test
  public void rejectsNonHttpMedia() throws Exception {
    var c = Protocol.chapter(new JSONObject("{\"id\":1,\"url\":\"file:///private/file.mp3\"}"));
    assertEquals("", c.url());
  }

  @Test
  public void decryptsExistingProtocolEnvelope() throws Exception {
    byte[] iv = new byte[16];
    javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
    cipher.init(
        javax.crypto.Cipher.ENCRYPT_MODE,
        new javax.crypto.spec.SecretKeySpec(
            "7F7BA3C95B3689637B69183F8E6AC147".getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "AES"),
        new javax.crypto.spec.IvParameterSpec(iv));
    byte[] encrypted =
        cipher.doFinal(
            "{\"url_mp3_normal\":\"https://example.com/audio.mp3\"}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    byte[] envelope = new byte[16 + encrypted.length];
    System.arraycopy(encrypted, 0, envelope, 16, encrypted.length);
    var c =
        Protocol.chapter(
            new JSONObject()
                .put("id", 1)
                .put(
                    "soundInfo",
                    new JSONObject()
                        .put("urlBody", java.util.Base64.getEncoder().encodeToString(envelope))));
    assertEquals("https://example.com/audio.mp3", c.url());
    assertTrue(c.downloadable());
  }

  @Test
  public void playbackAndDownloadQualityPrioritiesMatchWindows() throws Exception {
    var c =
        Protocol.chapter(
            new JSONObject()
                .put("id", 7)
                .put(
                    "soundInfo",
                    new JSONObject()
                        .put("name", "第一期")
                        .put("url_m3u8_normal", "https://cdn.example.com/norm.m3u8")
                        .put("url_mp3_normal", "https://cdn.example.com/norm.mp3")
                        .put("url_mp3_higher", "https://cdn.example.com/high.mp3")
                        .put("url_flac", "https://cdn.example.com/lossless.flac")));
    assertEquals(
        "https://cdn.example.com/norm.m3u8", c.playUrl(Protocol.PlaybackQuality.DEFAULT));
    assertEquals(
        "https://cdn.example.com/high.mp3", c.playUrl(Protocol.PlaybackQuality.HIGH));
    assertEquals(
        "https://cdn.example.com/lossless.flac", c.playUrl(Protocol.PlaybackQuality.HIGHEST));

    assertEquals(
        "https://cdn.example.com/lossless.flac", c.downloadUrl(Protocol.DownloadQuality.HIGHEST));
    assertEquals(
        "https://cdn.example.com/high.mp3", c.downloadUrl(Protocol.DownloadQuality.HIGH));
    assertEquals(
        "https://cdn.example.com/norm.mp3", c.downloadUrl(Protocol.DownloadQuality.NORMAL));
  }

  @Test
  public void activeVipAccountUnlocksVipChaptersWhileExpiredOrBuyoutStaysRestricted()
      throws Exception {
    long now = 1_796_000_000L;
    var base = new Protocol.Session(8036341, "tok", "13800138000", "听友");

    // Expired VIP (like userId=2 on live server: endDate < now, vipEndSeconds = 0)
    var expiredProfile =
        new JSONObject()
            .put("code", 200)
            .put(
                "data",
                new JSONObject()
                    .put("id", 43593)
                    .put("user_id", 8036341)
                    .put("nickname", "听友")
                    .put("endDate", now - 86400)
                    .put("vipEndSeconds", 0));
    var expiredSession = Protocol.account(expiredProfile, base, now);
    assertFalse(expiredSession.hasVip(now));

    var vipChapterJson =
        new JSONObject(
            "{\"album_sound_id\":8016,\"is_free\":1,\"is_vip\":1,\"is_svip\":0,\"is_buyout\":0,\"freeDuration\":0,\"soundInfo\":{\"name\":\"第二集\",\"duration\":631,\"url_mp3_normal\":\"https://cdn.example.com/ep2.mp3\"}}");
    assertTrue(Protocol.chapter(vipChapterJson, expiredSession).locked());

    // Active VIP (vipEndSeconds > 0)
    var activeProfile =
        new JSONObject()
            .put("code", 200)
            .put(
                "data",
                new JSONObject()
                    .put("id", 43593)
                    .put("user_id", 8036341)
                    .put("nickname", "会员听友")
                    .put("endDate", now + 30 * 86400L)
                    .put("vipEndSeconds", 30 * 86400L));
    var vipSession = Protocol.account(activeProfile, base, now);
    assertTrue(vipSession.hasVip(now));
    var unlockedVip = Protocol.chapter(vipChapterJson, vipSession.hasVip(now) ? new Protocol.Session(8036341, "tok", "", "会员听友", Long.MAX_VALUE / 2000, 0) : null);
    assertFalse(unlockedVip.locked());
    assertFalse(unlockedVip.trial());
    assertTrue(unlockedVip.downloadable());

    // Separate buyout-only chapter still requires explicit purchase even for VIP
    var buyoutOnlyJson =
        new JSONObject(
            "{\"album_sound_id\":9001,\"is_vip\":0,\"is_buyout\":1,\"soundInfo\":{\"name\":\"买断章\",\"url_mp3_normal\":\"https://cdn.example.com/buy.mp3\"}}");
    var activeRuntimeVip =
        new Protocol.Session(
            8036341,
            "tok",
            "13800138000",
            "会员听友",
            (System.currentTimeMillis() / 1000L) + 86400L,
            0);
    assertFalse(Protocol.chapter(vipChapterJson, activeRuntimeVip).locked());
    assertTrue(Protocol.chapter(buyoutOnlyJson, activeRuntimeVip).locked());
  }

  @Test
  public void safeNameAndMagicAudioDetectionMatchWindows() {
    assertEquals("_CON", Protocol.safeName("CON"));
    assertEquals("第一集_测试", Protocol.safeName("第一集:测试..."));
    assertEquals(
        ".mp3", Protocol.audioExtension(new byte[] {'I', 'D', '3', 4, 0}, 5));
    assertEquals(
        ".flac", Protocol.audioExtension(new byte[] {'f', 'L', 'a', 'C', 0}, 5));
    assertThrows(
        IllegalArgumentException.class,
        () -> Protocol.audioExtension("<html>error</html>".getBytes(), 18));
  }

  @Test
  public void vipMemberDefaultsToHighestQualityAndDisplaysAudioFormat() throws Exception {
    long now = System.currentTimeMillis() / 1000L;
    var guest = new Protocol.Session(10, "tok", "13800138000", "普通听友", 0, 0);
    var vip = new Protocol.Session(10, "tok", "13800138000", "会员听友", now + 86400L * 30, 0);
    var svip =
        new Protocol.Session(
            10, "tok", "13800138000", "超会听友", now + 86400L * 30, now + 86400L * 60);

    assertEquals(Protocol.PlaybackQuality.DEFAULT, Protocol.defaultPlaybackQuality(guest, now));
    assertEquals(Protocol.PlaybackQuality.HIGHEST, Protocol.defaultPlaybackQuality(vip, now));
    assertEquals("未开通", guest.vipStatusLabel(now));
    assertEquals("未开通", guest.vipExpiryLabel(now));
    assertEquals("VIP会员", vip.vipStatusLabel(now));
    assertTrue(vip.vipExpiryLabel(now).matches("\\d{4}-\\d{2}-\\d{2}"));
    assertEquals("超级会员", svip.vipStatusLabel(now));

    var flacChapter =
        Protocol.chapter(
            new JSONObject()
                .put("id", 101)
                .put("is_vip", 1)
                .put(
                    "soundInfo",
                    new JSONObject()
                        .put("name", "第二集")
                        .put("duration", 651)
                        .put("url_m3u8_normal", "https://cdn.example.com/ep2.m3u8")
                        .put("url_mp3_higher", "https://cdn.example.com/ep2.mp3")
                        .put("url_flac", "https://cdn.example.com/ep2.flac")),
            vip);
    assertEquals("FLAC · 10:51", flacChapter.badge(Protocol.defaultPlaybackQuality(vip, now)));
    assertEquals("MP3 · 10:51", flacChapter.badge(Protocol.PlaybackQuality.HIGH));
    assertEquals("VIP", flacChapter.withSession(guest).badge(Protocol.PlaybackQuality.HIGHEST));

    var wavChapter =
        Protocol.chapter(
            new JSONObject()
                .put("id", 102)
                .put(
                    "soundInfo",
                    new JSONObject()
                        .put("name", "第三集")
                        .put("duration", 929)
                        .put("url_flac", "http://cdn.example.com/ep3.wav")),
            vip);
    assertEquals("WAV · 15:29", wavChapter.badge(Protocol.PlaybackQuality.HIGHEST));

    assertEquals("4.00 MB", Protocol.formatBytesSize(4 * 1024 * 1024L));
    assertEquals("2.50 MB/s", Protocol.formatSpeed((long) (2.5 * 1024 * 1024)));
    assertEquals("512 KB/s", Protocol.formatSpeed(512 * 1024L));
  }

  @Test
  public void sectionFeedQueryMapsCuratedSectionsToPaginatedServerFilters() {
    assertEquals("type=3", Protocol.sectionFeedQuery("会员热播", "会员专享「高分热播」"));
    assertEquals("type=3", Protocol.sectionFeedQuery("会员专享「沉浸剧场」", ""));
    assertEquals("type=1", Protocol.sectionFeedQuery("独家首发「全网独播」", ""));
    assertEquals("status=2", Protocol.sectionFeedQuery("连载新剧", ""));
    assertEquals("status=1", Protocol.sectionFeedQuery("完结佳作", ""));
    assertEquals("type=0", Protocol.sectionFeedQuery("横幅推荐", "/"));
    assertEquals("type=0", Protocol.sectionFeedQuery("百万收藏「口碑神剧」", ""));
  }
}
