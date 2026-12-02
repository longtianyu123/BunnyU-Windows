package net.bunnyu.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.json.*;

/** Port of BunnyU.Core response, VIP entitlement, quality selection, and file naming rules. */
public final class Protocol {
  public enum PlaybackQuality {
    DEFAULT("默认（低到高）"),
    HIGH("高音质优先"),
    HIGHEST("最高音质（高到低）");

    public final String label;

    PlaybackQuality(String label) {
      this.label = label;
    }

    public static PlaybackQuality fromOrdinal(int index) {
      PlaybackQuality[] all = values();
      return index >= 0 && index < all.length ? all[index] : DEFAULT;
    }
  }

  public enum DownloadQuality {
    HIGHEST("最高音质（FLAC 优先）"),
    HIGH("高音质 MP3"),
    NORMAL("普通 MP3");

    public final String label;

    DownloadQuality(String label) {
      this.label = label;
    }

    public static DownloadQuality fromOrdinal(int index) {
      DownloadQuality[] all = values();
      return index >= 0 && index < all.length ? all[index] : HIGHEST;
    }
  }

  public record Streams(
      String normalPlay, String normalDownload, String high, String lossless, String original) {
    public String selectPlay(PlaybackQuality quality) {
      String[] candidates =
          switch (quality) {
            case HIGHEST -> new String[] {lossless, high, normalDownload, original, normalPlay};
            case HIGH -> new String[] {high, normalDownload, normalPlay, lossless, original};
            case DEFAULT -> new String[] {normalPlay, normalDownload, high, lossless, original};
          };
      for (String c : candidates) if (http(c)) return c;
      return "";
    }

    public String selectDownload(DownloadQuality quality) {
      String[] candidates =
          switch (quality) {
            case NORMAL -> new String[] {normalDownload, original};
            case HIGH -> new String[] {high, normalDownload, original};
            case HIGHEST -> new String[] {lossless, high, normalDownload, original};
          };
      for (String c : candidates) if (direct(c)) return c;
      return "";
    }
  }

  public record Session(
      long id,
      String token,
      String mobile,
      String nickname,
      long vipExpireAt,
      long svipExpireAt) {
    public Session {
      mobile = mobile == null ? "" : mobile.trim();
      nickname = sanitizeName(nickname);
      vipExpireAt = Math.max(0, vipExpireAt);
      svipExpireAt = Math.max(0, svipExpireAt);
    }

    public Session(long id, String token, String nickname) {
      this(id, token, "", nickname, 0, 0);
    }

    public Session(long id, String token, String mobile, String nickname) {
      this(id, token, mobile, nickname, 0, 0);
    }

    private static String sanitizeName(String value) {
      if (value == null) return "";
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < value.length() && sb.length() < 80; i++) {
        char c = value.charAt(i);
        if (!Character.isISOControl(c)) sb.append(c);
      }
      String clean = sb.toString().trim();
      return "已登录".equals(clean) ? "" : clean;
    }

    public boolean hasSvip(long nowSec) {
      return svipExpireAt > nowSec;
    }

    public boolean hasSvip() {
      return hasSvip(System.currentTimeMillis() / 1000L);
    }

    public boolean hasVip(long nowSec) {
      return vipExpireAt > nowSec || svipExpireAt > nowSec;
    }

    public boolean hasVip() {
      return hasVip(System.currentTimeMillis() / 1000L);
    }

    public String vipBadge() {
      if (hasSvip()) return "超级会员";
      if (hasVip()) return "VIP会员";
      return "";
    }

    public String vipStatusLabel(long nowSec) {
      if (hasSvip(nowSec)) return "超级会员";
      if (hasVip(nowSec)) return "VIP会员";
      return "未开通";
    }

    public String vipStatusLabel() {
      return vipStatusLabel(System.currentTimeMillis() / 1000L);
    }

    public String vipExpiryLabel(long nowSec) {
      if (hasSvip(nowSec)) return formatEpochDate(svipExpireAt);
      if (hasVip(nowSec)) return formatEpochDate(vipExpireAt);
      return "未开通";
    }

    public String vipExpiryLabel() {
      return vipExpiryLabel(System.currentTimeMillis() / 1000L);
    }

