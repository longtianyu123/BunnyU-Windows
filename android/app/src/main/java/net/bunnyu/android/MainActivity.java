package net.bunnyu.android;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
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
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends androidx.activity.ComponentActivity {
  private static final int PICK_DOWNLOAD_TREE = 403;
  private static final long SIX_HOURS_MS = 6L * 60 * 60 * 1000;

  private static final int BG = 0xFFFAF9F6;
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
  private final Map<Long, AlbumCache> albumFolders = new HashMap<>();

  private Api api;
  private SessionStore credentials;
  private AppSettings settings;
  private PlaybackHistory history;
  private DownloadEngine downloads;
  private MediaController player;
  private ListenableFuture<MediaController> controllerFuture;

  private LinearLayout root, headerBar, searchHeader, qualityStrip, dlFilterBar, batchBar;
  private LinearLayout miniPlayer, navBar;
  private FrameLayout content;
  private View headerDivider, navDivider;
  private TextView backBtn, heading, headerRefreshBtn, headerActionBtn;
  private TextView qualityValueBtn, batchSubmitBtn, emptyView, miniTitle, miniPlayBtn;
  private EditText searchInput;
  private ListView list;
  private BaseAdapter adapter;

  private Screen screen;
  private int generation = 0;
  private boolean destroyed = false, busy = false, resumed = false;
  private volatile boolean accountProfileSynced = false;
  private Future<?> pending;
  private UpdateUi updates;
  private long pendingAutoPlayChapterId = 0;
  private Runnable pendingPlayerAction = null;

  // Batch selection state
  private long batchAlbumId;
  private String batchAlbumName = "";
  private List<Protocol.Chapter> batchChapters = new ArrayList<>();
  private final Set<Long> batchCheckedIds = new HashSet<>();
  private boolean pendingBatchAfterFolderPick = false;

  // Download Manager filter state ("active", "failed", "completed")
  private String dlFilter = "active";
  private final Map<String, String> dlFocusByFilter = new HashMap<>();
  private int lastDlCount = -1;

  // Now Playing sheet state
  private Dialog nowPlayingDialog;
  private SeekBar sheetSeek;
  private TextView sheetTitle, sheetAlbum, sheetPos, sheetDur;
  private TextView sheetPrevBtn, sheetNextBtn, sheetPlayBtn, sheetSpeedBtn, sheetVolBtn, sheetTimerBtn;
  private boolean draggingSeek = false;

  private static final class AlbumCache {
    final long id;
    final String title;
    List<Protocol.Chapter> chapters = new ArrayList<>();
    String focus = "";
    int top = 0, offset = 0;

    AlbumCache(long id, String title) {
      this.id = id;
      this.title = title;
    }
  }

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
      if (!route.equals("downloads") && !route.equals("downloadSelect")) {
        for (var e : rows)
          a.put(
              new JSONObject()
                  .put("key", e.key())
                  .put("title", e.title())
                  .put("subtitle", e.subtitle())
                  .put("meta", e.meta())
                  .put("kind", e.kind())
                  .put("raw", e.raw()));
      }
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

  private final Runnable downloadListener =
      () -> {
        if (destroyed) return;
        if (screen != null && screen.route.equals("downloads")) {
          syncDownloadScreenRows(false);
        } else if (screen != null && screen.route.equals("mine")) {
          refreshMine();
        }
      };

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
    settings = new AppSettings(this);
    history = PlaybackHistory.get(this);
    downloads = DownloadEngine.get(this);
    downloads.addListener(downloadListener);

    var prefs = getSharedPreferences("settings", 0);
    String device = prefs.getString("device", "");
    if (device.isEmpty()) {
      device = UUID.randomUUID().toString();
      prefs.edit().putString("device", device).apply();
    }
    api = new Api(device, credentials.load());
    updates =
        new UpdateUi(
            this,
            () -> {
              if (!destroyed && screen != null && screen.route.equals("mine")) {
                refreshMine();
              }
            });
    updates.attach();
    buildUi();

    if (saved != null) {
      try {
        dlFilter = saved.getString("dlFilter", "active");
        Screen restored = Screen.read(new JSONObject(saved.getString("screen")));
        if (!restored.route.equals("downloadSelect")) {
          screen = restored;
          if (screen.isRoot()) rootCache.put(screen.route, screen);
          JSONArray history = new JSONArray(saved.getString("back", "[]"));
          for (int i = 0; i < history.length(); i++) {
            Screen b = Screen.read(history.getJSONObject(i));
            if (!b.route.equals("downloadSelect")) back.addLast(b);
          }
        }
      } catch (Exception ignored) {
      }
    }
    if (screen == null) {
      screen = rootScreen("recommend");
    }
    if (screen.route.equals("downloads")) {
      syncDownloadScreenRows(true);
    } else if (screen.route.equals("settings")) {
      screen = buildSettingsScreen();
    } else if (screen.route.equals("account")) {
      screen = api.session != null ? buildAccountScreen() : rootScreen("mine");
    } else if (screen.route.equals("history")) {
      screen.rows = buildHistoryRows();
      screen.loaded = true;
    }
    render(false);
    if ((screen.route.equals("recommend")
            || screen.route.equals("section")
            || screen.route.equals("categories")
            || screen.route.equals("chapters"))
        && !screen.loaded) {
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
            player.setVolume(settings.load().volume() / 100f);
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
            if (pendingPlayerAction != null) {
              Runnable action = pendingPlayerAction;
              pendingPlayerAction = null;
              action.run();
            }
          } catch (Exception e) {
            toast("播放服务启动失败");
          }
        },
        handler::post);

    handler.post(tick);
    handler.postDelayed(periodicUpdateCheck, SIX_HOURS_MS);
    if (api.session != null) syncAccountProfile(null, false);
    updates.firstRun();
    updates.handleNotificationIntent(getIntent());
    if (settings.load().autoCheckUpdates()) {
      triggerQuietUpdateCheck();
    }
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (updates != null) updates.handleNotificationIntent(intent);
  }

  private final Runnable periodicUpdateCheck =
      new Runnable() {
        @Override
        public void run() {
          if (destroyed) return;
          if (settings.load().autoCheckUpdates()) {
            triggerQuietUpdateCheck();
          }
          handler.postDelayed(this, SIX_HOURS_MS);
        }
      };

  private void triggerQuietUpdateCheck() {
    UpdateService.checkQuietly(this, null);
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

    // Standard Top Header
    headerBar = new LinearLayout(this);
    headerBar.setOrientation(LinearLayout.HORIZONTAL);
    headerBar.setGravity(Gravity.CENTER_VERTICAL);
    headerBar.setMinimumHeight(dp(52));
    headerBar.setPadding(dp(16), dp(4), dp(12), dp(4));

    backBtn = new TextView(this);
    backBtn.setText("‹ 返回");
    backBtn.setContentDescription("返回");
    backBtn.setTextSize(16);
    backBtn.setTypeface(MEDIUM);
    backBtn.setTextColor(ACCENT);
    backBtn.setGravity(Gravity.CENTER_VERTICAL);
    backBtn.setMinHeight(dp(48));
    backBtn.setPadding(0, 0, dp(12), 0);
    backBtn.setBackground(ripple(Color.TRANSPARENT, 8));
    backBtn.setOnClickListener(v -> goBack());
    headerBar.addView(backBtn);

    heading = new TextView(this);
    heading.setTextSize(18.5f);
    heading.setTypeface(MEDIUM);
    heading.setTextColor(INK);
    heading.setSingleLine(true);
    heading.setEllipsize(TextUtils.TruncateAt.END);
    if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
    headerBar.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));

    headerRefreshBtn = headerButton("刷新", MUTED, () -> refreshCurrentScreen());
    headerBar.addView(headerRefreshBtn);

    headerActionBtn = headerButton("下载", ACCENT, () -> onHeaderPrimaryAction());
    headerBar.addView(headerActionBtn);

    root.addView(headerBar);

    // Search Header (Search tab)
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
          hideKeyboard(searchInput);
          Screen s = rootScreen("search");
          cancel();
          if (q.isEmpty()) {
            s.arg = "";
            s.page = 0;
            s.more = false;
            s.rows.clear();
            s.loaded = false;
            s.error = null;
            screen = s;
            render(false);
            return;
          }
          s.arg = q;
          s.page = 0;
          s.more = false;
          s.rows.clear();
          s.loaded = false;
          screen = s;
          load(false);
        };
    searchHeader.addView(pillButton("搜索", ACCENT, Color.WHITE, 14, 16, 40, runSearch));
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

    // Batch Download Quality Strip (only shown on downloadSelect)
    qualityStrip = new LinearLayout(this);
    qualityStrip.setOrientation(LinearLayout.HORIZONTAL);
    qualityStrip.setGravity(Gravity.CENTER_VERTICAL);
    qualityStrip.setBackgroundColor(0xFFF4F3EE);
    qualityStrip.setPadding(dp(16), dp(6), dp(16), dp(6));
    qualityStrip.setMinimumHeight(dp(46));
    qualityStrip.setVisibility(View.GONE);

    TextView qLabel = new TextView(this);
    qLabel.setText("下载音质");
    qLabel.setTextSize(14);
    qLabel.setTextColor(MUTED);
    qualityStrip.addView(qLabel, new LinearLayout.LayoutParams(0, -2, 1));

    qualityValueBtn = new TextView(this);
    qualityValueBtn.setTextSize(14);
    qualityValueBtn.setTypeface(MEDIUM);
    qualityValueBtn.setTextColor(ACCENT);
    qualityValueBtn.setMinHeight(dp(38));
    qualityValueBtn.setGravity(Gravity.CENTER_VERTICAL);
    qualityValueBtn.setPadding(dp(10), 0, dp(4), 0);
    qualityValueBtn.setBackground(ripple(Color.TRANSPARENT, 8));
    qualityValueBtn.setOnClickListener(v -> pickBatchDownloadQuality());
    qualityStrip.addView(qualityValueBtn);
    root.addView(qualityStrip);

    // Download Manager 3-Category Segmented Bar (only shown on downloads)
    dlFilterBar = new LinearLayout(this);
    dlFilterBar.setOrientation(LinearLayout.HORIZONTAL);
    dlFilterBar.setGravity(Gravity.CENTER);
    dlFilterBar.setPadding(dp(12), dp(6), dp(12), dp(6));
    dlFilterBar.setMinimumHeight(dp(48));
    dlFilterBar.setVisibility(View.GONE);
    String[][] dlTabs = {
      {"active", "正在下载"}, {"failed", "下载失败"}, {"completed", "下载完成"}
    };
    for (String[] dt : dlTabs) {
      String key = dt[0], label = dt[1];
      TextView tab = new TextView(this);
      tab.setText(label);
      tab.setTag(key);
      tab.setTextSize(14);
      tab.setGravity(Gravity.CENTER);
      tab.setMinHeight(dp(36));
      tab.setOnClickListener(
          v -> {
            if (!dlFilter.equals(key)) {
              dlFilter = key;
              syncDownloadScreenRows(true);
              renderDownloadFilterTabs();
            }
          });
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
      lp.setMargins(dp(4), 0, dp(4), 0);
      dlFilterBar.addView(tab, lp);
    }
    root.addView(dlFilterBar);

    // Main Content Area
    content = new FrameLayout(this);
    root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));

    emptyView = new TextView(this);
    emptyView.setTextSize(14.5f);
    emptyView.setTextColor(MUTED);
    emptyView.setGravity(Gravity.CENTER);
    emptyView.setPadding(dp(24), dp(24), dp(24), dp(24));
    content.addView(emptyView, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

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
          if (screen == null || position < 0 || position >= screen.rows.size()) return;
          Protocol.Entry e = screen.rows.get(position);
          if (e.kind().equals("header")) return;
          screen.focus = e.key();
          if (screen.route.equals("chapters")) {
            AlbumCache cache = albumFolders.get(parseLong(screen.arg));
            if (cache != null) cache.focus = e.key();
          } else if (screen.route.equals("downloads")) {
            dlFocusByFilter.put(dlFilter, e.key());
          }
          activate(e);
        });
    list.setOnItemLongClickListener(
        (p, v, position, id) -> {
          if (screen == null || position < 0 || position >= screen.rows.size()) return false;
          Protocol.Entry e = screen.rows.get(position);
          if (e.kind().equals("header")) return false;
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

    // Batch Download Submit Bar (only shown on downloadSelect)
    batchBar = new LinearLayout(this);
    batchBar.setOrientation(LinearLayout.VERTICAL);
    batchBar.setVisibility(View.GONE);
    batchBar.addView(hairline());
    LinearLayout batchInner = new LinearLayout(this);
    batchInner.setPadding(dp(16), dp(10), dp(16), dp(10));
    batchSubmitBtn = pillButton("开始下载", ACCENT, Color.WHITE, 15, 20, 46, this::submitBatchDownload);
    batchInner.addView(batchSubmitBtn, new LinearLayout.LayoutParams(-1, -2));
    batchBar.addView(batchInner);
    root.addView(batchBar);

    // Sleek Mini Player (hidden when idle or during batch selection)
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

  private TextView headerButton(String text, int color, Runnable action) {
    TextView b = new TextView(this);
    b.setText(text);
    b.setTextColor(color);
    b.setTextSize(14.5f);
    b.setTypeface(MEDIUM);
    b.setGravity(Gravity.CENTER);
    b.setMinHeight(dp(44));
    b.setPadding(dp(10), 0, dp(10), 0);
    b.setBackground(ripple(Color.TRANSPARENT, 8));
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private void refreshCurrentScreen() {
    if (busy || screen == null) return;
    screen.autoPageFailed = false;
    if (screen.route.equals("account")) {
      syncAccountProfile(null, true);
    } else if (screen.route.equals("chapters")) {
      load(false);
    } else if (Set.of("recommend", "section", "categories", "category", "search")
        .contains(screen.route)) {
      if (screen.route.equals("search") && screen.arg.isEmpty()) return;
      load(false);
    }
  }

  private void onHeaderPrimaryAction() {
    if (screen == null) return;
    if (screen.route.equals("chapters")) {
      long albumId = parseLong(screen.arg);
      AlbumCache cache = albumFolders.get(albumId);
      if (cache == null || cache.chapters.isEmpty()) {
        toast("章节尚未加载完成");
        return;
      }
      openBatchDownloadScreen(albumId, screen.title, cache.chapters, null);
    } else if (screen.route.equals("downloadSelect")) {
      boolean allSelected = areAllDownloadableChecked();
      toggleSelectAll(!allSelected);
    }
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
              "账号信息",
              "",
              api.session.displayName(),
              "action",
              new JSONObject()));
    }
    int activeDl = downloads == null ? 0 : downloads.activeCount();
    s.rows.add(
        new Protocol.Entry(
            "downloads",
            "下载管理",
            "",
            activeDl > 0 ? activeDl + " 项下载中" : "",
            "action",
            new JSONObject()));
    s.rows.add(new Protocol.Entry("history", "最近播放", "", "", "action", new JSONObject()));
    s.rows.add(new Protocol.Entry("settings", "设置", "", "", "action", new JSONObject()));
    String updateMeta = updates != null ? updates.mineSummary() : "";
    s.rows.add(new Protocol.Entry("updates", "检查更新", "", updateMeta, "action", new JSONObject()));
    return s;
  }

  private void refreshMine() {
    Screen updated = buildMine();
    if (screen != null && screen.route.equals("mine")) {
      updated.focus = screen.focus;
      updated.top = screen.top;
      updated.offset = screen.offset;
      screen = updated;
      adapter.notifyDataSetChanged();
    }
    rootCache.put("mine", updated);
  }

  private void switchTab(String route) {
    capture();
    cancel();
    back.clear();
    screen = rootScreen(route);
    render(false);
    if ((route.equals("recommend") || route.equals("categories")) && !screen.loaded) {
      load(false);
    } else if (route.equals("mine") && api.session != null && !accountProfileSynced) {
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
    capture();
    cancel();
    screen = back.pop();
    if (screen.route.equals("mine")) {
      Screen fresh = buildMine();
      fresh.focus = screen.focus;
      fresh.top = screen.top;
      fresh.offset = screen.offset;
      screen = fresh;
      rootCache.put("mine", screen);
    } else if (screen.route.equals("settings")) {
      Screen fresh = buildSettingsScreen();
      fresh.focus = screen.focus;
      fresh.top = screen.top;
      fresh.offset = screen.offset;
      screen = fresh;
    } else if (screen.route.equals("account")) {
      if (api.session != null) {
        Screen fresh = buildAccountScreen();
        fresh.focus = screen.focus;
        fresh.top = screen.top;
        fresh.offset = screen.offset;
        screen = fresh;
      } else {
        screen = rootScreen("mine");
      }
    } else if (screen.route.equals("chapters")) {
      AlbumCache cache = albumFolders.get(parseLong(screen.arg));
      if (cache != null && !cache.chapters.isEmpty()) {
        screen.rows = chaptersToEntries(cache.chapters);
      }
    } else if (screen.route.equals("history")) {
      screen.rows = buildHistoryRows();
    } else if (screen.route.equals("downloads")) {
      syncDownloadScreenRows(true);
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
      heading.setTextSize(back.isEmpty() && screen.isRoot() ? 19.5f : 17.5f);
      backBtn.setVisibility(back.isEmpty() && screen.isRoot() ? View.GONE : View.VISIBLE);

      boolean canRefresh =
          Set.of("recommend", "section", "categories", "category", "chapters", "account")
              .contains(screen.route);
      headerRefreshBtn.setVisibility(canRefresh ? View.VISIBLE : View.GONE);

      if (screen.route.equals("chapters")) {
        headerActionBtn.setText("下载");
        headerActionBtn.setVisibility(View.VISIBLE);
      } else if (screen.route.equals("downloadSelect")) {
        headerActionBtn.setText(areAllDownloadableChecked() ? "取消全选" : "全选");
        headerActionBtn.setVisibility(View.VISIBLE);
      } else {
        headerActionBtn.setVisibility(View.GONE);
      }
    }

    boolean isBatch = screen.route.equals("downloadSelect");
    qualityStrip.setVisibility(isBatch ? View.VISIBLE : View.GONE);
    batchBar.setVisibility(isBatch ? View.VISIBLE : View.GONE);
    if (isBatch) {
      updateBatchHeaderAndFooter();
    }

    boolean isDlMgr = screen.route.equals("downloads");
    dlFilterBar.setVisibility(isDlMgr ? View.VISIBLE : View.GONE);
    if (isDlMgr) {
      renderDownloadFilterTabs();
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

    updateMiniPlayerVisibility();
    updateEmptyState();
    adapter.notifyDataSetChanged();
    list.setSelectionFromTop(screen.top, screen.offset);

    if (restore && !screen.focus.isEmpty()) {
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

  private void renderDownloadFilterTabs() {
    for (int i = 0; i < dlFilterBar.getChildCount(); i++) {
      TextView t = (TextView) dlFilterBar.getChildAt(i);
      boolean active = dlFilter.equals(t.getTag());
      t.setSelected(active);
      t.setTextColor(active ? ACCENT : MUTED);
      t.setTypeface(active ? MEDIUM : Typeface.DEFAULT);
      t.setBackground(active ? rounded(ACCENT_SOFT, 16, 0, 0) : ripple(Color.TRANSPARENT, 16));
    }
  }

  private void updateEmptyState() {
    emptyView.setOnClickListener(null);
    emptyView.setClickable(false);
    if (busy && screen.rows.isEmpty()) {
      emptyView.setText(screen.route.equals("chapters") ? "正在加载全部章节…" : "加载中…");
      emptyView.setTextColor(MUTED);
    } else if (screen.error != null && screen.rows.isEmpty()) {
      emptyView.setText("加载失败，点击重试");
      emptyView.setTextColor(ACCENT);
      emptyView.setOnClickListener(v -> load(false));
    } else if (screen.route.equals("search") && screen.arg.isEmpty()) {
      emptyView.setText("");
    } else if (screen.route.equals("downloads")) {
      emptyView.setText(
          switch (dlFilter) {
            case "active" -> "暂无正在下载的任务";
            case "failed" -> "暂无失败或取消的任务";
            default -> "暂无已完成的下载";
          });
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
    LinearLayout root;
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
      public boolean isEnabled(int position) {
        return !"header".equals(getItem(position).kind());
      }

      @Override
      public View getView(int position, View convertView, ViewGroup parent) {
        RowHolder h;
        LinearLayout row;
        if (convertView == null) {
          row = new LinearLayout(MainActivity.this);
          row.setOrientation(LinearLayout.HORIZONTAL);
          row.setGravity(Gravity.CENTER_VERTICAL);

          LinearLayout textCol = new LinearLayout(MainActivity.this);
          textCol.setOrientation(LinearLayout.VERTICAL);

          h = new RowHolder();
          h.root = row;
          h.title = new TextView(MainActivity.this);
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
          h.meta.setTextSize(13.5f);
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

        if ("header".equals(e.kind())) {
          row.setPadding(dp(16), dp(14), dp(16), dp(6));
          row.setMinimumHeight(dp(36));
          row.setBackgroundColor(BG);
          h.title.setText(e.title());
          h.title.setTextSize(13);
          h.title.setTypeface(MEDIUM);
          h.title.setTextColor(ACCENT);
          if (Build.VERSION.SDK_INT >= 28) h.title.setAccessibilityHeading(true);
          h.subtitle.setVisibility(View.GONE);
          h.meta.setVisibility(View.GONE);
          row.setAccessibilityDelegate(null);
          return row;
        }

        if (Build.VERSION.SDK_INT >= 28) h.title.setAccessibilityHeading(false);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.setMinimumHeight(dp(54));
        row.setBackgroundColor(Color.TRANSPARENT);
        h.title.setText(e.title());
        h.title.setTextSize(16);

        boolean isPlayingChapter =
            e.kind().equals("chapter")
                && player != null
                && player.getCurrentMediaItem() != null
                && e.key().equals(player.getCurrentMediaItem().mediaId);
        boolean isDimmed =
            (e.kind().equals("chapter") && Protocol.chapter(e.raw(), api.session).locked())
                || (e.kind().equals("batchChapter") && e.raw().optBoolean("disabled", false));

        if ("dangerAction".equals(e.kind())) {
          h.title.setTextColor(DANGER);
          h.title.setTypeface(MEDIUM);
        } else if (isPlayingChapter) {
          h.title.setTextColor(ACCENT);
          h.title.setTypeface(MEDIUM);
        } else if (isDimmed) {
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
          boolean isCheckedBatch =
              e.kind().equals("batchChapter") && e.raw().optBoolean("checked", false);
          boolean highlightMeta =
              e.meta().startsWith("点击安装")
                  || e.meta().startsWith("发现新版")
                  || isCheckedBatch
                  || "开启".equals(e.meta())
                  || ("acc_vip".equals(e.key()) && !"未开通".equals(e.meta()));
          h.meta.setTextColor(highlightMeta ? ACCENT : MUTED);
          h.meta.setTypeface(isCheckedBatch ? MEDIUM : Typeface.DEFAULT);
          h.meta.setVisibility(View.VISIBLE);
        }

        row.setAccessibilityDelegate(
            new View.AccessibilityDelegate() {
              @Override
              public void onInitializeAccessibilityNodeInfo(
                  View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if ("info".equals(e.kind())) {
                  info.setClickable(false);
                  info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
                } else if (e.kind().equals("batchChapter")
                    && !e.raw().optBoolean("disabled", false)) {
                  info.setCheckable(true);
                  info.setChecked(e.raw().optBoolean("checked", false));
                } else if (e.kind().equals("chapter")
                    && Protocol.chapter(e.raw(), api.session).downloadable()) {
                  info.addAction(
                      new AccessibilityNodeInfo.AccessibilityAction(
                          AccessibilityNodeInfo.ACTION_LONG_CLICK, "下载章节"));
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
        try {
          JSONArray children = e.raw().optJSONArray("children");
          if (children == null) children = new JSONArray();
          String query =
              Protocol.sectionFeedQuery(e.title(), Protocol.text(e.raw(), "recommend_text"));
          JSONObject spec = new JSONObject().put("query", query).put("seed", children);
          Screen s = new Screen(e.title(), "section", spec.toString());
          s.rows = Protocol.albums(children);
          open(s);
          load(false);
        } catch (Exception ex) {
          toast("栏目内容无法解析");
        }
      }
      case "album" -> {
        long id = Protocol.number(e.raw(), "album_id", "albumId", "id");
        openAlbum(id, e.title());
      }
      case "historyAlbum" -> openHistoryAlbum(e);
      case "chapter" -> playFromAlbum(Protocol.chapter(e.raw(), api.session));
      case "batchChapter" -> toggleBatchItem(e);
      case "downloadRecord" -> showDownloadDetails(e.key());
      case "setting" -> handleSettingClick(e.key());
      case "dangerAction" -> {
        if ("acc_logout".equals(e.key())) confirmLogout();
      }
      case "action" -> {
        switch (e.key()) {
          case "login" -> login();
          case "account" -> openAccountScreen();
          case "downloads" -> openDownloadManager();
          case "history" -> openHistory();
          case "settings" -> open(buildSettingsScreen());
          case "updates" -> updates.onUserTapCheckUpdate();
        }
      }
    }
  }

  private boolean longActivate(Protocol.Entry e) {
    if (e.kind().equals("chapter")) {
      long albumId = parseLong(screen.arg);
      AlbumCache cache = albumFolders.get(albumId);
      Protocol.Chapter c = Protocol.chapter(e.raw(), api.session);
      List<Protocol.Chapter> all =
          cache != null && !cache.chapters.isEmpty() ? cache.chapters : List.of(c);
      openBatchDownloadScreen(albumId, screen.title, all, c.id());
      return true;
    }
    return false;
  }

  private void openAlbum(long albumId, String title) {
    openAlbumWithFocus(albumId, title, "", 0L);
  }

  private void openAlbumWithFocus(
      long albumId, String title, String focusKey, long autoPlayChapterId) {
    Screen s = new Screen(title, "chapters", String.valueOf(albumId));
    AlbumCache cached = albumFolders.get(albumId);
    if (cached != null && !cached.chapters.isEmpty()) {
      s.rows = chaptersToEntries(cached.chapters);
      s.loaded = true;
      if (!focusKey.isEmpty()) {
        s.focus = focusKey;
        int idx = findEntryIndex(s.rows, focusKey);
        if (idx >= 0) {
          s.top = Math.max(0, idx - 2);
          s.offset = 0;
        }
        cached.focus = focusKey;
        cached.top = s.top;
        cached.offset = 0;
      } else {
        s.focus = cached.focus;
        s.top = cached.top;
        s.offset = cached.offset;
      }
      open(s);
      if (!s.focus.isEmpty()) render(true);
      if (autoPlayChapterId > 0) {
        autoPlayLoadedChapter(cached.chapters, autoPlayChapterId);
      }
    } else {
      if (!focusKey.isEmpty()) {
        s.focus = focusKey;
      }
      open(s);
      pendingAutoPlayChapterId = autoPlayChapterId;
      load(false);
    }
  }

  private int findEntryIndex(List<Protocol.Entry> rows, String key) {
    for (int i = 0; i < rows.size(); i++) {
      if (rows.get(i).key().equals(key)) return i;
    }
    return -1;
  }

  private void autoPlayLoadedChapter(List<Protocol.Chapter> chapters, long chapterId) {
    for (Protocol.Chapter ch : chapters) {
      if (ch.id() == chapterId) {
        playFromAlbum(ch);
        return;
      }
    }
  }

  private List<Protocol.Entry> chaptersToEntries(List<Protocol.Chapter> chapters) {
    Protocol.Session curSession = api.session;
    Protocol.PlaybackQuality playQ = settings.effectivePlaybackQuality(curSession);
    List<Protocol.Entry> entries = new ArrayList<>(chapters.size());
    for (Protocol.Chapter rawChapter : chapters) {
      Protocol.Chapter c = rawChapter.withSession(curSession);
      JSONObject raw = chapterToJson(c);
      String sub = "";
      if (!c.locked() && !c.trial() && history != null) {
        long resumeMs = history.getChapterResumeMs(c.id(), c.durationSec() * 1000L);
        if (resumeMs > 0) {
          sub = "上次听到 " + PlaybackHistory.formatTimeMs(resumeMs);
        }
      }
      entries.add(
          new Protocol.Entry("chapter:" + c.id(), c.title(), sub, c.badge(playQ), "chapter", raw));
    }
    return entries;
  }

  private JSONObject chapterToJson(Protocol.Chapter c) {
    try {
      JSONObject sound =
          new JSONObject()
              .put("id", c.id())
              .put("full_name", c.title())
              .put("duration", c.durationSec())
              .put("url_m3u8_normal", c.streams().normalPlay())
              .put("url_mp3_normal", c.streams().normalDownload())
              .put("url_mp3_higher", c.streams().high())
              .put("url_flac", c.streams().lossless())
              .put("url", c.streams().original());
      JSONObject o = new JSONObject().put("id", c.id()).put("soundInfo", sound);
      if (c.vipRequired()) o.put("is_vip", 1);
      if (c.svipRequired()) o.put("is_svip", 1);
      if (c.buyoutOrDemand()) o.put("is_buyout", 1);
      if (c.feeFlag()) o.put("is_free", 1);
      if (c.itemUnlocked()) o.put("can_play_full", 1);
      if (c.trialMs() > 0) o.put("freeDuration", c.trialMs() / 1000);
      return o;
    } catch (JSONException e) {
      return new JSONObject();
    }
  }

  private void capture() {
    if (list != null && screen != null) {
      screen.top = list.getFirstVisiblePosition();
      View v = list.getChildAt(0);
      screen.offset = v == null ? 0 : v.getTop();
      if (screen.route.equals("chapters")) {
        AlbumCache cache = albumFolders.get(parseLong(screen.arg));
        if (cache != null) {
          cache.top = screen.top;
          cache.offset = screen.offset;
          cache.focus = screen.focus;
        }
      }
    }
  }

  private void cancel() {
    generation++;
    busy = false;
    pendingAutoPlayChapterId = 0;
    pendingPlayerAction = null;
    if (pending != null) pending.cancel(true);
  }

  private record Page(
      List<Protocol.Entry> rows, List<Protocol.Chapter> chapters, boolean more) {}

  private void load(boolean append) {
    if (busy || screen == null) return;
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
                Page result =
                    target.route.equals("chapters")
                        ? fetchAllChapters(Long.parseLong(target.arg))
                        : fetch(target, page);
                runOnUiThread(
                    () -> {
                      if (destroyed || ticket != generation) return;
                      busy = false;
                      if (target.route.equals("chapters")) {
                        long albumId = parseLong(target.arg);
                        AlbumCache cache =
                            albumFolders.computeIfAbsent(
                                albumId, id -> new AlbumCache(id, target.title));
                        cache.chapters = result.chapters;
                        target.rows = result.rows;
                        target.page = 1;
                        target.more = false;
                        target.loaded = true;
                        String desiredFocus =
                            !target.focus.isEmpty() ? target.focus : cache.focus;
                        if (!desiredFocus.isEmpty()) {
                          target.focus = desiredFocus;
                          cache.focus = desiredFocus;
                          int idx = findEntryIndex(target.rows, desiredFocus);
                          if (idx >= 0) {
                            target.top = Math.max(0, idx - 2);
                            target.offset = 0;
                            cache.top = target.top;
                            cache.offset = 0;
                          }
                        }
                        long autoId = pendingAutoPlayChapterId;
                        pendingAutoPlayChapterId = 0;
                        if (screen == target) {
                          updateEmptyState();
                          adapter.notifyDataSetChanged();
                          if (!target.focus.isEmpty()) {
                            render(true);
                          }
                          if (autoId > 0) {
                            autoPlayLoadedChapter(result.chapters, autoId);
                          }
                        }
                        return;
                      }

                      boolean wasEmpty = target.rows.isEmpty();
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
                        if (!append && (wasEmpty || !target.route.equals("section"))) {
                          list.setSelection(0);
                        }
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

  /** Continuous all-pages chapter loader matching BunnyU.Core ChapterDownloader.AllChaptersAsync. */
  private Page fetchAllChapters(long albumId) throws Exception {
    if (api.session != null && !accountProfileSynced) {
      ensureAccountSyncedBlocking();
    }
    List<Protocol.Chapter> all = new ArrayList<>();
    Set<Long> ids = new HashSet<>();
    for (int page = 1; ; page++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      String url =
          Api.CONTENT
              + "v1/album/sound/index?albumId="
              + albumId
              + "&page="
              + page
              + "&pageSize=50&sort=0"
              + api.user();
      Object data = Protocol.data(api.get(url));
      JSONArray a =
          data instanceof JSONArray ? (JSONArray) data : ((JSONObject) data).optJSONArray("data");
      if (a == null && data instanceof JSONObject) a = ((JSONObject) data).optJSONArray("list");
      if (a == null && data instanceof JSONObject) a = ((JSONObject) data).optJSONArray("items");
      if (a == null) throw new JSONException("章节列表格式无法识别");
      int added = 0;
      for (int i = 0; i < a.length(); i++) {
        Protocol.Chapter c = Protocol.chapter(a.getJSONObject(i), api.session);
        if (c.id() > 0 && ids.add(c.id())) {
          all.add(c);
          added++;
        }
      }
      long total =
          data instanceof JSONObject ? Protocol.number((JSONObject) data, "total") : all.size();
      if (a.length() == 0 || (total > 0 && all.size() >= total) || a.length() < 50) {
        break;
      }
      if (added == 0) {
        break;
      }
    }
    return new Page(chaptersToEntries(all), all, false);
  }

  private Page fetch(Screen s, int page) throws Exception {
    int pageSize = settings.pageSize();
    List<Protocol.Entry> rows = new ArrayList<>();
    boolean more = false;

    if (s.route.equals("recommend")) {
      if (page == 1) {
        String recUrl =
            Api.CONTENT
                + "v1/album/audioDramaRecPage?userId="
                + (api.session == null ? 0 : api.session.id());
        Object recData = Protocol.data(api.get(recUrl));
        JSONArray sections = ((JSONObject) recData).getJSONArray("data");
        for (int i = 0; i < sections.length(); i++) {
          JSONObject o = sections.getJSONObject(i);
          JSONArray children = o.optJSONArray("children");
          String meta = children != null && children.length() > 0 ? "更多" : "";
          rows.add(
              new Protocol.Entry(
                  "section:" + i, Protocol.text(o, "title"), "", meta, "section", o));
        }
        try {
          String feedUrl =
              Api.CONTENT
                  + "v1/album/index/byCate?type=0&page=1&pageSize="
                  + pageSize
                  + api.user();
          JSONObject feedObj = (JSONObject) Protocol.data(api.get(feedUrl));
          JSONArray feedArr = feedObj.optJSONArray("data");
          if (feedArr != null && feedArr.length() > 0) {
            long total = Protocol.number(feedObj, "total");
            String hdr = total > 0 ? "全部推荐（共 " + total + " 部）" : "全部推荐";
            rows.add(new Protocol.Entry("hdr_rec_all", hdr, "", "", "header", new JSONObject()));
            rows.addAll(Protocol.albums(feedArr));
            more = total > 0 ? pageSize < total : feedArr.length() >= pageSize;
          }
        } catch (Exception ignored) {
          more = true;
        }
      } else {
        String feedUrl =
            Api.CONTENT
                + "v1/album/index/byCate?type=0&page="
                + page
                + "&pageSize="
                + pageSize
                + api.user();
        JSONObject feedObj = (JSONObject) Protocol.data(api.get(feedUrl));
        JSONArray feedArr = feedObj.optJSONArray("data");
        if (feedArr == null) feedArr = new JSONArray();
        rows.addAll(Protocol.albums(feedArr));
        long total = Protocol.number(feedObj, "total");
        more =
            feedArr.length() > 0
                && (total > 0 ? (long) page * pageSize < total : feedArr.length() >= pageSize);
      }
      return new Page(rows, List.of(), more);
    }

    if (s.route.equals("section")) {
      String query = "type=0";
      JSONArray seed = null;
      try {
        if (s.arg != null && s.arg.startsWith("{")) {
          JSONObject spec = new JSONObject(s.arg);
          query = spec.optString("query", "type=0");
          seed = spec.optJSONArray("seed");
        } else if (s.arg != null && !s.arg.isEmpty()) {
          query = s.arg;
        }
      } catch (Exception ignored) {
      }
      Set<String> seenKeys = new HashSet<>();
      if (page == 1 && seed != null) {
        for (Protocol.Entry e : Protocol.albums(seed)) {
          if (seenKeys.add(e.key())) rows.add(e);
        }
      }
      String feedUrl =
          Api.CONTENT
              + "v1/album/index/byCate?"
              + query
              + "&page="
              + page
              + "&pageSize="
              + pageSize
              + api.user();
      JSONObject feedObj = (JSONObject) Protocol.data(api.get(feedUrl));
      JSONArray feedArr = feedObj.optJSONArray("data");
      if (feedArr == null) feedArr = new JSONArray();
      for (Protocol.Entry e : Protocol.albums(feedArr)) {
        if (seenKeys.add(e.key())) rows.add(e);
      }
      long total = Protocol.number(feedObj, "total");
      more =
          feedArr.length() > 0
              && (total > 0 ? (long) page * pageSize < total : feedArr.length() >= pageSize);
      return new Page(rows, List.of(), more);
    }

    String url =
        switch (s.route) {
          case "categories" -> Api.AUTH + "v1/album/search/condition";
          case "category" ->
              Api.CONTENT
                  + "v1/album/index/byCate?album_sort_id="
                  + Api.encode(s.arg)
                  + "&page="
                  + page
                  + "&pageSize="
                  + pageSize
                  + api.user();
          case "search" ->
              Api.CONTENT
                  + "v1/search/all?keyword="
                  + Api.encode(s.arg)
                  + "&page="
                  + page
                  + "&pageSize="
                  + pageSize
                  + api.user();
          default -> throw new IllegalArgumentException("未知页面");
        };
    Object data = Protocol.data(api.get(url));
    if (s.route.equals("categories")) {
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
    } else {
      JSONObject o = (JSONObject) data;
      JSONArray a = o.optJSONArray(s.route.equals("search") ? "albums" : "data");
      if (a == null && s.route.equals("search")) a = new JSONArray();
      if (s.route.equals("search") && page == 1 && o.optJSONObject("album") != null)
        rows.addAll(Protocol.albums(new JSONArray().put(o.getJSONObject("album"))));
      rows.addAll(Protocol.albums(a));
      long total = Protocol.number(o, "albumTotal", "total");
      more =
          a.length() > 0
              && (total > 0 ? (long) page * pageSize < total : a.length() >= pageSize);
    }
    return new Page(rows, List.of(), more);
  }

  /** Queue playback with PlaybackQuality priority, trial clipping, resume, and auto-next. */
  private void playFromAlbum(Protocol.Chapter rawTarget) {
    Protocol.Chapter target = rawTarget.withSession(api.session);
    if (player == null) {
      pendingPlayerAction = () -> playFromAlbum(rawTarget);
      return;
    }
    if (target.locked()) {
      toast("该章节需会员或购买权限");
      return;
    }
    flushLiveHistoryProgress();
    String mediaId = "chapter:" + target.id();
    if (player.getCurrentMediaItem() != null
        && mediaId.equals(player.getCurrentMediaItem().mediaId)
        && player.getPlaybackState() != Player.STATE_IDLE
        && player.getPlaybackState() != Player.STATE_ENDED) {
      if (!player.isPlaying()) player.play();
      adapter.notifyDataSetChanged();
      return;
    }

    AppSettings.Values pref = settings.load();
    Protocol.PlaybackQuality playQ = settings.effectivePlaybackQuality(api.session);
    String targetUrl = target.playUrl(playQ);
    if (targetUrl.isEmpty()) {
      toast("该章节暂无可用音源");
      return;
    }

    long albumId = parseLong(screen.arg);
    String albumTitle = screen.title;
    AlbumCache cache = albumFolders.get(albumId);
    long durationMs = target.durationSec() * 1000L;
    long resumeMs =
        target.trial() || history == null ? 0L : history.getChapterResumeMs(target.id(), durationMs);

    if (target.trial() || cache == null || cache.chapters.isEmpty()) {
      player.setMediaItem(
          buildMediaItem(target, targetUrl, albumId, albumTitle, pref.downloadQuality()),
          resumeMs);
      player.prepare();
      player.play();
    } else {
      // Build contiguous unlocked queue around target so auto-advance & prev/next work cleanly
      int idx = -1;
      for (int i = 0; i < cache.chapters.size(); i++) {
        if (cache.chapters.get(i).id() == target.id()) {
          idx = i;
          break;
        }
      }
      if (idx < 0) {
        player.setMediaItem(
            buildMediaItem(target, targetUrl, albumId, albumTitle, pref.downloadQuality()),
            resumeMs);
      } else {
        int start = idx;
        while (start > 0) {
          Protocol.Chapter prev = cache.chapters.get(start - 1).withSession(api.session);
          if (prev.locked() || prev.trial() || prev.playUrl(playQ).isEmpty()) break;
          start--;
        }
        List<MediaItem> queue = new ArrayList<>();
        int startIndexInQueue = 0;
        for (int i = start; i < cache.chapters.size(); i++) {
          Protocol.Chapter ch = cache.chapters.get(i).withSession(api.session);
          if (ch.locked() || ch.trial()) break;
          String u = ch.playUrl(playQ);
          if (u.isEmpty()) break;
          if (i == idx) startIndexInQueue = queue.size();
          queue.add(buildMediaItem(ch, u, albumId, albumTitle, pref.downloadQuality()));
        }
        player.setMediaItems(queue, startIndexInQueue, resumeMs);
      }
      player.prepare();
      player.play();
    }

    if (history != null && albumId > 0 && !target.trial()) {
      history.saveProgress(albumId, albumTitle, target.id(), target.title(), resumeMs, durationMs);
    }
    adapter.notifyDataSetChanged();
  }

  private MediaItem buildMediaItem(
      Protocol.Chapter c,
      String playUrl,
      long albumId,
      String albumTitle,
      Protocol.DownloadQuality dlQ) {
    Bundle extras = new Bundle();
    extras.putLong("albumId", albumId);
    extras.putLong("chapterId", c.id());
    extras.putBoolean("trial", c.trial());
    if (c.durationSec() > 0) {
      extras.putLong("durationMs", c.durationSec() * 1000L);
    }
    String playFmt = Protocol.streamFormat(playUrl);
    if (!playFmt.isEmpty()) {
      extras.putString("format", playFmt);
    }
    String dlUrl = c.downloadable(dlQ) ? c.downloadUrl(dlQ) : c.download();
    if (c.downloadable() && !dlUrl.isEmpty()) {
      extras.putString("downloadUrl", dlUrl);
    }
    MediaItem.Builder item =
        new MediaItem.Builder()
            .setMediaId("chapter:" + c.id())
            .setUri(playUrl)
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
    return item.build();
  }

  private void flushLiveHistoryProgress() {
    if (history == null || player == null || player.getPlaybackState() != Player.STATE_READY) {
      return;
    }
    MediaItem cur = player.getCurrentMediaItem();
    if (cur == null || cur.mediaId == null || !cur.mediaId.startsWith("chapter:")) return;
    MediaMetadata meta = cur.mediaMetadata;
    Bundle ex = meta.extras;
    if (ex == null || ex.getBoolean("trial", false)) return;
    long alId = ex.getLong("albumId", 0L);
    long chId = ex.getLong("chapterId", 0L);
    if (alId <= 0 || chId <= 0) return;
    long dur = player.getDuration() > 0 ? player.getDuration() : ex.getLong("durationMs", 0L);
    String chTitle = meta.title != null ? meta.title.toString() : "";
    String alTitle = meta.artist != null ? meta.artist.toString() : "";
    history.saveProgress(alId, alTitle, chId, chTitle, player.getCurrentPosition(), dur);
  }

  private List<Protocol.Entry> buildHistoryRows() {
    flushLiveHistoryProgress();
    List<PlaybackHistory.AlbumRecord> records =
        history == null ? List.of() : history.listAlbums();
    List<Protocol.Entry> rows = new ArrayList<>(records.size());
    for (PlaybackHistory.AlbumRecord r : records) {
      JSONObject raw = new JSONObject();
      try {
        raw.put("albumId", r.albumId())
            .put("name", r.albumTitle())
            .put("chapterId", r.chapterId());
      } catch (JSONException ignored) {
      }
      rows.add(
          new Protocol.Entry(
              "history:" + r.albumId(),
              r.albumTitle(),
              r.chapterTitle(),
              r.progressText(),
              "historyAlbum",
              raw));
    }
    return rows;
  }

  private void openHistory() {
    Screen s = new Screen("最近播放", "history", "");
    s.loaded = true;
    s.rows = buildHistoryRows();
    open(s);
  }

  private void openHistoryAlbum(Protocol.Entry e) {
    flushLiveHistoryProgress();
    long albumId = e.raw().optLong("albumId", 0L);
    String albumTitle = e.title();
    long chapterId = e.raw().optLong("chapterId", 0L);
    if (albumId <= 0) return;
    if (chapterId <= 0) {
      openAlbum(albumId, albumTitle);
      return;
    }
    String focusKey = "chapter:" + chapterId;
    if (player != null
        && player.getCurrentMediaItem() != null
        && focusKey.equals(player.getCurrentMediaItem().mediaId)
        && player.getPlaybackState() != Player.STATE_IDLE) {
      if (player.getPlaybackState() == Player.STATE_ENDED) {
        player.seekTo(0);
      }
      if (!player.isPlaying()) {
        player.play();
      }
      openAlbumWithFocus(albumId, albumTitle, focusKey, 0L);
      return;
    }
    openAlbumWithFocus(albumId, albumTitle, focusKey, chapterId);
  }

  // ==================== Batch / Single Chapter Download Selection ====================

  private void openBatchDownloadScreen(
      long albumId, String albumName, List<Protocol.Chapter> chapters, Long singleChapterId) {
    batchAlbumId = albumId;
    batchAlbumName = albumName;
    batchChapters = new ArrayList<>(chapters.size());
    for (Protocol.Chapter c : chapters) batchChapters.add(c.withSession(api.session));
    batchCheckedIds.clear();

    Protocol.DownloadQuality q = settings.load().downloadQuality();
    int focusIndex = 0;
    for (int i = 0; i < batchChapters.size(); i++) {
      Protocol.Chapter c = batchChapters.get(i);
      if (singleChapterId != null) {
        if (c.id() == singleChapterId) {
          focusIndex = i;
          if (c.downloadable(q)) batchCheckedIds.add(c.id());
        }
      } else if (c.downloadable(q)) {
        batchCheckedIds.add(c.id());
      }
    }

    Screen s = new Screen("选择下载章节", "downloadSelect", String.valueOf(albumId));
    s.loaded = true;
    s.rows = buildBatchRows();
    if (singleChapterId != null && focusIndex > 0) {
      s.top = Math.max(0, focusIndex - 2);
      s.focus = "batch:" + singleChapterId;
    }
    open(s);
  }

  private List<Protocol.Entry> buildBatchRows() {
    Protocol.DownloadQuality q = settings.load().downloadQuality();
    List<Protocol.Entry> rows = new ArrayList<>(batchChapters.size());
    for (Protocol.Chapter c : batchChapters) {
      String reason = c.unavailableReason(q);
      boolean disabled = !reason.isEmpty();
      if (disabled) batchCheckedIds.remove(c.id());
      boolean checked = !disabled && batchCheckedIds.contains(c.id());
      String fmt = disabled ? "" : c.downloadFormat(q);
      String checkText = checked ? "已勾选" : "未勾选";
      String meta = disabled ? reason : (fmt.isEmpty() ? checkText : fmt + " · " + checkText);
      JSONObject raw = new JSONObject();
      try {
        raw.put("chapterId", c.id()).put("disabled", disabled).put("checked", checked);
      } catch (JSONException ignored) {
      }
      rows.add(new Protocol.Entry("batch:" + c.id(), c.title(), "", meta, "batchChapter", raw));
    }
    return rows;
  }

  private boolean areAllDownloadableChecked() {
    Protocol.DownloadQuality q = settings.load().downloadQuality();
    int downloadableCount = 0;
    for (Protocol.Chapter c : batchChapters) {
      if (c.downloadable(q)) {
        downloadableCount++;
        if (!batchCheckedIds.contains(c.id())) return false;
      }
    }
    return downloadableCount > 0;
  }

  private void toggleSelectAll(boolean select) {
    Protocol.DownloadQuality q = settings.load().downloadQuality();
    batchCheckedIds.clear();
    if (select) {
      for (Protocol.Chapter c : batchChapters) {
        if (c.downloadable(q)) batchCheckedIds.add(c.id());
      }
    }
    if (screen != null && screen.route.equals("downloadSelect")) {
      screen.rows = buildBatchRows();
      updateBatchHeaderAndFooter();
      adapter.notifyDataSetChanged();
    }
  }

  private void toggleBatchItem(Protocol.Entry e) {
    if (e.raw().optBoolean("disabled", false)) {
      toast(e.meta());
      return;
    }
    long id = e.raw().optLong("chapterId");
    if (!batchCheckedIds.remove(id)) {
      batchCheckedIds.add(id);
    }
    screen.rows = buildBatchRows();
    updateBatchHeaderAndFooter();
    adapter.notifyDataSetChanged();
  }

  private void updateBatchHeaderAndFooter() {
    Protocol.DownloadQuality q = settings.load().downloadQuality();
    qualityValueBtn.setText(q.label + " ▾");
    headerActionBtn.setText(areAllDownloadableChecked() ? "取消全选" : "全选");
    int count = batchCheckedIds.size();
    batchSubmitBtn.setText(count > 0 ? "开始下载（已选 " + count + " 章）" : "请勾选可下载章节");
    batchSubmitBtn.setEnabled(count > 0);
    batchSubmitBtn.setAlpha(count > 0 ? 1f : 0.45f);
  }

  private void pickBatchDownloadQuality() {
    Protocol.DownloadQuality[] values = Protocol.DownloadQuality.values();
    String[] labels = new String[values.length];
    for (int i = 0; i < values.length; i++) labels[i] = values[i].label;
    new AlertDialog.Builder(this)
        .setTitle("下载音质")
        .setItems(
            labels,
            (d, i) -> {
              settings.saveDownloadQuality(values[i]);
              if (screen != null && screen.route.equals("downloadSelect")) {
                screen.rows = buildBatchRows();
                updateBatchHeaderAndFooter();
                adapter.notifyDataSetChanged();
              }
            })
        .show();
  }

  private DownloadEngine.StorageTarget resolveConfiguredStorage() {
    String treeUri = settings.load().downloadTreeUri();
    if (!treeUri.isEmpty()) {
      DownloadEngine.SafStorageTarget saf =
          new DownloadEngine.SafStorageTarget(this, Uri.parse(treeUri));
      if (saf.isAvailable()) return saf;
    }
    return null;
  }

  private void requestDownloadFolder(boolean submitBatchOnSuccess) {
    pendingBatchAfterFolderPick = submitBatchOnSuccess;
    try {
      Intent intent =
          new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
              .addFlags(
                  Intent.FLAG_GRANT_READ_URI_PERMISSION
                      | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                      | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
      startActivityForResult(intent, PICK_DOWNLOAD_TREE);
    } catch (ActivityNotFoundException e) {
      // Fallback for trimmed ROMs without DocumentsUI
      File fallback = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
      if (fallback == null) fallback = new File(getFilesDir(), "downloads");
      if (submitBatchOnSuccess) {
        enqueueSelectedBatch(new DownloadEngine.FileStorageTarget(fallback));
      } else {
        toast("系统未提供文件夹选择器，将保存在应用音频目录");
      }
    }
  }

  private void submitBatchDownload() {
    if (batchCheckedIds.isEmpty()) {
      toast("请先勾选可下载的章节");
      return;
    }
    DownloadEngine.StorageTarget storage = resolveConfiguredStorage();
    if (storage == null) {
      requestDownloadFolder(true);
      return;
    }
    enqueueSelectedBatch(storage);
  }

  private void enqueueSelectedBatch(DownloadEngine.StorageTarget storage) {
    Protocol.DownloadQuality q = settings.load().downloadQuality();
    List<DownloadEngine.ChapterTask> tasks = new ArrayList<>();
    for (Protocol.Chapter c : batchChapters) {
      if (batchCheckedIds.contains(c.id()) && c.downloadable(q)) {
        tasks.add(new DownloadEngine.ChapterTask(c.id(), c.title(), c.downloadUrl(q)));
      }
    }
    if (tasks.isEmpty()) {
      toast("所选章节暂无可用下载地址");
      return;
    }
    int count = downloads.enqueue(batchAlbumId, batchAlbumName, tasks, storage);
    goBack();
    toast("已加入 " + count + " 个下载任务");
  }

  private void enqueueSingleNowPlayingDownload(
      long albumId, String albumName, long chapterId, String chapterName, String dlUrl) {
    DownloadEngine.StorageTarget storage = resolveConfiguredStorage();
    if (storage == null) {
      batchAlbumId = albumId;
      batchAlbumName = albumName.isEmpty() ? "兔U下载" : albumName;
      batchChapters =
          List.of(
              new Protocol.Chapter(
                  chapterId,
                  chapterName,
                  new Protocol.Streams("", dlUrl, dlUrl, dlUrl, dlUrl),
                  false,
                  false,
                  false,
                  false,
                  true,
                  true,
                  0,
                  0));
      batchCheckedIds.clear();
      batchCheckedIds.add(chapterId);
      if (nowPlayingDialog != null && nowPlayingDialog.isShowing()) nowPlayingDialog.dismiss();
      requestDownloadFolder(true);
      return;
    }
    downloads.enqueue(
        albumId,
        albumName.isEmpty() ? "兔U下载" : albumName,
        List.of(new DownloadEngine.ChapterTask(chapterId, chapterName, dlUrl)),
        storage);
    toast("已加入下载队列");
  }

  // ==================== Download Manager (3 Categories + Quiet Progress) ====================

  private void openDownloadManager() {
    Screen s = new Screen("下载管理", "downloads", "");
    s.loaded = true;
    open(s);
    syncDownloadScreenRows(true);
  }

  private List<DownloadEngine.Record> filteredDownloads() {
    List<DownloadEngine.Record> all = downloads.snapshot();
    List<DownloadEngine.Record> out = new ArrayList<>();
    for (DownloadEngine.Record r : all) {
      boolean match =
          switch (dlFilter) {
            case "active" ->
                r.state() == DownloadEngine.State.WAITING
                    || r.state() == DownloadEngine.State.RUNNING;
            case "completed" -> r.state() == DownloadEngine.State.COMPLETED;
            default ->
                r.state() == DownloadEngine.State.FAILED
                    || r.state() == DownloadEngine.State.CANCELED
                    || r.state() == DownloadEngine.State.INTERRUPTED;
          };
      if (match) out.add(r);
    }
    return out;
  }

  private String formatDownloadMeta(DownloadEngine.Record r) {
    return switch (r.state()) {
      case WAITING -> "排队中";
      case RUNNING ->
          r.total() > 0
              ? Math.min(100, r.bytes() * 100 / r.total()) + "%"
              : String.format(Locale.ROOT, "%.1f MB", r.bytes() / 1048576d);
      case COMPLETED -> "已完成";
      case FAILED -> "失败";
      case CANCELED -> "已取消";
      case INTERRUPTED -> "已中断";
    };
  }

  private void syncDownloadScreenRows(boolean fullRebuild) {
    if (screen == null || !screen.route.equals("downloads")) return;
    List<DownloadEngine.Record> listRecords = filteredDownloads();
    List<Protocol.Entry> newRows = new ArrayList<>(listRecords.size());
    for (DownloadEngine.Record r : listRecords) {
      newRows.add(
          new Protocol.Entry(
              r.id(),
              r.chapterName(),
              r.albumName(),
              formatDownloadMeta(r),
              "downloadRecord",
              new JSONObject()));
    }

    boolean structureSame = !fullRebuild && newRows.size() == lastDlCount && newRows.size() == screen.rows.size();
    if (structureSame) {
      for (int i = 0; i < newRows.size(); i++) {
        if (!newRows.get(i).key().equals(screen.rows.get(i).key())) {
          structureSame = false;
          break;
        }
      }
    }

    screen.rows = newRows;
    lastDlCount = newRows.size();

    if (structureSame && list != null) {
      // Quiet in-place update of visible progress text without rebuilding ListView or losing focus
      int first = list.getFirstVisiblePosition();
      for (int i = 0; i < list.getChildCount(); i++) {
        int pos = first + i;
        if (pos >= 0 && pos < newRows.size()) {
          View child = list.getChildAt(i);
          Object tag = child.getTag();
          if (tag instanceof RowHolder h) {
            Protocol.Entry e = newRows.get(pos);
            if (!h.meta.getText().toString().equals(e.meta())) {
              h.meta.setText(e.meta());
            }
          }
        }
      }
    } else {
      screen.focus = dlFocusByFilter.getOrDefault(dlFilter, "");
      updateEmptyState();
      adapter.notifyDataSetChanged();
    }
  }

  private void showDownloadDetails(String recordId) {
    DownloadEngine.Record target = null;
    for (DownloadEngine.Record r : downloads.snapshot()) {
      if (r.id().equals(recordId)) {
        target = r;
        break;
      }
    }
    if (target == null) return;
    final DownloadEngine.Record record = target;

    String progressLine =
        record.total() > 0
            ? String.format(
                Locale.ROOT,
                "%.1f%%（%.2f / %.2f MB）",
                Math.min(100d, record.bytes() * 100d / record.total()),
                record.bytes() / 1048576d,
                record.total() / 1048576d)
            : String.format(Locale.ROOT, "%.2f MB", record.bytes() / 1048576d);
    String timeStr =
        record.updatedAt() > 0
            ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                .format(new Date(record.updatedAt()))
            : "-";
    String detailText =
        "章节："
            + record.chapterName()
            + "\n专辑："
            + record.albumName()
            + "\n状态："
            + record.state().label
            + "\n进度："
            + progressLine
            + "\n保存位置："
            + (record.location().isEmpty() ? "-" : record.location())
            + "\n结果："
            + record.message()
            + "\n更新时间："
            + timeStr;

    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(14), dp(22), dp(6));

    TextView textView = new TextView(this);
    textView.setText(detailText);
    textView.setTextSize(14.5f);
    textView.setTextColor(INK);
    textView.setLineSpacing(dpF(5), 1f);
    textView.setFocusable(true);
    box.addView(textView);

    TextView copyBtn =
        flatAction(
            "复制进度信息",
            () -> {
              ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
              if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("下载进度", detailText));
                toast("已复制");
              }
            });
    LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(-2, -2);
    cpLp.topMargin = dp(8);
    box.addView(copyBtn, cpLp);

    AlertDialog.Builder b =
        new AlertDialog.Builder(this)
            .setTitle("下载详情")
            .setView(box)
            .setNegativeButton("关闭", null)
            .setOnDismissListener(d -> restoreCurrent());

    if (record.state() == DownloadEngine.State.COMPLETED && !record.fileUri().isEmpty()) {
      b.setPositiveButton(
          "离线播放",
          (d, w) -> {
            if (player == null) return;
            player.setMediaItem(
                new MediaItem.Builder()
                    .setMediaId("download:" + record.id())
                    .setUri(Uri.parse(record.fileUri()))
                    .setMediaMetadata(
                        new MediaMetadata.Builder()
                            .setTitle(record.chapterName())
                            .setArtist(record.albumName())
                            .build())
                    .build());
            player.prepare();
            player.play();
          });
      b.setNeutralButton(
          "移除记录",
          (d, w) -> {
            downloads.removeRecord(record.id());
            syncDownloadScreenRows(true);
          });
    } else if (downloads.canCancel(record)) {
      b.setPositiveButton(
          "取消本批任务",
          (d, w) -> {
            downloads.cancelBatch(record.batchId());
            syncDownloadScreenRows(true);
            toast("已取消本批任务");
          });
    } else if (record.state() != DownloadEngine.State.WAITING
        && record.state() != DownloadEngine.State.RUNNING) {
      b.setNeutralButton(
          "移除记录",
          (d, w) -> {
            downloads.removeRecord(record.id());
            syncDownloadScreenRows(true);
          });
    }

    AlertDialog dialog = b.create();
    dialog.show();
    if (dialog.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
      dialog
          .getButton(AlertDialog.BUTTON_POSITIVE)
          .setTextColor(downloads.canCancel(record) ? DANGER : ACCENT);
    }
    if (dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(DANGER);
    }
    if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE) != null) {
      dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(MUTED);
    }
  }

  // ==================== Settings Screen (General & Playback) ====================

  private Screen buildSettingsScreen() {
    AppSettings.Values v = settings.load();
    Screen s = new Screen("设置", "settings", "");
    s.loaded = true;

    s.rows.add(new Protocol.Entry("hdr_general", "常规", "", "", "header", new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "pageSize",
            "每页加载条数",
            "推荐、分类与搜索单次加载数量",
            settings.pageSize() + " 条",
            "setting",
            new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "dlLocation",
            "下载保存位置",
            AppSettings.readableLocation(v.downloadTreeUri()),
            "选择",
            "setting",
            new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "concurrency",
            "同时下载任务数",
            "",
            v.concurrentDownloads() + " 个",
            "setting",
            new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "dlSound",
            "下载完成后播放提示音",
            "",
            v.downloadCompleteSound() ? "开启" : "关闭",
            "setting",
            new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "autoUpdate",
            "启动自动检查更新",
            "",
            v.autoCheckUpdates() ? "开启" : "关闭",
            "setting",
            new JSONObject()));

    s.rows.add(new Protocol.Entry("hdr_playback", "播放", "", "", "header", new JSONObject()));
    Protocol.PlaybackQuality activePlayQ = settings.effectivePlaybackQuality(api.session);
    s.rows.add(
        new Protocol.Entry(
            "playQuality",
            "默认播放音质",
            "会员默认最高音质，手动修改后下次播放生效",
            activePlayQ.label,
            "setting",
            new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "volume", "播放音量", "", v.volume() + "%", "setting", new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "volStep",
            "音量调整百分比",
            "",
            v.volumeStepPercent() + "%",
            "setting",
            new JSONObject()));
    return s;
  }

  private void refreshSettingsInPlace() {
    if (screen != null && screen.route.equals("settings")) {
      Screen updated = buildSettingsScreen();
      updated.focus = screen.focus;
      updated.top = screen.top;
      updated.offset = screen.offset;
      screen = updated;
      adapter.notifyDataSetChanged();
    }
  }

  private void handleSettingClick(String key) {
    AppSettings.Values v = settings.load();
    switch (key) {
      case "pageSize" -> {
        int[] sizes = {20, 30, 50, 80, 100};
        String[] labels = {"20 条", "30 条", "50 条（默认）", "80 条", "100 条"};
        new AlertDialog.Builder(this)
            .setTitle("每页加载条数")
            .setItems(
                labels,
                (d, i) -> {
                  settings.savePageSize(sizes[i]);
                  rootCache.remove("recommend");
                  refreshSettingsInPlace();
                })
            .setOnDismissListener(d -> restoreCurrent())
            .show();
      }
      case "dlLocation" -> requestDownloadFolder(false);
      case "concurrency" -> {
        String[] labels = {"1 个", "2 个", "3 个", "4 个", "5 个"};
        new AlertDialog.Builder(this)
            .setTitle("同时下载任务数")
            .setItems(
                labels,
                (d, i) -> {
                  int count = i + 1;
                  settings.save(
                      new AppSettings.Values(
                          v.downloadTreeUri(),
                          v.downloadCompleteSound(),
                          v.volumeStepPercent(),
                          count,
                          v.autoCheckUpdates(),
                          v.playbackQuality(),
                          v.downloadQuality(),
                          v.volume()));
                  downloads.setConcurrency(count);
                  refreshSettingsInPlace();
                })
            .setOnDismissListener(d -> restoreCurrent())
            .show();
      }
      case "dlSound" -> {
        settings.save(
            new AppSettings.Values(
                v.downloadTreeUri(),
                !v.downloadCompleteSound(),
                v.volumeStepPercent(),
                v.concurrentDownloads(),
                v.autoCheckUpdates(),
                v.playbackQuality(),
                v.downloadQuality(),
                v.volume()));
        refreshSettingsInPlace();
      }
      case "autoUpdate" -> {
        settings.save(
            new AppSettings.Values(
                v.downloadTreeUri(),
                v.downloadCompleteSound(),
                v.volumeStepPercent(),
                v.concurrentDownloads(),
                !v.autoCheckUpdates(),
                v.playbackQuality(),
                v.downloadQuality(),
                v.volume()));
        refreshSettingsInPlace();
      }
      case "playQuality" -> {
        Protocol.PlaybackQuality[] all = Protocol.PlaybackQuality.values();
        String[] labels = new String[all.length];
        for (int i = 0; i < all.length; i++) labels[i] = all[i].label;
        new AlertDialog.Builder(this)
            .setTitle("默认播放音质")
            .setItems(
                labels,
                (d, i) -> {
                  settings.savePlaybackQuality(all[i]);
                  refreshSettingsInPlace();
                })
            .setOnDismissListener(d -> restoreCurrent())
            .show();
      }
      case "volume" -> showVolumeDialog();
      case "volStep" -> {
        int[] steps = {1, 2, 5, 10, 15, 20, 25, 50};
        String[] labels = new String[steps.length + 1];
        for (int i = 0; i < steps.length; i++) labels[i] = steps[i] + "%";
        labels[steps.length] = "自定义（1%–100%）";
        new AlertDialog.Builder(this)
            .setTitle("音量调整百分比")
            .setItems(
                labels,
                (d, i) -> {
                  if (i < steps.length) {
                    settings.save(
                        new AppSettings.Values(
                            v.downloadTreeUri(),
                            v.downloadCompleteSound(),
                            steps[i],
                            v.concurrentDownloads(),
                            v.autoCheckUpdates(),
                            v.playbackQuality(),
                            v.downloadQuality(),
                            v.volume()));
                    refreshSettingsInPlace();
                  } else {
                    promptCustomVolumeStep();
                  }
                })
            .setOnDismissListener(d -> restoreCurrent())
            .show();
      }
    }
  }

  private void promptCustomVolumeStep() {
    AppSettings.Values v = settings.load();
    LinearLayout box = new LinearLayout(this);
    box.setPadding(dp(20), dp(12), dp(20), dp(4));
    EditText input = new EditText(this);
    input.setHint("输入 1 到 100");
    input.setText(String.valueOf(v.volumeStepPercent()));
    input.setInputType(InputType.TYPE_CLASS_NUMBER);
    input.setSingleLine(true);
    input.setBackground(rounded(SUBTLE_BG, 10, 0, 0));
    input.setPadding(dp(14), dp(10), dp(14), dp(10));
    box.addView(input, new LinearLayout.LayoutParams(-1, -2));

    new AlertDialog.Builder(this)
        .setTitle("音量调整百分比")
        .setView(box)
        .setNegativeButton("取消", null)
        .setPositiveButton(
            "确定",
            (d, w) -> {
              try {
                int step = Integer.parseInt(input.getText().toString().trim());
                if (step < 1 || step > 100) {
                  toast("请输入 1 到 100 之间的数字");
                  return;
                }
                AppSettings.Values cur = settings.load();
                settings.save(
                    new AppSettings.Values(
                        cur.downloadTreeUri(),
                        cur.downloadCompleteSound(),
                        step,
                        cur.concurrentDownloads(),
                        cur.autoCheckUpdates(),
                        cur.playbackQuality(),
                        cur.downloadQuality(),
                        cur.volume()));
                refreshSettingsInPlace();
              } catch (NumberFormatException ex) {
                toast("请输入有效数字");
              }
            })
        .show();
  }

  // ==================== Player & Now Playing Bottom Sheet ====================

  private void updateMiniPlayerVisibility() {
    boolean hasMedia = player != null && player.getMediaItemCount() > 0;
    boolean hideOnBatch = screen != null && screen.route.equals("downloadSelect");
    miniPlayer.setVisibility(hasMedia && !hideOnBatch ? View.VISIBLE : View.GONE);
  }

  private void seekRelative(long delta) {
    if (player == null || player.getMediaItemCount() == 0) return;
    long end = player.getDuration();
    long position = Math.max(0, player.getCurrentPosition() + delta);
    if (end != C.TIME_UNSET && end > 0) position = Math.min(position, end);
    player.seekTo(position);
    syncNowPlayingProgress();
  }

  private void adjustVolumeByStep(int direction) {
    AppSettings.Values v = settings.load();
    int next = AppSettings.clamp(v.volume() + direction * v.volumeStepPercent(), 0, 100);
    setAppVolume(next);
  }

  private void setAppVolume(int percent) {
    int clamped = AppSettings.clamp(percent, 0, 100);
    settings.saveVolume(clamped);
    if (player != null) player.setVolume(clamped / 100f);
    if (sheetVolBtn != null) sheetVolBtn.setText("音量 " + clamped + "%");
    refreshSettingsInPlace();
  }

  private void showVolumeDialog() {
    AppSettings.Values initial = settings.load();
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(22), dp(14), dp(22), dp(8));

    TextView label = new TextView(this);
    label.setText(initial.volume() + "%");
    label.setTextSize(18);
    label.setTypeface(MEDIUM);
    label.setTextColor(INK);
    label.setGravity(Gravity.CENTER);
    box.addView(label);

    SeekBar bar = new SeekBar(this);
    bar.setMax(100);
    bar.setProgress(initial.volume());
    ColorStateList accentList = ColorStateList.valueOf(ACCENT);
    bar.setProgressTintList(accentList);
    bar.setThumbTintList(accentList);
    LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, -2);
    barLp.topMargin = dp(10);
    box.addView(bar, barLp);

    LinearLayout stepRow = new LinearLayout(this);
    stepRow.setOrientation(LinearLayout.HORIZONTAL);
    stepRow.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams stepLp = new LinearLayout.LayoutParams(-1, -2);
    stepLp.topMargin = dp(14);
    int step = initial.volumeStepPercent();

    TextView minus =
        pillButton(
            "-" + step + "%",
            SUBTLE_BG,
            INK,
            14,
            18,
            40,
            () -> {
              adjustVolumeByStep(-1);
              int cur = settings.load().volume();
              bar.setProgress(cur);
              label.setText(cur + "%");
            });
    TextView plus =
        pillButton(
            "+" + step + "%",
            SUBTLE_BG,
            INK,
            14,
            18,
            40,
            () -> {
              adjustVolumeByStep(1);
              int cur = settings.load().volume();
              bar.setProgress(cur);
              label.setText(cur + "%");
            });
    LinearLayout.LayoutParams plusLp = new LinearLayout.LayoutParams(-2, -2);
    plusLp.leftMargin = dp(16);
    stepRow.addView(minus);
    stepRow.addView(plus, plusLp);
    box.addView(stepRow, stepLp);

    bar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            if (fromUser) {
              label.setText(progress + "%");
              setAppVolume(progress);
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {}

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {}
        });

    new AlertDialog.Builder(this)
        .setTitle("播放音量")
        .setView(box)
        .setPositiveButton("确定", null)
        .setOnDismissListener(d -> restoreCurrent())
        .show();
  }

  private void updatePlayerUi() {
    if (player == null || player.getMediaItemCount() == 0) {
      updateMiniPlayerVisibility();
      if (nowPlayingDialog != null && nowPlayingDialog.isShowing()) nowPlayingDialog.dismiss();
      if (adapter != null) adapter.notifyDataSetChanged();
      return;
    }
    MediaMetadata meta = player.getMediaMetadata();
    CharSequence title = meta.title;
    String label = title == null || title.length() == 0 ? "正在播放" : title.toString();
    miniTitle.setText(label);
    miniTitle.setContentDescription("正在播放：" + label + "，点击打开播放面板");
    miniPlayBtn.setText(player.isPlaying() ? "暂停" : "播放");
    updateMiniPlayerVisibility();

    if (sheetTitle != null) sheetTitle.setText(label);
    if (sheetAlbum != null) {
      boolean isTrial = meta.extras != null && meta.extras.getBoolean("trial", false);
      String fmt = meta.extras == null ? "" : meta.extras.getString("format", "");
      String artist = meta.artist == null ? "" : meta.artist.toString();
      List<String> parts = new ArrayList<>();
      if (!artist.isEmpty()) parts.add(artist);
      if (!fmt.isEmpty()) parts.add(fmt);
      if (isTrial) parts.add("试听片段");
      String sub = String.join(" · ", parts);
      sheetAlbum.setText(sub);
      sheetAlbum.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
    }
    if (sheetPlayBtn != null) {
      sheetPlayBtn.setText(player.isPlaying() ? "暂停" : "播放");
    }
    if (sheetPrevBtn != null) {
      boolean hasPrev = player.hasPreviousMediaItem();
      sheetPrevBtn.setEnabled(hasPrev);
      sheetPrevBtn.setAlpha(hasPrev ? 1f : 0.35f);
    }
    if (sheetNextBtn != null) {
      boolean hasNext = player.hasNextMediaItem();
      sheetNextBtn.setEnabled(hasNext);
      sheetNextBtn.setAlpha(hasNext ? 1f : 0.35f);
    }
    if (sheetSpeedBtn != null) {
      float sp = player.getPlaybackParameters().speed;
      sheetSpeedBtn.setText(Math.abs(sp - 1f) < 0.01f ? "倍速" : trimSpeed(sp) + "x");
    }
    if (sheetVolBtn != null) {
      sheetVolBtn.setText("音量 " + settings.load().volume() + "%");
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
    sheetTitle = new TextView(this);
    sheetTitle.setText(meta.title == null ? "正在播放" : meta.title);
    sheetTitle.setTextSize(17.5f);
    sheetTitle.setTypeface(MEDIUM);
    sheetTitle.setTextColor(INK);
    sheetTitle.setMaxLines(2);
    sheetTitle.setEllipsize(TextUtils.TruncateAt.END);
    panel.addView(sheetTitle);

    sheetAlbum = new TextView(this);
    sheetAlbum.setTextSize(13.5f);
    sheetAlbum.setTextColor(MUTED);
    sheetAlbum.setSingleLine(true);
    sheetAlbum.setEllipsize(TextUtils.TruncateAt.END);
    LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, -2);
    alp.topMargin = dp(4);
    panel.addView(sheetAlbum, alp);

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
              sheetPos.setText(time(player.getDuration() * progress / 1000L));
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

    // Transport Row: Prev | -15s | Play/Pause | +15s | Next
    LinearLayout transport = new LinearLayout(this);
    transport.setOrientation(LinearLayout.HORIZONTAL);
    transport.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, -2);
    trLp.topMargin = dp(16);

    sheetPrevBtn =
        pillButton(
            "上一章",
            SUBTLE_BG,
            INK,
            13,
            12,
            42,
            () -> {
              if (player != null && player.hasPreviousMediaItem()) player.seekToPreviousMediaItem();
            });
    TextView rwBtn =
        pillButton("-15秒", SUBTLE_BG, INK, 13, 12, 42, () -> seekRelative(-15000));
    LinearLayout.LayoutParams gapLp1 = new LinearLayout.LayoutParams(-2, -2);
    gapLp1.leftMargin = dp(6);

    sheetPlayBtn =
        pillButton(
            player.isPlaying() ? "暂停" : "播放",
            ACCENT,
            Color.WHITE,
            15,
            22,
            46,
            () -> {
              if (player == null) return;
              if (player.isPlaying()) player.pause();
              else {
                if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
                player.play();
              }
            });
    sheetPlayBtn.setMinWidth(dp(84));
    LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(-2, -2);
    playLp.setMargins(dp(8), 0, dp(8), 0);

    TextView ffBtn =
        pillButton("+15秒", SUBTLE_BG, INK, 13, 12, 42, () -> seekRelative(15000));
    sheetNextBtn =
        pillButton(
            "下一章",
            SUBTLE_BG,
            INK,
            13,
            12,
            42,
            () -> {
              if (player != null && player.hasNextMediaItem()) player.seekToNextMediaItem();
            });
    LinearLayout.LayoutParams gapLp2 = new LinearLayout.LayoutParams(-2, -2);
    gapLp2.leftMargin = dp(6);

    transport.addView(sheetPrevBtn);
    transport.addView(rwBtn, gapLp1);
    transport.addView(sheetPlayBtn, playLp);
    transport.addView(ffBtn);
    transport.addView(sheetNextBtn, gapLp2);
    panel.addView(transport, trLp);

    // Secondary Utility Row: Speed | Volume | Timer | Optional Download
    LinearLayout tools = new LinearLayout(this);
    tools.setOrientation(LinearLayout.HORIZONTAL);
    tools.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams toolsLp = new LinearLayout.LayoutParams(-1, -2);
    toolsLp.topMargin = dp(14);

    float sp = player.getPlaybackParameters().speed;
    sheetSpeedBtn =
        flatAction(Math.abs(sp - 1f) < 0.01f ? "倍速" : trimSpeed(sp) + "x", this::pickSpeed);
    tools.addView(sheetSpeedBtn, new LinearLayout.LayoutParams(0, -2, 1));

    sheetVolBtn =
        flatAction("音量 " + settings.load().volume() + "%", this::showVolumeDialog);
    tools.addView(sheetVolBtn, new LinearLayout.LayoutParams(0, -2, 1));

    sheetTimerBtn = flatAction(timerLabel(), this::pickSleepTimer);
    tools.addView(sheetTimerBtn, new LinearLayout.LayoutParams(0, -2, 1));

    Bundle extras = meta.extras;
    String dlUrl = extras == null ? null : extras.getString("downloadUrl");
    if (dlUrl != null && !dlUrl.isEmpty()) {
      long alId = extras.getLong("albumId", 0);
      long chId = extras.getLong("chapterId", System.currentTimeMillis());
      String chTitle = meta.title == null ? "音频章节" : meta.title.toString();
      String alTitle = meta.artist == null ? "" : meta.artist.toString();
      TextView dlBtn =
          flatAction(
              "下载", () -> enqueueSingleNowPlayingDownload(alId, alTitle, chId, chTitle, dlUrl));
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
          sheetTitle = null;
          sheetAlbum = null;
          sheetSeek = null;
          sheetPos = null;
          sheetDur = null;
          sheetPrevBtn = null;
          sheetNextBtn = null;
          sheetPlayBtn = null;
          sheetSpeedBtn = null;
          sheetVolBtn = null;
          sheetTimerBtn = null;
          draggingSeek = false;
        });
    nowPlayingDialog = dialog;
    updatePlayerUi();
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
          long end = getSharedPreferences("settings", 0).getLong("sleepEnd", 0);
          if (end > 0 && System.currentTimeMillis() >= end) {
            if (player != null) player.pause();
            getSharedPreferences("settings", 0).edit().remove("sleepEnd").apply();
          }
          syncNowPlayingProgress();
          handler.postDelayed(this, 1000);
        }
      };

  // ==================== Account & Authentication ====================

  private void invalidateAccountState() {
    cancel();
    accountProfileSynced = false;
    albumFolders.clear();
    rootCache.remove("recommend");
    Screen searchScreen = rootCache.get("search");
    if (searchScreen != null) {
      searchScreen.rows.clear();
      searchScreen.page = 0;
      searchScreen.more = false;
      searchScreen.loaded = false;
    }
  }

  private void ensureAccountSyncedBlocking() {
    Protocol.Session target = api.session;
    if (target == null) return;
    try {
      Protocol.Session updated = api.fetchAccount(target);
      if (api.session != null && api.session.id() == target.id()) {
        api.session = updated;
        accountProfileSynced = true;
        try {
          Protocol.Session saved = credentials.load();
          if (saved != null && saved.id() == updated.id()) {
            credentials.save(updated);
          }
        } catch (Exception ignored) {
        }
      }
    } catch (Exception ignored) {
    }
  }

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
                  boolean vipChanged =
                      api.session.hasVip() != updated.hasVip()
                          || api.session.hasSvip() != updated.hasSvip();
                  api.session = updated;
                  accountProfileSynced = true;
                  try {
                    Protocol.Session saved = credentials.load();
                    if (saved != null && saved.id() == updated.id()) {
                      credentials.save(updated);
                    }
                  } catch (Exception ignored) {
                  }
                  if (vipChanged && screen != null && screen.route.equals("chapters")) {
                    AlbumCache cache = albumFolders.get(parseLong(screen.arg));
                    if (cache != null && !cache.chapters.isEmpty()) {
                      screen.rows = chaptersToEntries(cache.chapters);
                      adapter.notifyDataSetChanged();
                    }
                  }
                  refreshAccountInPlace();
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

  private Screen buildAccountScreen() {
    Screen s = new Screen("账号信息", "account", "");
    s.loaded = true;
    Protocol.Session cur = api.session;
    if (cur == null) return s;
    s.rows.add(
        new Protocol.Entry("acc_name", "账号昵称", "", cur.displayName(), "info", new JSONObject()));
    s.rows.add(
        new Protocol.Entry("acc_vip", "会员信息", "", cur.vipStatusLabel(), "info", new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "acc_expire", "有效期", "", cur.vipExpiryLabel(), "info", new JSONObject()));
    s.rows.add(
        new Protocol.Entry(
            "acc_id", "账号 ID", "", String.valueOf(cur.id()), "info", new JSONObject()));
    String masked = cur.maskedMobile();
    if (!masked.isEmpty()) {
      s.rows.add(new Protocol.Entry("acc_mobile", "手机号", "", masked, "info", new JSONObject()));
    }
    s.rows.add(new Protocol.Entry("acc_logout", "退出登录", "", "", "dangerAction", new JSONObject()));
    return s;
  }

  private void refreshAccountInPlace() {
    if (screen != null && screen.route.equals("account") && api.session != null) {
      Screen updated = buildAccountScreen();
      updated.focus = screen.focus;
      updated.top = screen.top;
      updated.offset = screen.offset;
      screen = updated;
      adapter.notifyDataSetChanged();
    }
  }

  private void openAccountScreen() {
    if (api.session == null) return;
    open(buildAccountScreen());
    syncAccountProfile(null, false);
  }

  private void confirmLogout() {
    new AlertDialog.Builder(this)
        .setTitle("退出当前账号？")
        .setNegativeButton("取消", null)
        .setPositiveButton(
            "退出",
            (d, w) -> {
              credentials.clear();
              api.session = null;
              invalidateAccountState();
              if (player != null) {
                player.stop();
                player.clearMediaItems();
              }
              if (screen != null && screen.route.equals("account")) {
                goBack();
              } else {
                refreshMine();
              }
            })
        .setOnDismissListener(d -> restoreCurrent())
        .show();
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
            send.setContentDescription(remain > 0 ? "重新获取（" + remain + " 秒）" : "获取验证码");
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
                            api.session = result;
                            invalidateAccountState();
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

  // ==================== Helpers & Lifecycle ====================

  private void restoreCurrent() {
    if (list == null || screen == null || screen.focus.isEmpty()) return;
    for (int i = 0; i < screen.rows.size(); i++) {
      if (screen.rows.get(i).key().equals(screen.focus)) {
        final int n = i;
        list.post(() -> focusRow(n));
        break;
      }
    }
  }

  private static long parseLong(String s) {
    try {
      return Long.parseLong(s);
    } catch (Exception e) {
      return 0;
    }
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
      state.putString("dlFilter", dlFilter);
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
    downloads.removeListener(downloadListener);
    if (updates != null) updates.detach();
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
    if (updates != null) updates.setResumed(true);
    if (screen != null && screen.route.equals("downloads")) {
      syncDownloadScreenRows(false);
    } else if (screen != null && screen.route.equals("mine")) {
      refreshMine();
    } else if (screen != null && screen.route.equals("history")) {
      screen.rows = buildHistoryRows();
      adapter.notifyDataSetChanged();
    }
  }

  @Override
  protected void onPause() {
    resumed = false;
    flushLiveHistoryProgress();
    if (updates != null) updates.setResumed(false);
    super.onPause();
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == UpdateUi.INSTALL_PERMISSION && updates != null) {
      updates.returnedFromSettings();
    } else if (request == PICK_DOWNLOAD_TREE) {
      boolean shouldSubmit = pendingBatchAfterFolderPick;
      pendingBatchAfterFolderPick = false;
      if (result == RESULT_OK && data != null && data.getData() != null) {
        Uri treeUri = data.getData();
        try {
          getContentResolver()
              .takePersistableUriPermission(
                  treeUri,
                  Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        settings.saveDownloadTreeUri(treeUri.toString());
        refreshSettingsInPlace();
        if (shouldSubmit) {
          DownloadEngine.StorageTarget storage = resolveConfiguredStorage();
          if (storage != null) enqueueSelectedBatch(storage);
        }
      } else if (shouldSubmit) {
        toast("未选择保存文件夹，尚未开始下载");
      }
    }
  }
}
