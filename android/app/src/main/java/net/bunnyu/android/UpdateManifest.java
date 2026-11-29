package net.bunnyu.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import org.json.JSONObject;

public record UpdateManifest(
    long versionCode,
    String versionName,
    String packageName,
    String apkUrl,
    long size,
    String sha256,
    String notes,
    String signature) {
  public static final String PUBLIC_KEY =
      "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEILNQkUmyf1T9SwFl1D53xBS+w+yXcTAMOUXjlJuN3FNL5hxgsdhZRhy7wFnVE8d+6n3JPtN0OXyufY6zZMTVmQ==";
  public static final String CHANNEL =
      "https://github.com/longtianyu123/BunnyU-Windows/releases/download/android-update/android-update.json";

  public static String[] channels(String url) {
    return new String[] {"https://gh-proxy.org/" + url, "https://ghfast.top/" + url, url};
  }

  public static UpdateManifest parse(String json) throws Exception {
    return parse(json, PUBLIC_KEY);
  }

  static UpdateManifest parse(String json, String key) throws Exception {
    JSONObject o = new JSONObject(json);
    UpdateManifest m =
        new UpdateManifest(
            o.getLong("versionCode"),
            o.getString("versionName"),
            o.getString("packageName"),
            o.getString("apkUrl"),
            o.getLong("size"),
            o.getString("sha256"),
            o.getString("notes"),
            o.getString("signature"));
    URI uri = new URI(m.apkUrl);
    if (m.versionCode <= 0
        || !m.versionName.matches("[0-9]+\\.[0-9]+\\.[0-9]+")
        || !m.packageName.equals("net.bunnyu.android")
        || m.size < 4096
        || m.size > 536870912L
        || !m.sha256.matches("[0-9a-f]{64}")
        || !"https".equals(uri.getScheme())
        || !"github.com".equals(uri.getHost())
        || uri.getPort() != -1
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null
        || !uri.getPath()
            .equals(
                "/longtianyu123/BunnyU-Windows/releases/download/android-v"
                    + m.versionName
                    + "/BunnyU-Android-"
                    + m.versionName
                    + ".apk")) throw new SecurityException("更新清单内容无效");
    Signature verifier = Signature.getInstance("SHA256withECDSA");
    verifier.initVerify(
        KeyFactory.getInstance("EC")
            .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(key))));
    verifier.update(m.payload());
    if (!verifier.verify(Base64.getDecoder().decode(m.signature)))
      throw new SecurityException("更新清单签名校验失败");
    return m;
  }

  byte[] payload() {
    return String.join(
            "\n",
            Long.toString(versionCode),
            versionName,
            packageName,
            apkUrl,
            Long.toString(size),
            sha256,
            notes)
        .getBytes(StandardCharsets.UTF_8);
  }
}
