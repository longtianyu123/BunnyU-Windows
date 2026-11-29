package net.bunnyu.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

public final class Api {
  static final String AUTH = "https://api.zuidie.net/", CONTENT = "https://bunny.zuidie.net/";
  final String device;
  volatile Protocol.Session session;

  Api(String device, Protocol.Session session) {
    this.device = device;
    this.session = session;
  }

  String user() {
    Protocol.Session s = session;
    return "&userId=" + (s == null ? 0 : s.id());
  }

  static String encode(String s) {
    try {
      return URLEncoder.encode(s, "UTF-8");
    } catch (java.io.UnsupportedEncodingException impossible) {
      throw new AssertionError(impossible);
    }
  }

  JSONObject get(String url) throws Exception {
    return request(url, null, session);
  }

  JSONObject post(String path, Map<String, String> fields) throws Exception {
    return request(AUTH + path, fields, null);
  }

  Protocol.Session fetchAccount(Protocol.Session target) throws Exception {
    JSONObject root =
        request(AUTH + "v1/user/info/" + target.id() + "?userId=" + target.id(), null, target);
    return Protocol.account(root, target);
  }

  JSONObject request(String url, Map<String, String> fields, Protocol.Session auth)
      throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(15000);
    c.setReadTimeout(20000);
    c.setInstanceFollowRedirects(false);
    c.setRequestProperty("Accept", "application/json");
    c.setRequestProperty("User-Agent", "BunnyUAndroid/0.2");
    c.setRequestProperty("platform", "Android");
    c.setRequestProperty("version", "2.9.7");
    c.setRequestProperty("device", "BunnyU Android");
    c.setRequestProperty("Android-Id", device);
    if (auth != null && fields == null) c.setRequestProperty("Authorization", auth.token());
    try {
      if (fields != null) {
        String boundary = "----bunny-form-" + UUID.randomUUID().toString().replace("-", "");
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        StringBuilder body = new StringBuilder();
        for (var e : fields.entrySet())
          body.append("--")
              .append(boundary)
              .append("\r\nContent-Disposition: form-data; name=\"")
              .append(e.getKey())
              .append("\"\r\n\r\n")
              .append(e.getValue())
              .append("\r\n");
        body.append("--").append(boundary).append("--\r\n");
        try (OutputStream out = c.getOutputStream()) {
          out.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
      }
      int code = c.getResponseCode();
      if (code == 401 || code == 403) throw new IOException("登录已失效或没有权限，请重新登录。");
      if (code == 429) throw new IOException("请求过于频繁，请稍后重试。");
      InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
      if (stream == null) throw new IOException("服务器返回空响应。");
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (stream) {
        byte[] chunk = new byte[16384];
        int n;
        while ((n = stream.read(chunk)) != -1) {
          if (Thread.currentThread().isInterrupted()) throw new IOException("已取消");
          if (bytes.size() + n > 8 * 1024 * 1024) throw new IOException("响应数据过大");
          bytes.write(chunk, 0, n);
        }
      }
      JSONObject root;
      try {
        root =
            new JSONObject(
                new String(bytes.toByteArray(), StandardCharsets.UTF_8)
                    .replaceFirst("^\uFEFF", ""));
      } catch (JSONException e) {
        throw new IOException("服务器未返回有效接口数据，本次操作未确认成功（HTTP " + code + "）。");
      }
      Protocol.data(root);
      if (code < 200 || code >= 300) throw new IOException("服务暂不可用（HTTP " + code + "）");
      return root;
    } finally {
      c.disconnect();
    }
  }
}
