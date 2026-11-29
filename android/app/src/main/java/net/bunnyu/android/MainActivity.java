package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.*;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.session.*;
import androidx.media3.session.MediaController;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends androidx.activity.ComponentActivity {
  private static final int BG = 0xFFFAF9F6;
  private static final int SURFACE = 0xFFFFFFFF;
  private static final int SUBTLE_BG = 0xFFF1F0EB;
  private static final int DIVIDER = 0xFFE6E4DF;
  private static final int INK = 0xFF1A1D1B;
  private static final int MUTED = 0xFF757A76;
  private static final int LOCKED = 0xFFA3A7A4;
  private static final int ACCENT = 0xFF2B5B42;
  private static final int ACCENT_SOFT = 0xFFE6EFEA;
  private static final int DANGER = 0xFFB3261E;
  private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

  private final ExecutorService worker = Executors.newFixedThreadPool(2);
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final ArrayDeque<Screen> back = new ArrayDeque<>();
  private final Map<String, Screen> rootCache = new HashMap<>();

  private Api api;
  private SessionStore credentials;
  private MediaController player;
  private ListenableFuture<MediaController> controllerFuture;

  private LinearLayout root, headerBar, searchHeader, miniPlayer, navBar;
  private FrameLayout content;
  private View headerDivider, navDivider;
  private TextView backBtn, heading, emptyView, miniTitle, miniPlayBtn;
  private EditText searchInput;
  private ListView list;
  private BaseAdapter adapter;

  private Screen screen;
  private int generation = 0;
  private boolean destroyed = false, busy = false, resumed = false;
  private Future<?> pending;
  private UpdateUi updates;

  // Sheet references when Now Playing sheet is open
  private Dialog nowPlayingDialog;
  private SeekBar sheetSeek;
  private TextView sheetPos, sheetDur, sheetPlayBtn, sheetSpeedBtn, sheetTimerBtn;
  private boolean draggingSeek = false;

  private static final class Screen {
    String title, route, arg, focus = "", error = null;
    int page = 0, top = 0, offset = 0;
    boolean more = false, loaded = false, autoPageFailed = false;
    List<Protocol.Entry> rows = new ArrayList<>();

    Screen(String title, String route, String arg) {
      this.title = title;
      this.route = route;
      this.arg = arg;
    }

    boolean isRoot() {
      return Set.of("recommend", "categories", "search", "mine").contains(route);
    }

    JSONObject json() throws JSONException {
      JSONArray a = new JSONArray();
      for (var e : rows)
        a.put(
            new JSONObject()
                .put("key", e.key())
                .put("title", e.title())
                .put("subtitle", e.subtitle())
                .put("meta", e.meta())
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
          .put("loaded", loaded)
          .put("rows", a);
    }

    static Screen read(JSONObject o) throws JSONException {
      Screen s = new Screen(o.getString("title"), o.getString("route"), o.getString("arg"));
      s.focus = o.optString("focus");
      s.page = o.optInt("page");
      s.top = o.optInt("top");
      s.offset = o.optInt("offset");
      s.more = o.optBoolean("more");
      s.loaded = o.optBoolean("loaded");
      JSONArray a = o.getJSONArray("rows");
      for (int i = 0; i < a.length(); i++) {
        JSONObject e = a.getJSONObject(i);
        s.rows.add(
            new Protocol.Entry(
                e.getString("key"),
                e.getString("title"),
                e.optString("subtitle"),
                e.optString("meta"),
                e.getString("kind"),
                e.getJSONObject("raw")));
      }
      return s;
    }
  }

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    if (Build.VERSION.SDK_INT >= 27) {
      View decor = getWindow().getDecorView();
      decor.setSystemUiVisibility(
          decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }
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
    updates = new UpdateUi(this);
    buildUi();

    if (saved != null) {
      try {
        screen = Screen.read(new JSONObject(saved.getString("screen")));
        if (screen.isRoot()) rootCache.put(screen.route, screen);
        JSONArray history = new JSONArray(saved.getString("back", "[]"));
        for (int i = 0; i < history.length(); i++)
          back.addLast(Screen.read(history.getJSONObject(i)));
      } catch (Exception ignored) {
      }
    }
    if (screen == null) {
      screen = rootScreen("recommend");
    }
    render(false);
    if ((screen.route.equals("recommend") || screen.route.equals("categories")) && !screen.loaded) {
      load(false);
    }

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
                    updatePlayerUi();
                  }

                  @Override
                  public void onPlayerError(PlaybackException e) {
                    toast("播放失败，请检查网络或刷新重试");
                  }
                });
            updatePlayerUi();
          } catch (Exception e) {
            toast("播放服务启动失败");
          }
        },
        handler::post);

    handler.post(tick);
    if (api.session != null) syncAccountProfile(null, false);
    updates.firstRun();
    UpdateService.checkQuietly(
        this,
        () ->
            runOnUiThread(
                () -> {
                  if (!destroyed && screen != null && screen.route.equals("mine")) {
                    refreshMine();
                  }
                }));
  }

  private void buildUi() {
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(BG);
    if (Build.VERSION.SDK_INT >= 30) {
      root.setOnApplyWindowInsetsListener(
          (v, insets) -> {
            android.graphics.Insets safe =
                insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
          });
    } else {
      root.setOnApplyWindowInsetsListener(
          (v, insets) -> {
            v.setPadding(
                insets.getSystemWindowInsetLeft(),
                insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(),
                insets.getSystemWindowInsetBottom());
            return insets;
          });
    }
    setContentView(root);

    // Top Header (standard title / back)
    headerBar = new LinearLayout(this);
    headerBar.setOrientation(LinearLayout.HORIZONTAL);
    headerBar.setGravity(Gravity.CENTER_VERTICAL);
    headerBar.setMinimumHeight(dp(52));
    headerBar.setPadding(dp(16), dp(4), dp(16), dp(4));

    backBtn = new TextView(this);
    backBtn.setText("‹ 返回");
    backBtn.setContentDescription("返回");
    backBtn.setTextSize(16);
    backBtn.setTypeface(MEDIUM);
    backBtn.setTextColor(ACCENT);
    backBtn.setGravity(Gravity.CENTER_VERTICAL);
    backBtn.setMinHeight(dp(48));
    backBtn.setPadding(0, 0, dp(14), 0);
    backBtn.setBackground(ripple(Color.TRANSPARENT, 8));
    backBtn.setOnClickListener(v -> goBack());
    headerBar.addView(backBtn);

    heading = new TextView(this);
    heading.setTextSize(19);
    heading.setTypeface(MEDIUM);
    heading.setTextColor(INK);
    heading.setSingleLine(true);
    heading.setEllipsize(TextUtils.TruncateAt.END);
    if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
    headerBar.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    root.addView(headerBar);

    // Inline Search Header (only shown on Search tab)
    searchHeader = new LinearLayout(this);
    searchHeader.setOrientation(LinearLayout.HORIZONTAL);
    searchHeader.setGravity(Gravity.CENTER_VERTICAL);
    searchHeader.setMinimumHeight(dp(54));
    searchHeader.setPadding(dp(16), dp(7), dp(16), dp(7));
    searchHeader.setVisibility(View.GONE);

    searchInput = new EditText(this);
    searchInput.setHint("搜索作品");
    searchInput.setHintTextColor(MUTED);
    searchInput.setTextColor(INK);
    searchInput.setTextSize(15.5f);
    searchInput.setSingleLine(true);
    searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
    searchInput.setBackground(rounded(SUBTLE_BG, 20, 0, 0));
    searchInput.setPadding(dp(16), dp(8), dp(16), dp(8));
    searchInput.setMinHeight(dp(40));
    LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, -2, 1);
    inputLp.rightMargin = dp(10);
    searchHeader.addView(searchInput, inputLp);

    Runnable runSearch =
        () -> {
          String q = searchInput.getText().toString().trim();
          if (q.isEmpty()) return;
          hideKeyboard(searchInput);
          Screen s = rootScreen("search");
          s.arg = q;
          s.page = 0;
          s.more = false;
          s.rows.clear();
          s.loaded = false;
          screen = s;
          load(false);
        };
    TextView searchBtn = pillButton("搜索", ACCENT, Color.WHITE, 14, 16, 40, runSearch);
    searchHeader.addView(searchBtn);
    searchInput.setOnEditorActionListener(
        (v, id, event) -> {
          if (id == EditorInfo.IME_ACTION_SEARCH) {
            runSearch.run();
            return true;
          }
          return false;
        });
    root.addView(searchHeader);

    headerDivider = hairline();
    root.addView(headerDivider);

    // Content container (ListView + quiet empty/retry state)
    content = new FrameLayout(this);
    root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));

    emptyView = new TextView(this);
    emptyView.setTextSize(14.5f);
    emptyView.setTextColor(MUTED);
    emptyView.setGravity(Gravity.CENTER);
    emptyView.setPadding(dp(24), dp(24), dp(24), dp(24));
    FrameLayout.LayoutParams emptyLp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
    content.addView(emptyView, emptyLp);

    list = new ListView(this);
    list.setDivider(new ColorDrawable(DIVIDER));
    list.setDividerHeight(1);
    list.setSelector(ripple(Color.TRANSPARENT, 0));
    list.setOverScrollMode(View.OVER_SCROLL_NEVER);
    adapter = createAdapter();
    list.setAdapter(adapter);
    list.setEmptyView(emptyView);
    list.setOnItemClickListener(
        (p, v, position, id) -> {
          if (position < 0 || position >= screen.rows.size()) return;
          Protocol.Entry e = screen.rows.get(position);
          screen.focus = e.key();
          activate(e);
        });
    list.setOnItemLongClickListener(
        (p, v, position, id) -> {
          if (position < 0 || position >= screen.rows.size()) return false;
          Protocol.Entry e = screen.rows.get(position);
          screen.focus = e.key();
          return longActivate(e);
        });
    list.setOnScrollListener(
        new AbsListView.OnScrollListener() {
          @Override
          public void onScrollStateChanged(AbsListView view, int state) {}

          @Override
          public void onScroll(
              AbsListView view, int firstVisible, int visibleCount, int totalCount) {
            if (screen == null || !screen.more || busy || totalCount == 0) return;
            if (firstVisible + visibleCount < totalCount - 5) {
              screen.autoPageFailed = false;
              return;
            }
            if (!screen.autoPageFailed) {
              load(true);
            }
          }
        });
    content.addView(list, new FrameLayout.LayoutParams(-1, -1));

    // Sleek Mini Player (hidden when idle)
    miniPlayer = new LinearLayout(this);
    miniPlayer.setOrientation(LinearLayout.HORIZONTAL);
    miniPlayer.setGravity(Gravity.CENTER_VERTICAL);
    miniPlayer.setBackground(rounded(SUBTLE_BG, 14, 1, 0xFFE0DFD9));
    miniPlayer.setPadding(dp(14), dp(6), dp(8), dp(6));
    miniPlayer.setMinimumHeight(dp(52));
    miniPlayer.setVisibility(View.GONE);
    LinearLayout.LayoutParams miniLp = new LinearLayout.LayoutParams(-1, -2);
    miniLp.setMargins(dp(12), dp(6), dp(12), dp(6));

    miniTitle = new TextView(this);
    miniTitle.setTextSize(14.5f);
    miniTitle.setTypeface(MEDIUM);
    miniTitle.setTextColor(INK);
    miniTitle.setSingleLine(true);
    miniTitle.setEllipsize(TextUtils.TruncateAt.END);
    miniTitle.setMinHeight(dp(44));
    miniTitle.setGravity(Gravity.CENTER_VERTICAL);
    miniTitle.setPadding(0, 0, dp(10), 0);
    miniTitle.setOnClickListener(v -> showNowPlaying());
    miniPlayer.addView(miniTitle, new LinearLayout.LayoutParams(0, -2, 1));

    miniPlayBtn =
        pillButton(
            "暂停",
            ACCENT,
            Color.WHITE,
            13.5f,
            16,
            36,
            () -> {
              if (player == null || player.getMediaItemCount() == 0) return;
              if (player.isPlaying()) player.pause();
              else {
                if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
                player.play();
              }
            });
    miniPlayer.addView(miniPlayBtn);
    root.addView(miniPlayer, miniLp);

    // Bottom Navigation (only shown on root tabs)
    navDivider = hairline();
    root.addView(navDivider);

    navBar = new LinearLayout(this);
    navBar.setOrientation(LinearLayout.HORIZONTAL);
    navBar.setGravity(Gravity.CENTER);
    navBar.setMinimumHeight(dp(52));
    navBar.setPadding(dp(8), dp(4), dp(8), dp(4));
    String[][] tabs = {
      {"recommend", "推荐"}, {"categories", "分类"}, {"search", "搜索"}, {"mine", "我的"}
    };
    for (String[] t : tabs) {
      String route = t[0], label = t[1];
      TextView tab = new TextView(this);
      tab.setText(label);
      tab.setTag(route);
      tab.setTextSize(15);
      tab.setGravity(Gravity.CENTER);
      tab.setMinHeight(dp(42));
      tab.setOnClickListener(v -> switchTab(route));
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
      lp.setMargins(dp(4), 0, dp(4), 0);
      navBar.addView(tab, lp);
    }
    root.addView(navBar);
  }

  private Screen rootScreen(String route) {
    if (route.equals("mine")) {
      Screen m = buildMine();
      rootCache.put("mine", m);
      return m;
    }
    return rootCache.computeIfAbsent(
        route,
        r ->
            switch (r) {
              case "recommend" -> new Screen("推荐", "recommend", "");
              case "categories" -> new Screen("分类", "categories", "");
              case "search" -> new Screen("搜索", "search", "");
              default -> buildMine();
            });
  }

  private Screen buildMine() {
    Screen s = new Screen("我的", "mine", "");
    s.loaded = true;
    if (api.session == null) {
      s.rows.add(new Protocol.Entry("login", "登录账号", "", "", "action", new JSONObject()));
    } else {
      s.rows.add(
          new Protocol.Entry(
              "account",
              api.session.displayName(),
              api.session.summarySubtitle(),
              "详情",
              "action",
              new JSONObject()));
    }
    s.rows.add(new Protocol.Entry("history", "最近播放", "", "", "action", new JSONObject()));
    s.rows.add(new Protocol.Entry("downloads", "我的下载", "", "", "action", new JSONObject()));
    String ver = UpdateService.installedName(this);
    String updateMeta =
        updates != null && updates.hasReadyUpdate() ? "点击安装新版" : (ver.isEmpty() ? "" : "v" + ver);
    s.rows.add(new Protocol.Entry("updates", "检查更新", "", updateMeta, "action", new JSONObject()));
    return s;
  }

  private void refreshMine() {
    Screen updated = buildMine();
    rootCache.put("mine", updated);
    if (screen != null && screen.route.equals("mine")) {
      screen = updated;
      adapter.notifyDataSetChanged();
    }
  }

  private void switchTab(String route) {
    capture();
    cancel();
    back.clear();
    screen = rootScreen(route);
    render(false);
    if ((route.equals("recommend") || route.equals("categories")) && !screen.loaded) {
      load(false);
    } else if (route.equals("mine")
        && api.session != null
        && api.session.nickname().isEmpty()) {
      syncAccountProfile(null, false);
    }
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
      if (!screen.route.equals("recommend")) {
        switchTab("recommend");
      } else {
        finish();
      }
      return;
    }
    cancel();
    screen = back.pop();
    if (screen.route.equals("mine")) {
      Screen fresh = buildMine();
      fresh.focus = screen.focus;
      fresh.top = screen.top;
      fresh.offset = screen.offset;
      screen = fresh;
      rootCache.put("mine", screen);
    }
    render(true);
  }

  private void render(boolean restore) {
    boolean isSearchRoot = screen.route.equals("search") && back.isEmpty();
    headerBar.setVisibility(isSearchRoot ? View.GONE : View.VISIBLE);
    searchHeader.setVisibility(isSearchRoot ? View.VISIBLE : View.GONE);
    if (isSearchRoot) {
      if (!searchInput.getText().toString().equals(screen.arg)) {
        searchInput.setText(screen.arg);
        searchInput.setSelection(screen.arg.length());
      }
    } else {
      hideKeyboard(searchInput);
      heading.setText(screen.title);
      backBtn.setVisibility(back.isEmpty() && screen.isRoot() ? View.GONE : View.VISIBLE);
    }

    boolean showTabs = back.isEmpty() && screen.isRoot();
    navDivider.setVisibility(showTabs ? View.VISIBLE : View.GONE);
    navBar.setVisibility(showTabs ? View.VISIBLE : View.GONE);
    if (showTabs) {
      for (int i = 0; i < navBar.getChildCount(); i++) {
        TextView t = (TextView) navBar.getChildAt(i);
        boolean active = screen.route.equals(t.getTag());
        t.setSelected(active);
        t.setTextColor(active ? ACCENT : MUTED);
        t.setTypeface(active ? MEDIUM : Typeface.DEFAULT);
        t.setBackground(active ? rounded(ACCENT_SOFT, 18, 0, 0) : ripple(Color.TRANSPARENT, 18));
      }
    }

    updateEmptyState();
    adapter.notifyDataSetChanged();
    list.setSelectionFromTop(screen.top, screen.offset);

    if (restore) {
      Screen expected = screen;
      list.post(
          () -> {
            if (screen != expected) return;
            int index = -1;
            for (int i = 0; i < screen.rows.size(); i++) {
              if (screen.rows.get(i).key().equals(screen.focus)) {
                index = i;
                break;
              }
            }
            if (index < 0) return;
            int child = index - list.getFirstVisiblePosition();
            if (child < 0 || child >= list.getChildCount()) {
              list.setSelection(index);
              final int selected = index;
              list.post(() -> focusRow(selected));
            } else {
              focusRow(index);
            }
          });
    }
  }

  private void updateEmptyState() {
    emptyView.setOnClickListener(null);
    emptyView.setClickable(false);
    if (busy && screen.rows.isEmpty()) {
      emptyView.setText("加载中…");
      emptyView.setTextColor(MUTED);
    } else if (screen.error != null && screen.rows.isEmpty()) {
      emptyView.setText("加载失败，点击重试");
      emptyView.setTextColor(ACCENT);
      emptyView.setOnClickListener(v -> load(false));
    } else if (screen.route.equals("search") && screen.arg.isEmpty()) {
      emptyView.setText("");
    } else if (screen.route.equals("downloads")) {
      emptyView.setText("暂无下载");
      emptyView.setTextColor(MUTED);
    } else if (screen.route.equals("history")) {
      emptyView.setText("暂无播放记录");
      emptyView.setTextColor(MUTED);
    } else if (screen.loaded) {
      emptyView.setText("暂无内容");
      emptyView.setTextColor(MUTED);
    } else {
      emptyView.setText("");
    }
  }

  private void focusRow(int index) {
    View row = list.getChildAt(index - list.getFirstVisiblePosition());
    if (row != null) {
      list.setSelection(index);
      row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
    }
  }

  private static final class RowHolder {
    TextView title, subtitle, meta;
  }

  private BaseAdapter createAdapter() {
    return new BaseAdapter() {
      @Override
      public int getCount() {
        return screen == null ? 0 : screen.rows.size();
      }

      @Override
      public Protocol.Entry getItem(int position) {
        return screen.rows.get(position);
      }

      @Override
      public long getItemId(int position) {
        return getItem(position).key().hashCode();
      }

      @Override
      public boolean hasStableIds() {
        return true;
      }

      @Override
      public View getView(int position, View convertView, ViewGroup parent) {
        RowHolder h;
        LinearLayout row;
        if (convertView == null) {
          row = new LinearLayout(MainActivity.this);
          row.setOrientation(LinearLayout.HORIZONTAL);
          row.setGravity(Gravity.CENTER_VERTICAL);
          row.setPadding(dp(16), dp(13), dp(16), dp(13));
          row.setMinimumHeight(dp(54));

          LinearLayout textCol = new LinearLayout(MainActivity.this);
          textCol.setOrientation(LinearLayout.VERTICAL);

          h = new RowHolder();
          h.title = new TextView(MainActivity.this);
          h.title.setTextSize(16);
          h.title.setMaxLines(2);
          h.title.setEllipsize(TextUtils.TruncateAt.END);
          textCol.addView(h.title);

          h.subtitle = new TextView(MainActivity.this);
          h.subtitle.setTextSize(13);
          h.subtitle.setTextColor(MUTED);
          h.subtitle.setSingleLine(true);
          h.subtitle.setEllipsize(TextUtils.TruncateAt.END);
          LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
          subLp.topMargin = dp(3);
          textCol.addView(h.subtitle, subLp);

          row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));

          h.meta = new TextView(MainActivity.this);
          h.meta.setTextSize(13);
          h.meta.setSingleLine(true);
          LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(-2, -2);
          metaLp.leftMargin = dp(12);
          row.addView(h.meta, metaLp);

          row.setTag(h);
        } else {
          row = (LinearLayout) convertView;
          h = (RowHolder) row.getTag();
        }

        Protocol.Entry e = getItem(position);
        h.title.setText(e.title());

        boolean isPlayingChapter =
            e.kind().equals("chapter")
                && player != null
                && player.getCurrentMediaItem() != null
                && e.key().equals(player.getCurrentMediaItem().mediaId);
        boolean isLockedChapter =
            e.kind().equals("chapter") && "未解锁".equals(e.meta());

        if (isPlayingChapter) {
          h.title.setTextColor(ACCENT);
          h.title.setTypeface(MEDIUM);
        } else if (isLockedChapter) {
          h.title.setTextColor(LOCKED);
          h.title.setTypeface(Typeface.DEFAULT);
        } else {
          h.title.setTextColor(INK);
          h.title.setTypeface(Typeface.DEFAULT);
        }

        if (e.subtitle().isEmpty()) {
          h.subtitle.setVisibility(View.GONE);
        } else {
          h.subtitle.setText(e.subtitle());
          h.subtitle.setVisibility(View.VISIBLE);
        }

        if (e.meta().isEmpty()) {
          h.meta.setVisibility(View.GONE);
        } else {
          h.meta.setText(e.meta());
          h.meta.setTextColor("点击安装新版".equals(e.meta()) ? ACCENT : MUTED);
          h.meta.setVisibility(View.VISIBLE);
        }

        row.setAccessibilityDelegate(
            new View.AccessibilityDelegate() {
              @Override
              public void onInitializeAccessibilityNodeInfo(
                  View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (e.kind().equals("chapter") && Protocol.chapter(e.raw()).downloadable()) {
                  info.addAction(
                      new AccessibilityNodeInfo.AccessibilityAction(
                          AccessibilityNodeInfo.ACTION_LONG_CLICK, "下载本章"));
                } else if (e.kind().equals("download")) {
                  info.addAction(
                      new AccessibilityNodeInfo.AccessibilityAction(
                          AccessibilityNodeInfo.ACTION_LONG_CLICK, "移除下载"));
                }
              }

              @Override
              public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) {
                  screen.focus = e.key();
                  if (longActivate(e)) return true;
                }
                return super.performAccessibilityAction(host, action, args);
              }
            });

        return row;
      }
    };
  }

  private void activate(Protocol.Entry e) {
    switch (e.kind()) {
      case "category" -> {
        open(new Screen(e.title(), "category", e.key()));
        load(false);
      }
      case "section" -> {
        Screen s = new Screen(e.title(), "section", "");
        try {
          s.rows = Protocol.albums(e.raw().getJSONArray("children"));
          s.loaded = true;
          open(s);
        } catch (Exception ex) {
          toast("栏目内容无法解析");
        }
      }
      case "album" -> {
        long id = Protocol.number(e.raw(), "album_id", "albumId", "id");
        open(new Screen(e.title(), "chapters", String.valueOf(id)));
        load(false);
      }
      case "chapter" -> playChapter(Protocol.chapter(e.raw()), screen.title);
      case "download" -> {
        long id = Long.parseLong(e.key());
        DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        if (e.raw().optInt("state") == DownloadManager.STATUS_SUCCESSFUL) {
          android.net.Uri uri = manager.getUriForDownloadedFile(id);
          if (uri == null || player == null) {
            toast("本地文件不存在");
            return;
          }
          player.setMediaItem(
              new MediaItem.Builder()
                  .setMediaId("download:" + id)
                  .setUri(uri)
                  .setMediaMetadata(new MediaMetadata.Builder().setTitle(e.title()).build())
                  .build());
          player.prepare();
          player.play();
        } else {
          confirmRemoveDownload(id, e.key(), e.title());
        }
      }
      case "action" -> {
        switch (e.key()) {
          case "login" -> login();
          case "account" -> showAccountDialog();
          case "downloads" -> openDownloads();
          case "history" -> openHistory();
          case "updates" -> updates.checkOrInstall(this::refreshMine);
        }
      }
    }
  }

  private boolean longActivate(Protocol.Entry e) {
    if (e.kind().equals("chapter")) {
      Protocol.Chapter c = Protocol.chapter(e.raw());
      if (!c.downloadable()) return false;
      new AlertDialog.Builder(this)
          .setTitle(c.title())
          .setItems(new String[] {"下载本章"}, (d, w) -> download(c, screen.title))
          .setOnDismissListener(d -> restoreCurrent())
          .show();
      return true;
    }
    if (e.kind().equals("download")) {
      confirmRemoveDownload(Long.parseLong(e.key()), e.key(), e.title());
      return true;
    }
    return false;
  }

  private void confirmRemoveDownload(long id, String key, String title) {
    DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
    new AlertDialog.Builder(this)
        .setTitle("移除下载？")
        .setMessage(title)
        .setNegativeButton("取消", null)
        .setPositiveButton(
            "移除",
            (d, w) -> {
              manager.remove(id);
              getSharedPreferences("downloads", 0).edit().remove(key).apply();
              openDownloads();
            })
        .setOnDismissListener(d -> restoreCurrent())
        .show();
  }

  private void restoreCurrent() {
    if (list == null || screen == null) return;
    for (int i = 0; i < screen.rows.size(); i++) {
      if (screen.rows.get(i).key().equals(screen.focus)) {
        final int n = i;
        list.post(() -> focusRow(n));
        break;
      }
    }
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

  private record Page(List<Protocol.Entry> rows, boolean more) {}

  private void load(boolean append) {
    if (busy) return;
    Screen target = screen;
    int page = append ? target.page + 1 : 1;
    busy = true;
    target.error = null;
    if (!append) updateEmptyState();
    int ticket = ++generation;
    pending =
        worker.submit(
            () -> {
              try {
                Page result = fetch(target, page);
                runOnUiThread(
                    () -> {
                      if (destroyed || ticket != generation) return;
                      busy = false;
                      Set<String> keys = new HashSet<>();
                      List<Protocol.Entry> merged =
                          append ? new ArrayList<>(target.rows) : new ArrayList<>();
                      for (var e : merged) keys.add(e.key());
                      int added = 0;
                      for (var e : result.rows) {
                        if (keys.add(e.key())) {
                          merged.add(e);
                          added++;
                        }
                      }
                      target.rows = merged;
                      target.page = page;
                      target.more = result.more && added > 0;
                      target.loaded = true;
                      target.autoPageFailed = false;
                      if (screen == target) {
                        updateEmptyState();
                        adapter.notifyDataSetChanged();
                        if (!append) list.setSelection(0);
                      }
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (destroyed || ticket != generation) return;
                      busy = false;
                      if (append) {
                        target.autoPageFailed = true;
                      } else {
                        target.error = e.getMessage() == null ? "网络请求失败" : e.getMessage();
                        if (!target.rows.isEmpty()) toast(target.error);
                      }
                      if (screen == target) {
                        updateEmptyState();
                        adapter.notifyDataSetChanged();
                      }
                    });
              }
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
            new Protocol.Entry("section:" + i, Protocol.text(o, "title"), "", "", "section", o));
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
                    Protocol.text(o, "value"), Protocol.text(o, "name"), "", "", "category", o));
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
          rows.add(
              new Protocol.Entry("chapter:" + c.id(), c.title(), "", c.badge(), "chapter", o));
      }
      long total = data instanceof JSONObject ? Protocol.number((JSONObject) data, "total") : 0;
      more = a.length() > 0 && (total > 0 ? page * 50 < total : a.length() >= 50);
    } else {
      JSONObject o = (JSONObject) data;
      JSONArray a = o.optJSONArray(s.route.equals("search") ? "albums" : "data");
      if (a == null && s.route.equals("search")) a = new JSONArray();
      if (s.route.equals("search") && page == 1 && o.optJSONObject("album") != null)
        rows.addAll(Protocol.albums(new JSONArray().put(o.getJSONObject("album"))));
      rows.addAll(Protocol.albums(a));
      long total = Protocol.number(o, "albumTotal", "total");
      more = a.length() > 0 && (total > 0 ? page * 20 < total : a.length() >= 20);
    }
    return new Page(rows, more);
  }

  private void playChapter(Protocol.Chapter c, String albumTitle) {
    if (player == null) {
      toast("播放服务尚未就绪");
      return;
    }
    if (c.locked()) {
      toast("该章节需会员或购买权限");
      return;
    }
    if (c.url().isEmpty()) {
      toast("该章节暂无可用音源");
      return;
    }
    Bundle extras = new Bundle();
    extras.putLong("chapterId", c.id());
    if (c.downloadable()) extras.putString("downloadUrl", c.download());
    MediaItem.Builder item =
        new MediaItem.Builder()
            .setMediaId("chapter:" + c.id())
            .setUri(c.url())
            .setMediaMetadata(
                new MediaMetadata.Builder()
                    .setTitle(c.title())
                    .setArtist(albumTitle)
                    .setExtras(extras)
                    .build());
    if (c.trial()) {
      item.setClippingConfiguration(
          new MediaItem.ClippingConfiguration.Builder()
              .setStartPositionMs(0)
              .setEndPositionMs(c.trialMs())
              .build());
    }
    player.setMediaItem(item.build());
    player.prepare();
    player.play();
    rememberHistory();
    adapter.notifyDataSetChanged();
  }

  private void rememberHistory() {
    if (screen == null || !screen.route.equals("chapters") || screen.arg.isEmpty()) return;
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

  private void openHistory() {
    Screen s = new Screen("最近播放", "history", "");
    s.loaded = true;
    try {
      JSONArray a = new JSONArray(getSharedPreferences("library", 0).getString("history", "[]"));
      s.rows = Protocol.albums(a);
    } catch (Exception ignored) {
    }
    open(s);
  }

  private void download(Protocol.Chapter c, String albumTitle) {
    if (!c.downloadable()) return;
    downloadByUrl(c.id(), c.title(), albumTitle, c.download());
  }

  private void downloadByUrl(long chapterId, String title, String albumTitle, String downloadUrl) {
    if (downloadUrl == null || downloadUrl.isEmpty()) return;
    try {
      String path = android.net.Uri.parse(downloadUrl).getPath();
      String extension =
          path != null && path.toLowerCase(Locale.ROOT).endsWith(".flac") ? ".flac" : ".mp3";
      DownloadManager.Request request =
          new DownloadManager.Request(android.net.Uri.parse(downloadUrl))
              .setTitle(title)
              .setDescription(albumTitle == null || albumTitle.isEmpty() ? "兔U" : albumTitle)
              .setNotificationVisibility(
                  DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
              .setDestinationInExternalFilesDir(
                  this, Environment.DIRECTORY_MUSIC, chapterId + extension);
      long id = ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(request);
      getSharedPreferences("downloads", 0).edit().putString(String.valueOf(id), title).apply();
      toast("已开始下载");
    } catch (Exception e) {
      toast("下载创建失败");
    }
  }

  private void openDownloads() {
    Screen s = new Screen("我的下载", "downloads", "");
    s.loaded = true;
    DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
    for (var item : getSharedPreferences("downloads", 0).getAll().entrySet()) {
      try (Cursor c =
          manager.query(new DownloadManager.Query().setFilterById(Long.parseLong(item.getKey())))) {
        if (c != null && c.moveToFirst()) {
          int state = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
          long done =
              c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
          long total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
          String meta =
              switch (state) {
                case DownloadManager.STATUS_SUCCESSFUL -> "已完成";
                case DownloadManager.STATUS_FAILED -> "失败";
                case DownloadManager.STATUS_PAUSED -> "暂停";
                default -> total > 0 ? (done * 100 / total) + "%" : "下载中";
              };
          s.rows.add(
              new Protocol.Entry(
                  item.getKey(),
                  String.valueOf(item.getValue()),
                  "",
                  meta,
                  "download",
                  new JSONObject().put("state", state)));
        }
      } catch (Exception ignored) {
      }
    }
    if (screen != null && screen.route.equals("downloads")) {
      screen = s;
      render(false);
    } else {
      open(s);
    }
  }

  private void seekRelative(long delta) {
    if (player == null || player.getMediaItemCount() == 0) return;
    long end = player.getDuration();
    long position = Math.max(0, player.getCurrentPosition() + delta);
    if (end != C.TIME_UNSET && end > 0) position = Math.min(position, end);
    player.seekTo(position);
    syncNowPlayingProgress();
  }

  private void updatePlayerUi() {
    if (player == null || player.getMediaItemCount() == 0) {
      miniPlayer.setVisibility(View.GONE);
      if (nowPlayingDialog != null && nowPlayingDialog.isShowing()) nowPlayingDialog.dismiss();
      if (adapter != null) adapter.notifyDataSetChanged();
      return;
    }
    CharSequence title = player.getMediaMetadata().title;
    String label = title == null || title.length() == 0 ? "正在播放" : title.toString();
    miniTitle.setText(label);
    miniTitle.setContentDescription("正在播放：" + label + "，点击打开播放面板");
    miniPlayBtn.setText(player.isPlaying() ? "暂停" : "播放");
    miniPlayer.setVisibility(View.VISIBLE);
    if (sheetPlayBtn != null) {
      sheetPlayBtn.setText(player.isPlaying() ? "暂停" : "播放");
    }
    if (sheetSpeedBtn != null) {
      float sp = player.getPlaybackParameters().speed;
      sheetSpeedBtn.setText(Math.abs(sp - 1f) < 0.01f ? "倍速" : trimSpeed(sp) + "x");
    }
    syncNowPlayingProgress();
    if (adapter != null) adapter.notifyDataSetChanged();
  }

  private void showNowPlaying() {
    if (player == null || player.getMediaItemCount() == 0) return;
    if (nowPlayingDialog != null && nowPlayingDialog.isShowing()) return;

    Dialog dialog = new Dialog(this);
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout panel = new LinearLayout(this);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setBackground(topRounded(BG, 22));
    panel.setPadding(dp(20), dp(20), dp(20), dp(24));

    MediaMetadata meta = player.getMediaMetadata();
    TextView titleView = new TextView(this);
    titleView.setText(meta.title == null ? "正在播放" : meta.title);
    titleView.setTextSize(17.5f);
    titleView.setTypeface(MEDIUM);
    titleView.setTextColor(INK);
    titleView.setMaxLines(2);
    titleView.setEllipsize(TextUtils.TruncateAt.END);
    panel.addView(titleView);

    if (meta.artist != null && meta.artist.length() > 0) {
      TextView albumView = new TextView(this);
      albumView.setText(meta.artist);
      albumView.setTextSize(13.5f);
      albumView.setTextColor(MUTED);
      albumView.setSingleLine(true);
      albumView.setEllipsize(TextUtils.TruncateAt.END);
      LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, -2);
      alp.topMargin = dp(4);
      panel.addView(albumView, alp);
    }

    sheetSeek = new SeekBar(this);
    sheetSeek.setMax(1000);
    ColorStateList accentList = ColorStateList.valueOf(ACCENT);
    sheetSeek.setProgressTintList(accentList);
    sheetSeek.setThumbTintList(accentList);
    sheetSeek.setProgressBackgroundTintList(ColorStateList.valueOf(DIVIDER));
    LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(-1, -2);
    seekLp.topMargin = dp(18);
    panel.addView(sheetSeek, seekLp);

    LinearLayout timeRow = new LinearLayout(this);
    timeRow.setOrientation(LinearLayout.HORIZONTAL);
    sheetPos = new TextView(this);
    sheetPos.setTextSize(12);
    sheetPos.setTextColor(MUTED);
    sheetPos.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    sheetDur = new TextView(this);
    sheetDur.setTextSize(12);
    sheetDur.setTextColor(MUTED);
    sheetDur.setGravity(Gravity.END);
    sheetDur.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    timeRow.addView(sheetPos, new LinearLayout.LayoutParams(0, -2, 1));
    timeRow.addView(sheetDur, new LinearLayout.LayoutParams(0, -2, 1));
    timeRow.setPadding(dp(4), 0, dp(4), 0);
    panel.addView(timeRow);

    sheetSeek.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
            if (fromUser && player != null && player.getDuration() > 0) {
              long pos = player.getDuration() * progress / 1000L;
              sheetPos.setText(time(pos));
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar bar) {
            draggingSeek = true;
          }

          @Override
          public void onStopTrackingTouch(SeekBar bar) {
            draggingSeek = false;
            if (player != null && player.getDuration() > 0) {
              player.seekTo(player.getDuration() * bar.getProgress() / 1000L);
            }
          }
        });

    // Main transport controls (-15s | Play/Pause | +15s)
    LinearLayout transport = new LinearLayout(this);
    transport.setOrientation(LinearLayout.HORIZONTAL);
    transport.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, -2);
    trLp.topMargin = dp(16);

    TextView rwBtn =
        pillButton("快退15秒", SUBTLE_BG, INK, 14, 18, 44, () -> seekRelative(-15000));
    sheetPlayBtn =
        pillButton(
            player.isPlaying() ? "暂停" : "播放",
            ACCENT,
            Color.WHITE,
            15.5f,
            28,
            48,
            () -> {
              if (player == null) return;
              if (player.isPlaying()) player.pause();
              else {
                if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
                player.play();
              }
            });
    sheetPlayBtn.setMinWidth(dp(104));
    LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(-2, -2);
    playLp.setMargins(dp(14), 0, dp(14), 0);
    TextView ffBtn =
        pillButton("快进15秒", SUBTLE_BG, INK, 14, 18, 44, () -> seekRelative(15000));

    transport.addView(rwBtn);
    transport.addView(sheetPlayBtn, playLp);
    transport.addView(ffBtn);
    panel.addView(transport, trLp);

    // Secondary row (Speed | Sleep Timer | Optional Download)
    LinearLayout tools = new LinearLayout(this);
    tools.setOrientation(LinearLayout.HORIZONTAL);
    tools.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams toolsLp = new LinearLayout.LayoutParams(-1, -2);
    toolsLp.topMargin = dp(14);

    float sp = player.getPlaybackParameters().speed;
    sheetSpeedBtn =
        flatAction(
            Math.abs(sp - 1f) < 0.01f ? "倍速" : trimSpeed(sp) + "x", this::pickSpeed);
    tools.addView(sheetSpeedBtn, new LinearLayout.LayoutParams(0, -2, 1));

    sheetTimerBtn = flatAction(timerLabel(), this::pickSleepTimer);
    tools.addView(sheetTimerBtn, new LinearLayout.LayoutParams(0, -2, 1));

    Bundle extras = meta.extras;
    String dlUrl = extras == null ? null : extras.getString("downloadUrl");
    if (dlUrl != null && !dlUrl.isEmpty()) {
      long chId = extras.getLong("chapterId", System.currentTimeMillis());
      String chTitle = meta.title == null ? "音频章节" : meta.title.toString();
      String alTitle = meta.artist == null ? "" : meta.artist.toString();
      TextView dlBtn =
          flatAction("下载", () -> downloadByUrl(chId, chTitle, alTitle, dlUrl));
      tools.addView(dlBtn, new LinearLayout.LayoutParams(0, -2, 1));
    }

    panel.addView(tools, toolsLp);

    dialog.setContentView(panel);
    Window window = dialog.getWindow();
    if (window != null) {
      window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
      window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      window.setGravity(Gravity.BOTTOM);
    }
    dialog.setOnDismissListener(
        d -> {
          nowPlayingDialog = null;
          sheetSeek = null;
          sheetPos = null;
          sheetDur = null;
          sheetPlayBtn = null;
          sheetSpeedBtn = null;
          sheetTimerBtn = null;
          draggingSeek = false;
        });
    nowPlayingDialog = dialog;
    syncNowPlayingProgress();
    dialog.show();
  }

  private void syncNowPlayingProgress() {
    if (player == null || sheetSeek == null) return;
    long dur = player.getDuration();
    long pos = Math.max(0, player.getCurrentPosition());
    if (!draggingSeek) {
      sheetPos.setText(time(pos));
      sheetSeek.setProgress(dur > 0 ? (int) Math.min(1000, pos * 1000L / dur) : 0);
    }
    sheetDur.setText(dur > 0 ? time(dur) : "--:--");
    if (sheetTimerBtn != null) sheetTimerBtn.setText(timerLabel());
  }

  private String timerLabel() {
    long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
    long remainMs = end - System.currentTimeMillis();
    if (remainMs <= 0) return "定时";
    return "定时 " + Math.max(1, (remainMs + 59999) / 60000) + "分";
  }

  private String trimSpeed(float s) {
    return s == (int) s ? String.valueOf((int) s) : String.valueOf(s);
  }

  private void pickSpeed() {
    String[] labels = {"0.75x", "1.0x（正常）", "1.25x", "1.5x", "2.0x"};
    float[] speeds = {0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
    new AlertDialog.Builder(this)
        .setTitle("播放速度")
        .setItems(
            labels,
            (d, i) -> {
              if (player != null) {
                player.setPlaybackSpeed(speeds[i]);
                updatePlayerUi();
              }
            })
        .show();
  }

  private void pickSleepTimer() {
    String[] labels = {"关闭定时", "15 分钟", "30 分钟", "60 分钟"};
    int[] mins = {0, 15, 30, 60};
    new AlertDialog.Builder(this)
        .setTitle("定时关闭")
        .setItems(
            labels,
            (d, i) -> {
              long end = mins[i] == 0 ? 0 : System.currentTimeMillis() + mins[i] * 60000L;
              getSharedPreferences("settings", 0).edit().putLong("sleepEnd", end).apply();
              syncNowPlayingProgress();
            })
        .show();
  }

  private final Runnable tick =
      new Runnable() {
        @Override
        public void run() {
          if (destroyed) return;
          if (resumed && updates != null) updates.maybePrompt();
          long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
          if (end > 0 && System.currentTimeMillis() >= end) {
            if (player != null) player.pause();
            getSharedPreferences("settings", 0).edit().remove("sleepEnd").apply();
          }
          syncNowPlayingProgress();
          handler.postDelayed(this, 1000);
        }
      };

  private void syncAccountProfile(Runnable onUpdated, boolean notifyResult) {
    Protocol.Session target = api.session;
    if (target == null) return;
    worker.submit(
        () -> {
          try {
            Protocol.Session updated = api.fetchAccount(target);
            runOnUiThread(
                () -> {
                  if (destroyed || api.session == null || api.session.id() != target.id()) return;
                  api.session = updated;
                  try {
                    Protocol.Session saved = credentials.load();
                    if (saved != null && saved.id() == updated.id()) {
                      credentials.save(updated);
                    }
                  } catch (Exception ignored) {
                  }
                  refreshMine();
                  if (onUpdated != null) onUpdated.run();
                  if (notifyResult) toast("资料已更新");
                });
          } catch (Exception e) {
            if (notifyResult) {
              runOnUiThread(
                  () -> toast(e.getMessage() == null ? "资料刷新失败" : e.getMessage()));
            }
          }
        });
  }

  private String formatAccountDetails(Protocol.Session s) {
    if (s == null) return "";
    StringBuilder sb = new StringBuilder();
    sb.append("账号名称：").append(s.displayName());
    sb.append("\n账号 ID：").append(s.id());
    String masked = s.maskedMobile();
    if (!masked.isEmpty()) {
      sb.append("\n手机号：").append(masked);
    }
    return sb.toString();
  }

  private void showAccountDialog() {
    if (api.session == null) return;
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(14), dp(22), dp(6));

    TextView infoView = new TextView(this);
    infoView.setText(formatAccountDetails(api.session));
    infoView.setTextSize(15.5f);
    infoView.setTextColor(INK);
    infoView.setLineSpacing(dpF(6), 1f);
    infoView.setFocusable(true);
    box.addView(infoView);

    AlertDialog dialog =
        new AlertDialog.Builder(this)
            .setTitle("账号信息")
            .setView(box)
            .setPositiveButton("关闭", null)
            .setNeutralButton("刷新资料", null)
            .setNegativeButton(
                "退出登录",
                (d, w) ->
                    new AlertDialog.Builder(this)
                        .setTitle("退出当前账号？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton(
                            "退出",
                            (d2, w2) -> {
                              cancel();
                              credentials.clear();
                              api.session = null;
                              rootCache.remove("recommend");
                              if (player != null) {
                                player.stop();
                                player.clearMediaItems();
                              }
                              refreshMine();
                            })
                        .show())
            .setOnDismissListener(d -> restoreCurrent())
            .create();
    dialog.show();
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ACCENT);
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(INK);
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(DANGER);

    Runnable refreshDialogText =
        () -> {
          if (dialog.isShowing() && api.session != null) {
            infoView.setText(formatAccountDetails(api.session));
          }
        };
    dialog
        .getButton(AlertDialog.BUTTON_NEUTRAL)
        .setOnClickListener(v -> syncAccountProfile(refreshDialogText, true));

    if (api.session.nickname().isEmpty() || api.session.maskedMobile().isEmpty()) {
      syncAccountProfile(refreshDialogText, false);
    }
  }

  private void login() {
    LinearLayout form = new LinearLayout(this);
    form.setOrientation(LinearLayout.VERTICAL);
    form.setPadding(dp(20), dp(14), dp(20), dp(4));

    EditText mobile = new EditText(this);
    mobile.setHint("手机号");
    mobile.setHintTextColor(MUTED);
    mobile.setTextColor(INK);
    mobile.setTextSize(15.5f);
    mobile.setInputType(InputType.TYPE_CLASS_PHONE);
    mobile.setSingleLine(true);
    mobile.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    mobile.setBackground(rounded(SUBTLE_BG, 12, 0, 0));
    mobile.setPadding(dp(14), dp(11), dp(14), dp(11));
    form.addView(mobile);

    LinearLayout codeRow = new LinearLayout(this);
    codeRow.setOrientation(LinearLayout.HORIZONTAL);
    codeRow.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout.LayoutParams codeRowLp = new LinearLayout.LayoutParams(-1, -2);
    codeRowLp.topMargin = dp(12);

    EditText code = new EditText(this);
    code.setHint("验证码");
    code.setHintTextColor(MUTED);
    code.setTextColor(INK);
    code.setTextSize(15.5f);
    code.setInputType(InputType.TYPE_CLASS_NUMBER);
    code.setSingleLine(true);
    code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    code.setBackground(rounded(SUBTLE_BG, 12, 0, 0));
    code.setPadding(dp(14), dp(11), dp(14), dp(11));
    LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, -2, 1);
    codeLp.rightMargin = dp(10);
    codeRow.addView(code, codeLp);

    TextView send = pillButton("获取验证码", ACCENT_SOFT, ACCENT, 13.5f, 14, 42, () -> {});
    codeRow.addView(send);
    form.addView(codeRow, codeRowLp);

    TextView errorView = new TextView(this);
    errorView.setTextSize(13);
    errorView.setTextColor(DANGER);
    errorView.setVisibility(View.GONE);
    LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(-1, -2);
    errLp.topMargin = dp(10);
    form.addView(errorView, errLp);

    AlertDialog dialog =
        new AlertDialog.Builder(this)
            .setTitle("登录账号")
            .setView(form)
            .setNegativeButton("取消", null)
            .setPositiveButton("登录", null)
            .create();
    dialog.show();

    Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
    submit.setTextColor(ACCENT);
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(MUTED);

    final boolean[] inFlight = {false};
    Runnable countdown =
        new Runnable() {
          @Override
          public void run() {
            if (!dialog.isShowing() || destroyed) return;
            long remain =
                Math.max(
                    0,
                    (getSharedPreferences("settings", 0).getLong("smsEnd", 0)
                            - System.currentTimeMillis()
                            + 999)
                        / 1000);
            send.setText(remain > 0 ? remain + "s" : "获取验证码");
            boolean canSend = !inFlight[0] && remain == 0;
            send.setEnabled(canSend);
            send.setAlpha(canSend ? 1f : 0.5f);
            handler.postDelayed(this, 1000);
          }
        };
    handler.post(countdown);

    java.util.function.Consumer<Boolean> invoke =
        signIn -> {
          String phone = mobile.getText().toString().trim();
          String sms = code.getText().toString().trim();
          if (!phone.matches("1[0-9]{10}")) {
            errorView.setText("请输入 11 位手机号");
            errorView.setVisibility(View.VISIBLE);
            return;
          }
          if (signIn && !sms.matches("[0-9]{4,8}")) {
            errorView.setText("请输入验证码");
            errorView.setVisibility(View.VISIBLE);
            return;
          }
          if (inFlight[0]) return;
          errorView.setVisibility(View.GONE);
          inFlight[0] = true;
          submit.setEnabled(false);
          send.setEnabled(false);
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
                                    api.device)),
                            phone);
                    if (session.nickname().isEmpty()) {
                      try {
                        session = api.fetchAccount(session);
                      } catch (Exception ignored) {
                      }
                    }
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
                            rootCache.remove("recommend");
                            if (player != null) {
                              player.stop();
                              player.clearMediaItems();
                            }
                            dialog.dismiss();
                            refreshMine();
                          } catch (Exception e) {
                            errorView.setText("保存登录信息失败");
                            errorView.setVisibility(View.VISIBLE);
                          }
                        } else {
                          toast("验证码已发送");
                        }
                      });
                } catch (Exception e) {
                  runOnUiThread(
                      () -> {
                        if (destroyed || !dialog.isShowing()) return;
                        inFlight[0] = false;
                        submit.setEnabled(true);
                        errorView.setText(e.getMessage() == null ? "请求失败，请重试" : e.getMessage());
                        errorView.setVisibility(View.VISIBLE);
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

  private TextView pillButton(
      String label, int bg, int fg, float sp, int padH, int minH, Runnable action) {
    TextView b = new TextView(this);
    b.setText(label);
    b.setTextColor(fg);
    b.setTextSize(sp);
    b.setTypeface(MEDIUM);
    b.setGravity(Gravity.CENTER);
    b.setPadding(dp(padH), 0, dp(padH), 0);
    b.setMinHeight(dp(minH));
    b.setBackground(ripple(bg, minH / 2f));
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private TextView flatAction(String label, Runnable action) {
    TextView b = new TextView(this);
    b.setText(label);
    b.setTextColor(INK);
    b.setTextSize(14);
    b.setGravity(Gravity.CENTER);
    b.setMinHeight(dp(44));
    b.setBackground(ripple(Color.TRANSPARENT, 12));
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private View hairline() {
    View v = new View(this);
    v.setBackgroundColor(DIVIDER);
    v.setLayoutParams(new LinearLayout.LayoutParams(-1, 1));
    return v;
  }

  private GradientDrawable rounded(int fill, float radiusDp, int strokePx, int strokeColor) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(fill);
    d.setCornerRadius(dpF(radiusDp));
    if (strokePx > 0) d.setStroke(strokePx, strokeColor);
    return d;
  }

  private GradientDrawable topRounded(int fill, float radiusDp) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(fill);
    float r = dpF(radiusDp);
    d.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
    return d;
  }

  private RippleDrawable ripple(int fill, float radiusDp) {
    GradientDrawable mask = rounded(Color.BLACK, radiusDp, 0, 0);
    GradientDrawable content = fill == Color.TRANSPARENT ? null : rounded(fill, radiusDp, 0, 0);
    return new RippleDrawable(ColorStateList.valueOf(0x1F2B5B42), content, mask);
  }

  private void hideKeyboard(View v) {
    InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
    if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  private float dpF(float value) {
    return value * getResources().getDisplayMetrics().density;
  }

  private void toast(String text) {
    if (!destroyed) Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
  }

  private String time(long ms) {
    if (ms < 0) return "0:00";
    long seconds = ms / 1000;
    long mins = seconds / 60;
    return mins >= 60
        ? String.format(Locale.ROOT, "%d:%02d:%02d", mins / 60, mins % 60, seconds % 60)
        : String.format(Locale.ROOT, "%d:%02d", mins, seconds % 60);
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
    if (nowPlayingDialog != null && nowPlayingDialog.isShowing()) nowPlayingDialog.dismiss();
    handler.removeCallbacksAndMessages(null);
    worker.shutdownNow();
    if (controllerFuture != null) MediaController.releaseFuture(controllerFuture);
    super.onDestroy();
  }

  @Override
  protected void onResume() {
    super.onResume();
    resumed = true;
    if (screen != null && screen.route.equals("downloads")) openDownloads();
  }

  @Override
  protected void onPause() {
    resumed = false;
    super.onPause();
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
    if (request == UpdateUi.NOTIFICATION_PERMISSION && updates != null) {
      updates.explainInstallPermission();
    }
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == UpdateUi.INSTALL_PERMISSION && updates != null) {
      updates.returnedFromSettings();
    }
  }
}
