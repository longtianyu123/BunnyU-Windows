package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.graphics.Color;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.session.*;
import androidx.media3.session.MediaController;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends androidx.activity.ComponentActivity {
  private final ExecutorService worker = Executors.newFixedThreadPool(2);
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final ArrayDeque<Screen> back = new ArrayDeque<>();
  private Api api;
  private SessionStore credentials;
  private MediaController player;
  private ListenableFuture<MediaController> controllerFuture;
  private LinearLayout root, content, nav;
  private TextView heading, status, now;
  private Button backButton, playButton;
  private ListView list;
  private Screen screen;
  private int generation = 0;
  private boolean destroyed = false, busy = false;
  private Future<?> pending;
  private UpdateUi updates;
  private boolean resumed;
  private static final int INK = Color.rgb(29, 43, 35), GREEN = Color.rgb(49, 99, 72);

  private static final class Screen {
    String title, route, arg, focus = "";
    int page = 0, top = 0, offset = 0;
    boolean more = false;
    List<Protocol.Entry> rows = new ArrayList<>();

    Screen(String title, String route, String arg) {
      this.title = title;
      this.route = route;
      this.arg = arg;
    }

    JSONObject json() throws JSONException {
      JSONArray a = new JSONArray();
      for (var e : rows)
        a.put(
            new JSONObject()
                .put("key", e.key())
                .put("title", e.title())
                .put("subtitle", e.subtitle())
                .put("kind", e.kind())
                .put("raw", e.raw()));
      return new JSONObject()
          .put("title", title)
          .put("route", route)
          .put("arg", arg)
          .put("focus", focus)
          .put("page", page)
          .put("top", top)
          .put("offset", offset)
          .put("more", more)
          .put("rows", a);
    }

    static Screen read(JSONObject o) throws JSONException {
      Screen s = new Screen(o.getString("title"), o.getString("route"), o.getString("arg"));
      s.focus = o.optString("focus");
      s.page = o.optInt("page");
      s.top = o.optInt("top");
      s.offset = o.optInt("offset");
      s.more = o.optBoolean("more");
      JSONArray a = o.getJSONArray("rows");
      for (int i = 0; i < a.length(); i++) {
        JSONObject e = a.getJSONObject(i);
        s.rows.add(
            new Protocol.Entry(
                e.getString("key"),
                e.getString("title"),
                e.getString("subtitle"),
                e.getString("kind"),
                e.getJSONObject("raw")));
      }
      return s;
    }
  }

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new androidx.activity.OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                goBack();
              }
            });
    credentials = new SessionStore(this);
    var preferences = getSharedPreferences("settings", 0);
    String device = preferences.getString("device", "");
    if (device.isEmpty()) {
      device = UUID.randomUUID().toString();
      preferences.edit().putString("device", device).apply();
    }
    api = new Api(device, credentials.load());
    buildUi();
    if (saved != null)
      try {
        screen = Screen.read(new JSONObject(saved.getString("screen")));
        JSONArray history = new JSONArray(saved.getString("back", "[]"));
        for (int i = 0; i < history.length(); i++)
          back.addLast(Screen.read(history.getJSONObject(i)));
      } catch (Exception ignored) {
      }
    if (screen == null) screen = home();
    render(false);
    controllerFuture =
        new MediaController.Builder(
                this, new SessionToken(this, new ComponentName(this, PlaybackService.class)))
            .buildAsync();
    controllerFuture.addListener(
        () -> {
          if (destroyed) return;
          try {
            player = controllerFuture.get();
            player.addListener(
                new Player.Listener() {
                  @Override
                  public void onEvents(Player p, Player.Events events) {
                    updatePlayer();
                  }

                  @Override
                  public void onPlayerError(PlaybackException e) {
                    message("播放失败，请检查网络或重新进入作品获取地址。");
                  }
                });
            updatePlayer();
          } catch (Exception e) {
            message("播放服务连接失败，请重新打开应用。");
          }
        },
        command -> handler.post(command));
    handler.post(tick);
    updates = new UpdateUi(this);
    updates.firstRun();
    UpdateService.start(this);
  }

  private void buildUi() {
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(16), dp(8), dp(16), dp(8));
    root.setBackgroundColor(Color.rgb(248, 247, 242));
    if (Build.VERSION.SDK_INT >= 30)
      root.setOnApplyWindowInsetsListener(
          (v, insets) -> {
            android.graphics.Insets safe =
                insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(
                dp(16) + safe.left, dp(8) + safe.top, dp(16) + safe.right, dp(8) + safe.bottom);
            return insets;
          });
    if (Build.VERSION.SDK_INT < 30)
      root.setOnApplyWindowInsetsListener(
          (v, insets) -> {
            v.setPadding(
                dp(16) + insets.getSystemWindowInsetLeft(),
                dp(8) + insets.getSystemWindowInsetTop(),
                dp(16) + insets.getSystemWindowInsetRight(),
                dp(8) + insets.getSystemWindowInsetBottom());
            return insets;
          });
    setContentView(root);
    LinearLayout header = horizontal();
    backButton = button("返回", this::goBack);
    header.addView(backButton);
    heading = text("兔U", 25);
    heading.setTypeface(null, android.graphics.Typeface.BOLD);
    if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
    header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    root.addView(header);
    status = text("选择入口开始浏览", 14);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    root.addView(status);
    content = new LinearLayout(this);
    content.setOrientation(LinearLayout.VERTICAL);
    root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
    now = text("还没有播放内容", 15);
    now.setPadding(0, dp(10), 0, dp(4));
    root.addView(now);
    LinearLayout controls = horizontal();
    addWeight(controls, button("快退15秒", () -> seek(-15000)));
    playButton =
        button(
            "播放",
            () -> {
              if (player == null) return;
              if (player.getMediaItemCount() == 0) {
                message("请先选择章节。");
                return;
              }
              if (player.isPlaying()) player.pause();
              else {
                if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
                player.play();
              }
            });
    addWeight(controls, playButton);
    addWeight(controls, button("快进15秒", () -> seek(15000)));
    root.addView(controls);
    LinearLayout extra = horizontal();
    addWeight(extra, button("播放选项", this::playOptions));
    addWeight(
        extra,
        button(
            "当前进度",
            () -> {
              if (player == null) return;
              message(time(player.getCurrentPosition()) + " / " + time(player.getDuration()));
            }));
    root.addView(extra);
    nav = horizontal();
    addWeight(nav, button("发现", () -> tab(home())));
    addWeight(nav, button("搜索", () -> tab(new Screen("搜索", "searchForm", ""))));
    addWeight(nav, button("我的", () -> tab(mine())));
    root.addView(nav);
  }

  private Screen home() {
    Screen s = new Screen("兔U · 发现", "home", "");
    s.rows.add(entry("recommend", "推荐作品", "按栏目发现喜欢的声音", "route"));
    s.rows.add(entry("categories", "分类浏览", "广播剧、有声书与更多分类", "route"));
    return s;
  }

  private Screen mine() {
    Screen s = new Screen("我的", "mine", "");
    s.rows.add(
        entry(
            "login",
            api.session == null ? "验证码登录" : api.session.name(),
            api.session == null ? "登录后使用已有的购买与会员权限" : "已登录，可切换账号",
            "action"));
    s.rows.add(entry("downloads", "我的下载", "查看下载状态，播放已完成的章节", "action"));
    s.rows.add(entry("history", "最近播放", "重新进入最近收听的作品", "action"));
    s.rows.add(entry("updates", "软件更新", "启动自动检查，代理多线程下载", "action"));
    s.rows.add(entry("permissions", "更新安装权限", "允许安装已验证的兔U新版", "action"));
    if (api.session != null) s.rows.add(entry("logout", "退出账号", "停止播放并清除登录凭据", "action"));
    return s;
  }

  private Protocol.Entry entry(String key, String title, String subtitle, String kind) {
    return new Protocol.Entry(key, title, subtitle, kind, new JSONObject());
  }

  private void capture() {
    if (list != null && screen != null) {
      screen.top = list.getFirstVisiblePosition();
      View v = list.getChildAt(0);
      screen.offset = v == null ? 0 : v.getTop();
    }
  }

  private void cancel() {
    generation++;
    busy = false;
    if (pending != null) pending.cancel(true);
  }

  private void tab(Screen s) {
    cancel();
    back.clear();
    screen = s;
    render(false);
  }

  private void open(Screen s) {
    capture();
    cancel();
    back.push(screen);
    screen = s;
    render(false);
  }

  private void goBack() {
    if (back.isEmpty()) {
      if (!screen.route.equals("home")) tab(home());
      else finish();
      return;
    }
    cancel();
    screen = back.pop();
    render(true);
    message("已返回" + screen.title);
  }

  private void render(boolean restore) {
    heading.setText(screen.title);
    backButton.setVisibility(
        back.isEmpty() && screen.route.equals("home") ? View.GONE : View.VISIBLE);
    content.removeAllViews();
    list = null;
    for (int i = 0; i < nav.getChildCount(); i++) {
      View v = nav.getChildAt(i);
      v.setSelected(
          i == 0
              ? (screen.route.equals("home")
                  || !back.isEmpty() && back.peekLast().route.equals("home"))
              : i == 1
                  ? screen.route.startsWith("search")
                      || !back.isEmpty() && back.peekLast().route.equals("searchForm")
                  : screen.route.equals("mine")
                      || !back.isEmpty() && back.peekLast().route.equals("mine"));
    }
    if (screen.route.equals("searchForm")) {
      TextView label = text("作品名称或关键词", 16);
      content.addView(label);
      EditText query = new EditText(this);
      query.setId(View.generateViewId());
      label.setLabelFor(query.getId());
      query.setSingleLine(true);
      query.setText(screen.arg);
      query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
      content.addView(query);
      Runnable search =
          () -> {
            String q = query.getText().toString().trim();
            if (q.isEmpty()) {
              message("请输入搜索关键词。");
              return;
            }
            screen.arg = q;
            Screen result = new Screen("搜索：" + q, "search", q);
            open(result);
            load(false);
          };
      content.addView(button("搜索作品", search));
      query.setOnEditorActionListener(
          (v, id, event) -> {
            if (id == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
              search.run();
              return true;
            }
            return false;
          });
      return;
    }
    list = new ListView(this);
    list.setDividerHeight(dp(1));
    list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
    list.setId(View.generateViewId());
    list.setAdapter(
        new ArrayAdapter<Protocol.Entry>(this, android.R.layout.simple_list_item_1, screen.rows) {
          @Override
          public View getView(int position, View recycled, android.view.ViewGroup parent) {
            TextView v = (TextView) super.getView(position, recycled, parent);
            v.setTextSize(18);
            v.setTextColor(INK);
            v.setMinHeight(dp(76));
            v.setPadding(dp(10), dp(12), dp(10), dp(12));
            return v;
          }

          @Override
          public long getItemId(int position) {
            return getItem(position).key().hashCode();
          }

          @Override
          public boolean hasStableIds() {
            return true;
          }
        });
    list.setOnItemClickListener(
        (p, v, position, id) -> {
          Protocol.Entry e = screen.rows.get(position);
          screen.focus = e.key();
          activate(e);
        });
    TextView empty = text("暂无内容。可使用下方的加载或刷新。", 17);
    content.addView(empty);
    list.setEmptyView(empty);
    content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    if (Set.of("recommend", "categories", "category", "search", "chapters")
        .contains(screen.route)) {
      LinearLayout actions = horizontal();
      Button refresh = button("刷新", () -> load(false));
      refresh.setEnabled(!busy);
      addWeight(actions, refresh);
      if (screen.more) {
        Button more = button("加载下一页", () -> load(true));
        more.setEnabled(!busy);
        addWeight(actions, more);
      }
      content.addView(actions);
    }
    list.setSelectionFromTop(screen.top, screen.offset);
    if (restore) {
      ListView target = list;
      Screen expected = screen;
      target.post(
          () -> {
            if (screen != expected || list != target) return;
            int index = -1;
            for (int i = 0; i < screen.rows.size(); i++)
              if (screen.rows.get(i).key().equals(screen.focus)) {
                index = i;
                break;
              }
            if (index < 0) return;
            int child = index - target.getFirstVisiblePosition();
            if (child < 0 || child >= target.getChildCount()) {
              target.setSelection(index);
              final int selected = index;
              target.post(() -> focusRow(target, selected));
            } else focusRow(target, index);
          });
    }
  }

  private void focusRow(ListView target, int index) {
    if (target != list) return;
    View row = target.getChildAt(index - target.getFirstVisiblePosition());
    if (row != null) {
      target.setSelection(index);
      row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
    }
  }

  private void activate(Protocol.Entry e) {
    switch (e.kind()) {
      case "route" -> {
        open(new Screen(e.title(), e.key(), ""));
        load(false);
      }
      case "category" -> {
        open(new Screen(e.title(), "category", e.key()));
        load(false);
      }
      case "section" -> {
        Screen s = new Screen(e.title(), "section", "");
        try {
          s.rows = Protocol.albums(e.raw().getJSONArray("children"));
          open(s);
          message(s.rows.size() + " 部作品");
        } catch (Exception ex) {
          message(ex.getMessage());
        }
      }
      case "album" -> {
        long id = Protocol.number(e.raw(), "album_id", "albumId", "id");
        open(new Screen(e.title(), "chapters", String.valueOf(id)));
        load(false);
      }
      case "chapter" -> chapterActions(e);
      case "download" -> downloadActions(e);
      case "action" -> {
        switch (e.key()) {
          case "login" -> login();
          case "logout" ->
              new AlertDialog.Builder(this)
                  .setTitle("退出账号？")
                  .setMessage("停止当前播放，清除本机登录信息。")
                  .setNegativeButton("取消", null)
                  .setPositiveButton(
                      "退出",
                      (d, w) -> {
                        cancel();
                        credentials.clear();
                        api.session = null;
                        if (player != null) {
                          player.stop();
                          player.clearMediaItems();
                        }
                        tab(mine());
                        message("已退出账号");
                      })
                  .show();
          case "downloads" -> downloads();
          case "history" -> history();
          case "updates" -> updates.show();
          case "permissions" -> updates.explainInstallPermission();
        }
      }
    }
  }

  private interface Job<T> {
    T run() throws Exception;
  }

  private <T> void job(Job<T> work, java.util.function.Consumer<T> success) {
    if (busy) return;
    busy = true;
    int ticket = ++generation;
    message("正在加载，请稍候…");
    pending =
        worker.submit(
            () -> {
              try {
                T result = work.run();
                runOnUiThread(
                    () -> {
                      if (destroyed || ticket != generation) return;
                      busy = false;
                      success.accept(result);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (destroyed || ticket != generation) return;
                      busy = false;
                      message(e.getMessage() == null ? "请求失败，请重试。" : e.getMessage());
                      render(false);
                    });
              }
            });
  }

  private record Page(List<Protocol.Entry> rows, boolean more) {}

  private void load(boolean append) {
    if (busy) return;
    Screen target = screen;
    int page = append ? target.page + 1 : 1;
    capture();
    job(
        () -> fetch(target, page),
        result -> {
          if (screen != target) return;
          Set<String> keys = new HashSet<>();
          List<Protocol.Entry> merged = append ? new ArrayList<>(target.rows) : new ArrayList<>();
          for (var e : merged) keys.add(e.key());
          int added = 0;
          for (var e : result.rows)
            if (keys.add(e.key())) {
              merged.add(e);
              added++;
            }
          target.rows = merged;
          target.page = page;
          target.more = result.more && added > 0;
          if (!append) {
            target.top = 0;
            target.offset = 0;
          }
          render(false);
          message(
              merged.isEmpty()
                  ? "没有找到内容"
                  : "已加载 " + merged.size() + " 项" + (target.more ? "，可加载下一页" : "，已全部加载"));
        });
  }

  private Page fetch(Screen s, int page) throws Exception {
    String url =
        switch (s.route) {
          case "recommend" ->
              Api.CONTENT
                  + "v1/album/audioDramaRecPage?userId="
                  + (api.session == null ? 0 : api.session.id());
          case "categories" -> Api.AUTH + "v1/album/search/condition";
          case "category" ->
              Api.CONTENT
                  + "v1/album/index/byCate?album_sort_id="
                  + Api.encode(s.arg)
                  + "&page="
                  + page
                  + "&pageSize=20"
                  + api.user();
          case "search" ->
              Api.CONTENT
                  + "v1/search/all?keyword="
                  + Api.encode(s.arg)
                  + "&page="
                  + page
                  + "&pageSize=20"
                  + api.user();
          case "chapters" ->
              Api.CONTENT
                  + "v1/album/sound/index?albumId="
                  + Api.encode(s.arg)
                  + "&page="
                  + page
                  + "&pageSize=50&sort=0"
                  + api.user();
          default -> throw new IllegalArgumentException("未知页面");
        };
    Object data = Protocol.data(api.get(url));
    List<Protocol.Entry> rows = new ArrayList<>();
    boolean more = false;
    if (s.route.equals("recommend")) {
      JSONArray a = ((JSONObject) data).getJSONArray("data");
      for (int i = 0; i < a.length(); i++) {
        JSONObject o = a.getJSONObject(i);
        rows.add(
            new Protocol.Entry(
                "section:" + i,
                Protocol.text(o, "title"),
                Protocol.text(o, "recommend_text"),
                "section",
                o));
      }
    } else if (s.route.equals("categories")) {
      JSONArray a = ((JSONObject) data).getJSONArray("cond");
      for (int i = 0; i < a.length(); i++) {
        JSONObject condition = a.getJSONObject(i);
        if (Protocol.text(condition, "field").equals("album_sort_id")) {
          JSONArray values = condition.getJSONArray("data");
          for (int j = 0; j < values.length(); j++) {
            JSONObject o = values.getJSONObject(j);
            rows.add(
                new Protocol.Entry(
                    Protocol.text(o, "value"), Protocol.text(o, "name"), "浏览作品", "category", o));
          }
        }
      }
    } else if (s.route.equals("chapters")) {
      JSONArray a =
          data instanceof JSONArray ? (JSONArray) data : ((JSONObject) data).optJSONArray("data");
      if (a == null) a = ((JSONObject) data).optJSONArray("list");
      if (a == null) a = ((JSONObject) data).optJSONArray("items");
      if (a == null) throw new JSONException("章节列表格式无法识别");
      for (int i = 0; i < a.length(); i++) {
        JSONObject o = a.getJSONObject(i);
        Protocol.Chapter c = Protocol.chapter(o);
        if (c.id() > 0)
          rows.add(new Protocol.Entry("chapter:" + c.id(), c.title(), c.access(), "chapter", o));
      }
      long total = data instanceof JSONObject ? Protocol.number((JSONObject) data, "total") : 0;
      more = a.length() > 0 && (total > 0 ? page * 50 < total : a.length() >= 50);
    } else {
      JSONObject o = (JSONObject) data;
      JSONArray a = o.optJSONArray(s.route.equals("search") ? "albums" : "data");
      if (a == null && s.route.equals("search")) a = new JSONArray();
      rows.addAll(Protocol.albums(a));
      if (s.route.equals("search") && page == 1 && o.optJSONObject("album") != null)
        rows.addAll(Protocol.albums(new JSONArray().put(o.getJSONObject("album"))));
      long total = Protocol.number(o, "albumTotal", "total");
      more = a.length() > 0 && (total > 0 ? page * 20 < total : a.length() >= 20);
    }
    return new Page(rows, more);
  }

  private void chapterActions(Protocol.Entry e) {
    Protocol.Chapter c = Protocol.chapter(e.raw());
    String[] actions = c.downloadable() ? new String[] {"播放", "下载本章"} : new String[] {"播放"};
    new AlertDialog.Builder(this)
        .setTitle(c.title())
        .setItems(
            actions,
            (d, which) -> {
              if (which == 0) playChapter(c);
              else download(c);
            })
        .setNegativeButton("取消", null)
        .setOnDismissListener(d -> restoreCurrent())
        .show();
  }

  private void restoreCurrent() {
    if (list != null) {
      ListView target = list;
      for (int i = 0; i < screen.rows.size(); i++)
        if (screen.rows.get(i).key().equals(screen.focus)) {
          final int n = i;
          target.post(() -> focusRow(target, n));
          break;
        }
    }
  }

  private void playChapter(Protocol.Chapter c) {
    if (player == null) {
      message("播放服务尚未就绪，请稍后重试。");
      return;
    }
    if (c.locked()) {
      message("此章节需要购买或会员权限，请登录有权限的账号。");
      return;
    }
    if (c.url().isEmpty()) {
      message("此章节未提供有效播放地址，请刷新后重试。");
      return;
    }
    MediaItem.Builder item =
        new MediaItem.Builder()
            .setMediaId("chapter:" + c.id())
            .setUri(c.url())
            .setMediaMetadata(
                new MediaMetadata.Builder().setTitle(c.title()).setArtist(screen.title).build());
    if (c.trial())
      item.setClippingConfiguration(
          new MediaItem.ClippingConfiguration.Builder()
              .setStartPositionMs(0)
              .setEndPositionMs(c.trialMs())
              .build());
    player.setMediaItem(item.build());
    player.prepare();
    player.play();
    message(c.trial() ? "正在播放试听，最多 " + c.trialMs() / 1000 + " 秒" : "正在准备播放");
    remember();
  }

  private void remember() {
    try {
      JSONArray old = new JSONArray(getSharedPreferences("library", 0).getString("history", "[]"));
      JSONArray a = new JSONArray();
      a.put(new JSONObject().put("id", screen.arg).put("name", screen.title));
      for (int i = 0; i < old.length() && a.length() < 30; i++) {
        JSONObject o = old.getJSONObject(i);
        if (!o.optString("id").equals(screen.arg)) a.put(o);
      }
      getSharedPreferences("library", 0).edit().putString("history", a.toString()).apply();
    } catch (Exception ignored) {
    }
  }

  private void history() {
    Screen s = new Screen("最近播放", "history", "");
    try {
      JSONArray a = new JSONArray(getSharedPreferences("library", 0).getString("history", "[]"));
      s.rows = Protocol.albums(a);
      open(s);
      message(s.rows.isEmpty() ? "还没有播放记录" : "选择作品查看章节");
    } catch (Exception e) {
      message("播放记录无法读取");
    }
  }

  private void seek(long delta) {
    if (player == null || player.getMediaItemCount() == 0) return;
    long end = player.getDuration();
    long position = Math.max(0, player.getCurrentPosition() + delta);
    if (end != C.TIME_UNSET) position = Math.min(position, end);
    player.seekTo(position);
  }

  private void updatePlayer() {
    if (player == null) return;
    CharSequence title = player.getMediaMetadata().title;
    now.setText(title == null ? "还没有播放内容" : title);
    playButton.setText(player.isPlaying() ? "暂停" : "播放");
  }

  private final Runnable tick =
      new Runnable() {
        public void run() {
          if (destroyed) return;
          long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
          if (resumed && updates != null) updates.maybePrompt();
          if (end > 0 && System.currentTimeMillis() >= end) {
            if (player != null) player.pause();
            getSharedPreferences("settings", 0).edit().remove("sleepEnd").apply();
            message("定时已到，播放已暂停");
          }
          handler.postDelayed(this, 1000);
        }
      };

  private void playOptions() {
    new AlertDialog.Builder(this)
        .setTitle("播放选项")
        .setItems(
            new String[] {"播放速度", "定时关闭"},
            (d, n) -> {
              if (n == 0) {
                String[] labels = {"0.75 倍", "1.0 倍", "1.25 倍", "1.5 倍", "2.0 倍"};
                new AlertDialog.Builder(this)
                    .setTitle("播放速度")
                    .setItems(
                        labels,
                        (x, i) -> {
                          if (player != null) {
                            player.setPlaybackSpeed(new float[] {.75f, 1f, 1.25f, 1.5f, 2f}[i]);
                            message("播放速度 " + labels[i]);
                          }
                        })
                    .show();
              } else
                new AlertDialog.Builder(this)
                    .setTitle("定时关闭")
                    .setItems(
                        new String[] {"15 分钟", "30 分钟", "60 分钟", "取消定时"},
                        (x, i) -> {
                          long end =
                              i == 3
                                  ? 0
                                  : System.currentTimeMillis() + new int[] {15, 30, 60}[i] * 60000L;
                          getSharedPreferences("settings", 0)
                              .edit()
                              .putLong("sleepEnd", end)
                              .apply();
                          message(i == 3 ? "已取消定时" : "已设置定时关闭");
                        })
                    .show();
            })
        .show();
  }

  private void download(Protocol.Chapter c) {
    if (!c.downloadable()) {
      message("此章节不支持下载。");
      return;
    }
    try {
      String path = android.net.Uri.parse(c.download()).getPath();
      String extension =
          path != null && path.toLowerCase(Locale.ROOT).endsWith(".flac") ? ".flac" : ".mp3";
      DownloadManager.Request request =
          new DownloadManager.Request(android.net.Uri.parse(c.download()))
              .setTitle(c.title())
              .setDescription("兔U · " + screen.title)
              .setNotificationVisibility(
                  DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
              .setDestinationInExternalFilesDir(
                  this, Environment.DIRECTORY_MUSIC, c.id() + extension);
      long id = ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(request);
      getSharedPreferences("downloads", 0).edit().putString(String.valueOf(id), c.title()).apply();
      message("已加入下载，可在我的下载中查看。");
    } catch (Exception e) {
      message("无法创建下载任务：" + e.getMessage());
    }
  }

  private void downloads() {
    Screen s = new Screen("我的下载", "downloads", "");
    DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
    for (var item : getSharedPreferences("downloads", 0).getAll().entrySet())
      try (Cursor c =
          manager.query(new DownloadManager.Query().setFilterById(Long.parseLong(item.getKey())))) {
        if (c != null && c.moveToFirst()) {
          int state = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
          long done =
              c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
          long total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
          String label =
              switch (state) {
                case DownloadManager.STATUS_SUCCESSFUL -> "已完成";
                case DownloadManager.STATUS_FAILED -> "下载失败，可移除后重新下载";
                case DownloadManager.STATUS_PAUSED -> "已暂停，等待系统重试";
                default -> "正在下载" + (total > 0 ? " " + (done * 100 / total) + "%" : "");
              };
          s.rows.add(
              new Protocol.Entry(
                  item.getKey(),
                  String.valueOf(item.getValue()),
                  label,
                  "download",
                  new JSONObject().put("state", state)));
        }
      } catch (Exception ignored) {
      }
    s.rows.add(entry("downloads", "刷新下载状态", "手动更新列表，避免读屏焦点被进度打断", "action"));
    if (screen.route.equals("downloads")) {
      screen = s;
      render(false);
    } else open(s);
    message("下载保存在应用专属目录，卸载应用会删除文件。");
  }

  private void downloadActions(Protocol.Entry e) {
    long id = Long.parseLong(e.key());
    DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
    new AlertDialog.Builder(this)
        .setTitle(e.title())
        .setItems(
            e.raw().optInt("state") == DownloadManager.STATUS_SUCCESSFUL
                ? new String[] {"离线播放", "删除下载"}
                : new String[] {"取消并移除"},
            (d, n) -> {
              if (e.raw().optInt("state") == DownloadManager.STATUS_SUCCESSFUL && n == 0) {
                android.net.Uri uri = manager.getUriForDownloadedFile(id);
                if (uri == null || player == null) {
                  message("文件不可用，请重新下载。");
                  return;
                }
                player.setMediaItem(
                    new MediaItem.Builder()
                        .setUri(uri)
                        .setMediaMetadata(new MediaMetadata.Builder().setTitle(e.title()).build())
                        .build());
                player.prepare();
                player.play();
              } else
                new AlertDialog.Builder(this)
                    .setTitle("移除下载？")
                    .setMessage("任务和已下载文件将被删除。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton(
                        "移除",
                        (x, w) -> {
                          manager.remove(id);
                          getSharedPreferences("downloads", 0).edit().remove(e.key()).apply();
                          downloads();
                        })
                    .show();
            })
        .setNegativeButton("关闭", null)
        .show();
  }

  private void login() {
    LinearLayout form = new LinearLayout(this);
    form.setOrientation(LinearLayout.VERTICAL);
    form.setPadding(dp(20), dp(8), dp(20), dp(8));
    EditText mobile = field(form, "手机号", InputType.TYPE_CLASS_PHONE);
    EditText code = field(form, "短信验证码", InputType.TYPE_CLASS_NUMBER);
    TextView feedback = text("仅在点击获取验证码时发送短信。", 14);
    feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    form.addView(feedback);
    Button send = button("获取验证码", () -> {});
    form.addView(send);
    AlertDialog dialog =
        new AlertDialog.Builder(this)
            .setTitle("登录兔U")
            .setView(form)
            .setNegativeButton("取消", null)
            .setPositiveButton("登录", null)
            .create();
    dialog.show();
    Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
    final boolean[] inFlight = {false};
    Runnable countdown =
        new Runnable() {
          public void run() {
            if (!dialog.isShowing() || destroyed) return;
            long remain =
                Math.max(
                    0,
                    (getSharedPreferences("settings", 0).getLong("smsEnd", 0)
                            - System.currentTimeMillis()
                            + 999)
                        / 1000);
            send.setText(remain > 0 ? remain + " 秒后重发" : "获取验证码");
            send.setEnabled(!inFlight[0] && remain == 0);
            handler.postDelayed(this, 1000);
          }
        };
    handler.post(countdown);
    java.util.function.Consumer<Boolean> invoke =
        signIn -> {
          String phone = mobile.getText().toString().trim(), sms = code.getText().toString().trim();
          if (!phone.matches("1[0-9]{10}")) {
            feedback.setText("请输入 11 位手机号。");
            return;
          }
          if (signIn && !sms.matches("[0-9]{4,8}")) {
            feedback.setText("请输入 4 至 8 位验证码。");
            return;
          }
          if (inFlight[0]) return;
          inFlight[0] = true;
          submit.setEnabled(false);
          send.setEnabled(false);
          feedback.setText(signIn ? "正在登录…" : "正在请求验证码…");
          worker.submit(
              () -> {
                try {
                  Protocol.Session session = null;
                  if (signIn) {
                    session =
                        Protocol.login(
                            api.post(
                                "v1/user/login/pwdOrCode",
                                Map.of(
                                    "mobile",
                                    phone,
                                    "code",
                                    sms,
                                    "password",
                                    "",
                                    "type",
                                    "android",
                                    "channel",
                                    "1",
                                    "deviceId",
                                    api.device)));
                  } else {
                    Object response =
                        api.post(
                            "v1/user/send/msgcode",
                            Map.of("account", phone, "scene", "1", "sendType", "1"));
                    for (int i = 0; i < 4 && response instanceof JSONObject; i++) {
                      Object next = Protocol.data((JSONObject) response);
                      if (next == response) break;
                      response = next;
                    }
                    getSharedPreferences("settings", 0)
                        .edit()
                        .putLong("smsEnd", System.currentTimeMillis() + 60000)
                        .apply();
                  }
                  Protocol.Session result = session;
                  runOnUiThread(
                      () -> {
                        if (destroyed || !dialog.isShowing()) return;
                        inFlight[0] = false;
                        submit.setEnabled(true);
                        if (result != null) {
                          try {
                            credentials.save(result);
                            cancel();
                            api.session = result;
                            if (player != null) {
                              player.stop();
                              player.clearMediaItems();
                            }
                            dialog.dismiss();
                            tab(mine());
                            message("登录成功");
                          } catch (Exception e) {
                            feedback.setText("无法安全保存登录凭据，请重试。");
                          }
                        } else feedback.setText("验证码已发送，请查收短信。");
                      });
                } catch (Exception e) {
                  runOnUiThread(
                      () -> {
                        if (destroyed || !dialog.isShowing()) return;
                        inFlight[0] = false;
                        submit.setEnabled(true);
                        feedback.setText(e.getMessage() == null ? "请求失败，请稍后重试" : e.getMessage());
                      });
                }
              });
        };
    send.setOnClickListener(v -> invoke.accept(false));
    submit.setOnClickListener(v -> invoke.accept(true));
    dialog.setOnDismissListener(
        d -> {
          handler.removeCallbacks(countdown);
          restoreCurrent();
        });
  }

  private EditText field(LinearLayout parent, String title, int type) {
    TextView label = text(title, 16);
    parent.addView(label);
    EditText field = new EditText(this);
    field.setId(View.generateViewId());
    label.setLabelFor(field.getId());
    field.setInputType(type);
    field.setSingleLine(true);
    field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    parent.addView(field);
    return field;
  }

  private TextView text(String value, int size) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(INK);
    return t;
  }

  private Button button(String title, Runnable action) {
    Button b = new Button(this);
    b.setText(title);
    b.setTextColor(GREEN);
    b.setTextSize(14);
    b.setAllCaps(false);
    b.setMinHeight(dp(48));
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private LinearLayout horizontal() {
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    return row;
  }

  private void addWeight(LinearLayout row, View child) {
    row.addView(child, new LinearLayout.LayoutParams(0, -2, 1));
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  private void message(String value) {
    status.setText(value);
  }

  private String time(long ms) {
    if (ms < 0) return "未知";
    long seconds = ms / 1000;
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    capture();
    try {
      state.putString("screen", screen.json().toString());
      JSONArray a = new JSONArray();
      for (Screen s : back) a.put(s.json());
      state.putString("back", a.toString());
    } catch (Exception ignored) {
    }
    super.onSaveInstanceState(state);
  }

  @Override
  protected void onDestroy() {
    destroyed = true;
    cancel();
    handler.removeCallbacksAndMessages(null);
    worker.shutdownNow();
    if (controllerFuture != null) MediaController.releaseFuture(controllerFuture);
    super.onDestroy();
  }

  @Override
  protected void onResume() {
    super.onResume();
    resumed = true;
  }

  @Override
  protected void onPause() {
    resumed = false;
    super.onPause();
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
    if (request == UpdateUi.NOTIFICATION_PERMISSION && updates != null)
      updates.explainInstallPermission();
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == UpdateUi.INSTALL_PERMISSION && updates != null) updates.returnedFromSettings();
  }
}
