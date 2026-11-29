package net.bunnyu.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.json.*;

/** Port of BunnyU.Core response and permission rules. No API credentials live here. */
public final class Protocol {
  public record Session(long id, String token, String mobile, String nickname) {
    public Session {
      mobile = mobile == null ? "" : mobile.trim();
      nickname = sanitizeName(nickname);
    }

    public Session(long id, String token, String nickname) {
      this(id, token, "", nickname);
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
      String masked = maskedMobile();
      if (!masked.isEmpty() && !displayName().equals(masked)) {
        return masked + " · ID " + id;
      }
      return "ID " + id;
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
      String url,
      String download,
      boolean restricted,
      boolean unlocked,
      long trialMs,
      long durationSec) {
    public boolean locked() {
      return restricted && !unlocked && trialMs <= 0;
    }

    public boolean trial() {
      return restricted && !unlocked && trialMs > 0;
    }

    public boolean downloadable() {
      return !locked() && !trial() && !download.isEmpty();
    }

    public String badge() {
      if (locked()) return "未解锁";
      if (trial()) return "试听";
      if (durationSec <= 0) return "";
      long mins = durationSec / 60, secs = durationSec % 60;
      return mins >= 60
          ? String.format(Locale.ROOT, "%d:%02d:%02d", mins / 60, mins % 60, secs)
          : String.format(Locale.ROOT, "%d:%02d", mins, secs);
    }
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
    JSONObject current = root;
    for (int i = 0; i < 4; i++) {
      Object next = data(current);
      String token = text(current, "token", "access_token");
      long id = number(current, "id", "userId", "user_id");
      if (!token.isBlank() && id > 0) {
        String phone = text(current, "mobile", "phone", "tel");
        if (phone.isBlank()) phone = fallbackMobile == null ? "" : fallbackMobile;
        String nick = text(current, "nickname", "nick_name", "user_name", "username");
        return new Session(id, token, phone, nick);
      }
      if (next == current || !(next instanceof JSONObject)) break;
      current = (JSONObject) next;
    }
    throw new JSONException("服务器未返回有效登录凭据，本次尚未完成登录。");
  }

  public static Session account(JSONObject root, Session session) throws JSONException {
    JSONObject current = root;
    for (int i = 0; i < 4; i++) {
      Object next = data(current);
      Session updated = mergeAccountObject(current, session);
      if (updated != null) return updated;
      JSONObject nestedUser = current.optJSONObject("user");
      if (nestedUser == null) nestedUser = current.optJSONObject("userInfo");
      if (nestedUser != null) {
        updated = mergeAccountObject(nestedUser, session);
        if (updated != null) return updated;
      }
      if (next == current || !(next instanceof JSONObject)) break;
      current = (JSONObject) next;
    }
    return session;
  }

  private static Session mergeAccountObject(JSONObject o, Session session) throws JSONException {
    long id = number(o, "user_id", "userId", "id");
    String nick = text(o, "nickname", "nick_name", "user_name", "username");
    String phone = text(o, "mobile", "phone", "tel");
    if (!nick.isBlank() || !phone.isBlank()) {
      if (id > 0 && id != session.id()) {
        throw new JSONException("账号资料与当前登录账号不一致。");
      }
      return new Session(
          session.id(),
          session.token(),
          phone.isBlank() ? session.mobile() : phone,
          nick.isBlank() ? session.nickname() : nick);
    }
    return null;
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
        if (o.has(k)) return Long.parseLong(o.get(k).toString());
      } catch (Exception ignored) {
      }
    return 0;
  }

  static boolean truth(JSONObject o, String k) {
    return "true".equals(o.optString(k)) || "1".equals(o.optString(k));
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
    JSONObject sound = item.optJSONObject("soundInfo");
    if (sound == null) sound = item;
    long id = number(item, "album_sound_id", "albumSoundId", "id");
    if (id <= 0) id = number(sound, "album_sound_id", "albumSoundId", "id");
    boolean restricted = false;
    for (String k : new String[] {"is_vip", "is_svip", "is_demand", "is_free", "is_buyout"})
      restricted |= truth(item, k);
    boolean unlocked =
        truth(item, "can_play_full") || truth(item, "has_buy") || truth(item, "is_purchased");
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
    String play =
        find(
            sources,
            false,
            "url_m3u8_normal",
            "url_mp3_normal",
            "url_mp3_higher",
            "url_flac",
            "url");
    String download = find(sources, true, "url_flac", "url_mp3_higher", "url_mp3_normal", "url");
    if (play.isEmpty()) play = original;
    if (download.isEmpty() && direct(original)) download = original;
    return new Chapter(
        id,
        text(sound, "full_name", "fullName", "name"),
        play,
        download,
        restricted,
        unlocked,
        trial * 1000,
        duration);
  }

  static String find(List<JSONObject> sources, boolean direct, String... keys) {
    for (String key : keys)
      for (JSONObject source : sources) {
        String v = text(source, key);
        if (direct ? direct(v) : http(v)) return v;
      }
    return "";
  }

  public static boolean http(String v) {
    try {
      URI u = new URI(v);
      return ("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme()))
          && u.getHost() != null;
    } catch (Exception e) {
      return false;
    }
  }

  static boolean direct(String v) {
    if (!http(v)) return false;
    String p = URI.create(v).getPath().toLowerCase(Locale.ROOT);
    return !p.endsWith(".m3u8") && !p.endsWith(".m3u");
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