    public String vipDetailText() {
      long nowSec = System.currentTimeMillis() / 1000L;
      if (hasSvip(nowSec)) {
        return "超级会员（有效期至 " + formatEpochDate(svipExpireAt) + "）";
      }
      if (hasVip(nowSec)) {
        return "VIP会员（有效期至 " + formatEpochDate(vipExpireAt) + "）";
      }
      return "未开通";
    }

    private static String formatEpochDate(long epochSec) {
      return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date(epochSec * 1000L));
    }

    public String maskedMobile() {
      if (mobile.isEmpty()) return "";
      if (mobile.contains("*")) return mobile;
      if (mobile.length() >= 7) {
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
      }
      return "";
    }

    public String displayName() {
      if (!nickname.isEmpty()) return nickname;
      String masked = maskedMobile();
      if (!masked.isEmpty()) return masked;
      return "用户 " + id;
    }

    public String name() {
      return displayName();
    }

    public String summarySubtitle() {
      List<String> parts = new ArrayList<>();
      String vip = vipBadge();
      if (!vip.isEmpty()) parts.add(vip);
      String masked = maskedMobile();
      if (!masked.isEmpty() && !displayName().equals(masked)) parts.add(masked);
      parts.add("ID " + id);
      return String.join(" · ", parts);
    }
  }

  public record Entry(
      String key, String title, String subtitle, String meta, String kind, JSONObject raw) {
    public Entry(String key, String title, String subtitle, String kind, JSONObject raw) {
      this(key, title, subtitle, "", kind, raw);
    }

    @Override
    public String toString() {
      return title
          + (subtitle.isEmpty() ? "" : "\n" + subtitle)
          + (meta.isEmpty() ? "" : " " + meta);
    }
  }

  public record Chapter(
      long id,
      String title,
      Streams streams,
      boolean vipRequired,
      boolean svipRequired,
      boolean buyoutOrDemand,
      boolean feeFlag,
      boolean itemUnlocked,
      boolean unlocked,
      long trialMs,
      long durationSec) {
    public boolean restricted() {
      return vipRequired || svipRequired || buyoutOrDemand || feeFlag;
    }

    public Chapter withSession(Session session) {
      boolean isUnlocked = computeUnlocked(
          vipRequired, svipRequired, buyoutOrDemand, feeFlag, itemUnlocked, session);
      return new Chapter(
          id,
          title,
          streams,
          vipRequired,
          svipRequired,
          buyoutOrDemand,
          feeFlag,
          itemUnlocked,
          isUnlocked,
          trialMs,
          durationSec);
    }

    public String url() {
      return streams.selectPlay(PlaybackQuality.DEFAULT);
    }

    public String playUrl(PlaybackQuality quality) {
      return streams.selectPlay(quality);
    }

    public String download() {
      return streams.selectDownload(DownloadQuality.HIGHEST);
    }

    public String downloadUrl(DownloadQuality quality) {
      return streams.selectDownload(quality);
    }

    public String playFormat(PlaybackQuality quality) {
      return streamFormat(playUrl(quality));
    }

    public String downloadFormat(DownloadQuality quality) {
      return streamFormat(downloadUrl(quality));
    }

    public boolean locked() {
      return restricted() && !unlocked && trialMs <= 0;
    }

    public boolean trial() {
      return restricted() && !unlocked && trialMs > 0;
    }

    public boolean downloadable() {
      return unavailableReason(DownloadQuality.HIGHEST).isEmpty();
    }

    public boolean downloadable(DownloadQuality quality) {
      return unavailableReason(quality).isEmpty();
    }

    public String unavailableReason(DownloadQuality quality) {
      if (locked()) {
        if (buyoutOrDemand) return "需单独购买";
        if (svipRequired && !vipRequired) return "需超级会员";
        return "需会员权限";
      }
      if (trial()) return "仅试听";
      if (downloadUrl(quality).isEmpty()) return "仅流媒体";
      return "";
    }

    public String durationText() {
      if (durationSec <= 0) return "";
      long mins = durationSec / 60, secs = durationSec % 60;
      return mins >= 60
          ? String.format(Locale.ROOT, "%d:%02d:%02d", mins / 60, mins % 60, secs)
          : String.format(Locale.ROOT, "%d:%02d", mins, secs);
    }

    public String badge() {
      return badge(PlaybackQuality.DEFAULT);
    }

    public String badge(PlaybackQuality quality) {
      if (locked()) {
        if (buyoutOrDemand) return "付费";
        if (svipRequired && !vipRequired) return "SVIP";
        return "VIP";
      }
      if (trial()) return "试听";
      String fmt = playFormat(quality);
      String dur = durationText();
      if (!fmt.isEmpty() && !dur.isEmpty()) return fmt + " · " + dur;
      if (!fmt.isEmpty()) return fmt;
      return dur;
    }
  }

  public static PlaybackQuality defaultPlaybackQuality(Session session, long nowSec) {
    return session != null && session.hasVip(nowSec)
        ? PlaybackQuality.HIGHEST
        : PlaybackQuality.DEFAULT;
  }

  public static PlaybackQuality defaultPlaybackQuality(Session session) {
    return defaultPlaybackQuality(session, System.currentTimeMillis() / 1000L);
  }

  public static String streamFormat(String url) {
    if (!http(url)) return "";
    try {
      String path = URI.create(url).getPath();
      if (path == null) return "";
      String lower = path.toLowerCase(Locale.ROOT);
      if (lower.endsWith(".flac")) return "FLAC";
      if (lower.endsWith(".wav")) return "WAV";
      if (lower.endsWith(".mp3")) return "MP3";
      if (lower.endsWith(".m4a") || lower.endsWith(".mp4")) return "M4A";
      if (lower.endsWith(".aac")) return "AAC";
      if (lower.endsWith(".ogg")) return "OGG";
    } catch (Exception ignored) {
    }
    return "";
  }

  public static String formatBytesSize(long bytes) {
    if (bytes <= 0) return "0 B";
    if (bytes >= 1024L * 1024L) {
      return String.format(Locale.ROOT, "%.2f MB", bytes / 1048576d);
    }
    if (bytes >= 1024L) {
      return String.format(Locale.ROOT, "%.0f KB", bytes / 1024d);
    }
    return bytes + " B";
  }

  public static String formatSpeed(long bytesPerSec) {
    if (bytesPerSec <= 0) return "计算中…";
    if (bytesPerSec >= 1024L * 1024L) {
      return String.format(Locale.ROOT, "%.2f MB/s", bytesPerSec / 1048576d);
    }
    if (bytesPerSec >= 1024L) {
      return String.format(Locale.ROOT, "%.0f KB/s", bytesPerSec / 1024d);
    }
    return bytesPerSec + " B/s";
  }

  static boolean computeUnlocked(
      boolean vipRequired,
      boolean svipRequired,
      boolean buyoutOrDemand,
      boolean feeFlag,
      boolean itemUnlocked,
      Session session) {
    if (itemUnlocked) return true;
    if (!(vipRequired || svipRequired || buyoutOrDemand || feeFlag)) return true;
    if (session == null) return false;
    if (buyoutOrDemand && !vipRequired && !svipRequired) {
      return false;
    }
    if (svipRequired && !vipRequired) {
      return session.hasSvip();
    }
    return session.hasVip();
  }

  public static Object data(JSONObject root) throws JSONException {
    if (root.has("code") && !root.isNull("code")) {
      long code = root.optLong("code", Long.MIN_VALUE);
      if (code != 0 && code != 200)
        throw new JSONException(
            text(root, "msg", "message").isEmpty()
                ? "请求未成功（" + code + "）"
                : text(root, "msg", "message"));
    }
    return root.has("data") ? root.get("data") : root;
  }

  public static Session login(JSONObject root) throws JSONException {
    return login(root, "");
  }

  public static Session login(JSONObject root, String fallbackMobile) throws JSONException {
    long nowSec = System.currentTimeMillis() / 1000L;
    JSONObject current = root;
    for (int i = 0; i < 4; i++) {
      Object next = data(current);
      String token = text(current, "token", "access_token");
      long id = number(current, "user_id", "userId", "id");
      long jwtUid = extractJwtUserId(token);
      if (jwtUid > 0) id = jwtUid;
      if (!token.isBlank() && id > 0) {
        String phone = text(current, "mobile", "phone", "tel");
        if (phone.isBlank()) phone = fallbackMobile == null ? "" : fallbackMobile;
        String nick = text(current, "nickname", "nick_name", "user_name", "username");
        long svipExp = extractSvipExpireAt(current, nowSec);
        long vipExp = Math.max(svipExp, extractVipExpireAt(current, nowSec));
        return new Session(id, token, phone, nick, vipExp, svipExp);
      }
      if (next == current || !(next instanceof JSONObject)) break;
      current = (JSONObject) next;
    }
    throw new JSONException("服务器未返回有效登录凭据，本次尚未完成登录。");
  }

  static long extractJwtUserId(String token) {
    if (token == null || token.isBlank()) return 0;
    try {
      String[] parts = token.trim().split("\\.");
      if (parts.length != 3) return 0;
      byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
      JSONObject claims = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
      return number(claims, "user_id", "userId", "uid");
    } catch (Exception e) {
      return 0;
    }
  }

  public static Session account(JSONObject root, Session session) throws JSONException {
    return account(root, session, System.currentTimeMillis() / 1000L);
  }

  public static Session account(JSONObject root, Session session, long nowSec)
      throws JSONException {
    JSONObject current = root;
    for (int i = 0; i < 4; i++) {
      Object next = data(current);
      Session updated = mergeAccountObject(current, session, nowSec);
      if (updated != null) return updated;
      JSONObject nestedUser = current.optJSONObject("user");
      if (nestedUser == null) nestedUser = current.optJSONObject("userInfo");
      if (nestedUser != null) {
        updated = mergeAccountObject(nestedUser, session, nowSec);
        if (updated != null) return updated;
      }
      if (next == current || !(next instanceof JSONObject)) break;
      current = (JSONObject) next;
    }
    return session;
  }

  private static Session mergeAccountObject(JSONObject o, Session session, long nowSec)
      throws JSONException {
    boolean hasProfileFields =
        o.has("user_id")
            || o.has("userId")
            || o.has("nickname")
            || o.has("nick_name")
            || o.has("vipEndSeconds")
            || o.has("endDate")
            || o.has("svipEndSeconds")
            || o.has("svipEndDate");
    if (!hasProfileFields) return null;

    long id = number(o, "user_id", "userId", "id");
    String nick = text(o, "nickname", "nick_name", "user_name", "username");
    String phone = text(o, "mobile", "phone", "tel");
    if (id <= 0 && nick.isBlank() && phone.isBlank()) return null;
    if (id > 0 && id != session.id()) {
      throw new JSONException("账号资料与当前登录账号不一致。");
    }

    boolean hasVipMetadata =
        o.has("vipEndSeconds")
            || o.has("endDate")
            || o.has("svipEndSeconds")
            || o.has("svipEndDate")
            || o.has("listenAlbumEndSeconds")
            || o.has("listenAlbumEndDate")
            || o.has("is_vip")
            || o.has("isVip")
            || o.has("is_svip")
            || o.has("isSvip");

    long svipExp = hasVipMetadata ? extractSvipExpireAt(o, nowSec) : session.svipExpireAt();
    long vipExp =
        hasVipMetadata
            ? Math.max(svipExp, extractVipExpireAt(o, nowSec))
            : session.vipExpireAt();

    return new Session(
        session.id(),
        session.token(),
        phone.isBlank() ? session.mobile() : phone,
        nick.isBlank() ? session.nickname() : nick,
        vipExp,
        svipExp);
  }

  private static long toEpochSeconds(long timestamp) {
    if (timestamp <= 0) return 0;
    return timestamp > 100_000_000_000L ? timestamp / 1000L : timestamp;
  }

  static long extractSvipExpireAt(JSONObject o, long nowSec) {
    long rem = number(o, "svipEndSeconds");
    long endAt = toEpochSeconds(number(o, "svipEndDate"));
    long exp = Math.max(rem > 0 ? nowSec + rem : 0, endAt > nowSec ? endAt : 0);
    if (exp == 0
        && (truth(o, "is_svip")
            || truth(o, "isSvip")
            || truth(o, "isNewSvip")
            || truth(o, "svipMonthSubscribe"))) {
      exp = nowSec + 86400L;
    }
    return exp;
  }

  static long extractVipExpireAt(JSONObject o, long nowSec) {
    long vipRem = Math.max(number(o, "vipEndSeconds"), number(o, "listenAlbumEndSeconds"));
    long endAt =
        Math.max(
            toEpochSeconds(number(o, "endDate")),
            toEpochSeconds(number(o, "listenAlbumEndDate")));
    long exp = Math.max(vipRem > 0 ? nowSec + vipRem : 0, endAt > nowSec ? endAt : 0);
    if (exp == 0
        && (truth(o, "is_vip")
            || truth(o, "isVip")
            || truth(o, "isTrialVip")
            || truth(o, "monthSubscribe"))) {
      exp = nowSec + 86400L;
    }
    return exp;
  }

  public static String text(JSONObject o, String... keys) {
    for (String k : keys)
      if (o.has(k) && !o.isNull(k)) {
        String v = o.optString(k, "");
        if (!v.isEmpty()) return v;
      }
    return "";
  }

  public static long number(JSONObject o, String... keys) {
    for (String k : keys)
      try {
        if (o.has(k) && !o.isNull(k)) return Long.parseLong(o.get(k).toString());
      } catch (Exception ignored) {
      }
    return 0;
  }

  static boolean truth(JSONObject o, String k) {
    return "true".equalsIgnoreCase(o.optString(k)) || "1".equals(o.optString(k));
  }

  public static List<Entry> albums(JSONArray array) throws JSONException {
    if (array == null) throw new JSONException("作品列表格式无法识别");
    List<Entry> result = new ArrayList<>();
    Set<Long> ids = new HashSet<>();
    for (int i = 0; i < array.length(); i++) {
      JSONObject o = array.getJSONObject(i);
      long id = number(o, "album_id", "albumId", "id");
      if (id > 0 && ids.add(id))
        result.add(
            new Entry(
                "album:" + id,
                text(o, "name", "title"),
                text(o, "cv_author", "cvAuthor", "author"),
                "album",
                o));
    }
    return result;
  }

  public static Chapter chapter(JSONObject item) {
    return chapter(item, null);
  }

  public static Chapter chapter(JSONObject item, Session session) {
    JSONObject sound = item.optJSONObject("soundInfo");
    if (sound == null) sound = item;
    long id = number(item, "album_sound_id", "albumSoundId", "id");
    if (id <= 0) id = number(sound, "album_sound_id", "albumSoundId", "id");

    boolean vipRequired = truth(item, "is_vip") || truth(sound, "is_vip");
    boolean svipRequired = truth(item, "is_svip") || truth(sound, "is_svip");
    boolean buyoutOrDemand =
        truth(item, "is_demand")
            || truth(item, "is_buyout")
            || truth(sound, "is_demand")
            || truth(sound, "is_buyout");
    boolean feeFlag = truth(item, "is_free");
    boolean itemUnlocked =
        truth(item, "can_play_full")
            || truth(item, "has_buy")
            || truth(item, "is_purchased")
            || truth(item, "is_buy");

    long trial = Math.max(0, number(item, "freeDuration", "free_duration"));
    long duration = Math.max(0, number(sound, "duration"));
    if (duration > 0) trial = Math.min(trial, duration);

    List<JSONObject> sources = new ArrayList<>(List.of(item, sound));
    String original = "";
    try {
      String payload = text(sound, "urlBody");
      if (!payload.isEmpty()) {
        String plain = decode(payload);
        if (http(plain)) original = plain;
        else sources.add(new JSONObject(plain));
      }
    } catch (Exception ignored) {
    }
    String directUrl = find(sources, false, "url");
    String resolvedOriginal = !directUrl.isEmpty() ? directUrl : original;
    Streams streams =
        new Streams(
            find(sources, false, "url_m3u8_normal", "url_mp3_normal"),
            find(sources, true, "url_mp3_normal"),
            find(sources, false, "url_mp3_higher"),
            find(sources, false, "url_flac"),
            resolvedOriginal);
    boolean isUnlocked =
        computeUnlocked(
            vipRequired, svipRequired, buyoutOrDemand, feeFlag, itemUnlocked, session);
    return new Chapter(
        id,
        text(sound, "full_name", "fullName", "name"),
        streams,
        vipRequired,
        svipRequired,
        buyoutOrDemand,
        feeFlag,
        itemUnlocked,
        isUnlocked,
        trial * 1000,
        duration);
  }

  public static String safeName(String value) {
    if (value == null) return "未命名";
    String invalid = "<>:\"/\\|?*";
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < value.length() && sb.length() < 90; i++) {
      char c = value.charAt(i);
      if (Character.isISOControl(c) || invalid.indexOf(c) >= 0) sb.append('_');
      else sb.append(c);
    }
    String name = sb.toString().trim();
    while (name.endsWith(".")) name = name.substring(0, name.length() - 1).trim();
    if (name.isEmpty()) return "未命名";
    int dot = name.indexOf('.');
    String stem = (dot >= 0 ? name.substring(0, dot) : name).trim().toUpperCase(Locale.ROOT);
    if (Set.of("CON", "PRN", "AUX", "NUL").contains(stem)
        || (stem.length() == 4
            && (stem.startsWith("COM") || stem.startsWith("LPT"))
            && "123456789\u00B9\u00B2\u00B3".indexOf(stem.charAt(3)) >= 0)) {
      name = "_" + name;
    }
    return name;
  }

  public static String stripAudioExtension(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    for (String ext : new String[] {".mp3", ".wav", ".flac", ".ogg", ".m4a", ".aac"}) {
      if (lower.endsWith(ext) && name.length() > ext.length()) {
        return safeName(name.substring(0, name.length() - ext.length()));
      }
    }
    return safeName(name);
  }

  public static String audioExtension(byte[] data, int len) throws IllegalArgumentException {
    if (len >= 3 && data[0] == 'I' && data[1] == 'D' && data[2] == '3') return ".mp3";
    if (len >= 4 && data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C')
      return ".flac";
    if (len >= 4 && data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S')
      return ".ogg";
    if (len >= 12
        && data[0] == 'R'
        && data[1] == 'I'
        && data[2] == 'F'
        && data[3] == 'F'
        && data[8] == 'W'
        && data[9] == 'A'
        && data[10] == 'V'
        && data[11] == 'E') return ".wav";
    if (len >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p')
      return ".m4a";
    if (len >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xE0) == 0xE0) {
      return (data[1] & 0xF6) == 0xF0 ? ".aac" : ".mp3";
    }
    throw new IllegalArgumentException("响应不是支持的音频文件，暂不支持仅有 HLS 分段的章节。");
  }

  public static String mimeForExtension(String ext) {
    return switch (ext) {
      case ".flac" -> "audio/flac";
      case ".ogg" -> "audio/ogg";
      case ".wav" -> "audio/wav";
      case ".m4a" -> "audio/mp4";
      case ".aac" -> "audio/aac";
      default -> "audio/mpeg";
    };
  }

  static String find(List<JSONObject> sources, boolean directOnly, String... keys) {
    for (String key : keys)
      for (JSONObject source : sources) {
        String v = text(source, key);
        if (directOnly ? direct(v) : http(v)) return v;
      }
    return "";
  }

  public static boolean http(String v) {
    try {
      if (v == null || v.isEmpty()) return false;
      URI u = new URI(v);
      return ("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme()))
          && u.getHost() != null;
    } catch (Exception e) {
      return false;
    }
  }

  public static boolean direct(String v) {
    if (!http(v)) return false;
    String p = URI.create(v).getPath().toLowerCase(Locale.ROOT);
    return !p.endsWith(".m3u8") && !p.endsWith(".m3u");
  }

  /** Maps a recommendation section title/tag to the server's paginated byCate filter query. */
  public static String sectionFeedQuery(String title, String recommendText) {
    String combined =
        ((title == null ? "" : title) + " " + (recommendText == null ? "" : recommendText)).trim();
    if (combined.contains("会员")) return "type=3";
    if (combined.contains("独播") || combined.contains("独家")) return "type=1";
    if (combined.contains("连载") || combined.contains("新剧")) return "status=2";
    if (combined.contains("完结")) return "status=1";
    return "type=0";
  }

  static String decode(String value) throws Exception {
    byte[] bytes = Base64.getDecoder().decode(value);
    if (bytes.length < 32 || (bytes.length - 16) % 16 != 0)
      throw new IllegalArgumentException("Invalid media envelope");
    Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
    c.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(
            "7F7BA3C95B3689637B69183F8E6AC147".getBytes(StandardCharsets.UTF_8), "AES"),
        new IvParameterSpec(Arrays.copyOf(bytes, 16)));
    return new String(
        c.doFinal(Arrays.copyOfRange(bytes, 16, bytes.length)), StandardCharsets.UTF_8);
  }
}
