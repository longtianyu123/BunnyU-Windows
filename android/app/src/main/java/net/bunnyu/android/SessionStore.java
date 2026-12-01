package net.bunnyu.android;

import android.content.Context;
import android.security.keystore.*;
import java.security.KeyStore;
import java.util.Base64;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Credentials are encrypted using a non-exportable Android Keystore AES key. */
final class SessionStore {
  private static final String ALIAS = "bunnyu_session";
  private final Context context;

  SessionStore(Context context) {
    this.context = context;
  }

  private javax.crypto.SecretKey key() throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
    ks.load(null);
    if (!ks.containsAlias(ALIAS)) {
      KeyGenerator g = KeyGenerator.getInstance("AES", "AndroidKeyStore");
      g.init(
          new KeyGenParameterSpec.Builder(
                  ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .build());
      g.generateKey();
    }
    return (javax.crypto.SecretKey) ks.getKey(ALIAS, null);
  }

  void save(Protocol.Session s) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, key());
    String value =
        new JSONObject()
            .put("id", s.id())
            .put("token", s.token())
            .put("mobile", s.mobile())
            .put("name", s.nickname())
            .put("vipExpireAt", s.vipExpireAt())
            .put("svipExpireAt", s.svipExpireAt())
            .toString();
    String encrypted =
        Base64.getEncoder().encodeToString(c.getIV())
            + ":"
            + Base64.getEncoder()
                .encodeToString(c.doFinal(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    if (!context.getSharedPreferences("auth", 0).edit().putString("session", encrypted).commit())
      throw new java.io.IOException("登录信息保存失败");
  }

  Protocol.Session load() {
    try {
      String raw = context.getSharedPreferences("auth", 0).getString("session", "");
      if (raw.isEmpty()) return null;
      String[] parts = raw.split(":");
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(
          Cipher.DECRYPT_MODE,
          key(),
          new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
      JSONObject o =
          new JSONObject(
              new String(
                  c.doFinal(Base64.getDecoder().decode(parts[1])),
                  java.nio.charset.StandardCharsets.UTF_8));
      String token = o.getString("token");
      long id = o.getLong("id");
      long jwtUid = Protocol.extractJwtUserId(token);
      if (jwtUid > 0) id = jwtUid;
      return new Protocol.Session(
          id,
          token,
          o.optString("mobile", ""),
          o.optString("nickname", o.optString("name", "")),
          o.optLong("vipExpireAt", 0),
          o.optLong("svipExpireAt", 0));
    } catch (Exception e) {
      clear();
      return null;
    }
  }

  void clear() {
    context.getSharedPreferences("auth", 0).edit().clear().commit();
  }
}
