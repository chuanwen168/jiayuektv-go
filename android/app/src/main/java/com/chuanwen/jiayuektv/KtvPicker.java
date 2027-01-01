package com.chuanwen.jiayuektv;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 悠悠K歌 · 原生点歌面板（车机融合版 v3 界面 + 原生播放）。
 *
 * 视频层（PlayerView / VLCVideoLayout）始终在播不中断；点歌面板只占右侧
 * （约 52% 宽），底部是一条 dock：左＝点歌/收藏/已点三个彩色实心块，
 * 右＝深色玻璃底的播放控制（暂停 / 原唱伴唱 / 重唱 / 切歌 / 调）。
 * 顶栏：正在播放 + 「下一曲」胶囊 + 音轨 + 在线；
 * 底部细进度条；
 * 10 秒无操作自动隐藏顶栏 + 底部 dock（方向键唤回）。
 *
 * 与 MainActivity 的边界：本类只负责界面与焦点/隐藏；点歌、队列、音色等
 * 走 MainActivity 提供的方法（pickerEnqueue / pickerQueueTop / ...），
 * 播放状态由 MainActivity 轮询 / WS 后回调本类（onPlaying / setPaused /
 * setVoice / setOnline / refreshQueue）。
 */
public class KtvPicker {

    // ---------- 颜色（与 v3 原型一致） ----------
    private static final int C_TXT = 0xFFEEF1FF;
    private static final int C_DIM = 0xFF9296B8;
    private static final int C_MUTE = 0xFF5D6184;
    private static final int C_CYAN = 0xFF36D9F7;
    private static final int C_PINK = 0xFFFF4F9B;
    private static final int C_GREEN = 0xFF3DDC97;

    private static final int IDLE_MS = 10000;      // 10 秒无操作自动隐藏（顶栏+底部 dock）
    private static final long SEARCH_DEBOUNCE = 350;
    private static final int PAGE_SIZE = 200;

    private final MainActivity act;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    // ---------- 视图 ----------
    private FrameLayout root;
    private View controlBar;
    private LinearLayout topBar;
    private TextView tvTitle, tvArtist, tvNext, tvNextArtist, tvNextMore, tvTrack, tvNet;
    private View netDot;
    private LinearLayout dock;
    private LinearLayout dockOps;
    private LinearLayout tabSing, tabFav, tabQueue;
    private Button btnQDockPlay, btnQDockVoice, btnQDockRepeat, btnQDockNext, btnQDockKey, btnQSettings;
    private TextView queueBadge;
    private View progressFill;
    private TextView uiBanner;
    private FrameLayout panelWrap;
    private View pickerPane, queuePane, scrim;
    private TextView pickerTitle, pickerCnt;
    private EditText searchInput;
    private HorizontalScrollView chipsScroll;
    private LinearLayout chipsRow;
    private ListView songList;
    private TextView songEmpty;
    private Button pagerPrev, pagerNext;
    private TextView pagerInfo;
    private ListView queueList;
    private TextView queueEmptyBoxTitle, queueEmptyBoxSub;
    private LinearLayout queueEmptyBox;
    private TextView queueCnt;
    private Button btnClearQueue, btnRandom;
    private TextView pickerToast;

    // ---------- 状态 ----------
    private boolean serverReady = false;
    private boolean online = false;
    private boolean hasPlaying = false;
    private boolean paused = false;
    private boolean voiceOrig = true;
    private String playingTitle = "", playingArtist = "";
    private int songKey = 0;
    private String layer = "none";         // none | picker | queue
    private String pickerTab = "sing";     // sing | fav
    private String catLang = "", catGenre = "";
    private String keyword = "";
    private boolean usingTouch = true;
    private List<Song> allSongs = new ArrayList<>();
    private List<Song> favSongs = new ArrayList<>();
    private List<Song> visible = new ArrayList<>();
    private boolean songsLoaded = false;
    private boolean favLoaded = false;
    private boolean loadingSongs = false;
    private int pageIndex = 0;
    private List<QItem> queue = new ArrayList<>();
    private List<QItem> queueDisplay = new ArrayList<>();
    private final Set<Long> saving = new HashSet<>();
    private final Map<Long, String> cachedMap = new HashMap<>();
    private long playSongId = -1;
    private SongAdapter songAdapter;
    private QueueAdapter queueAdapter;

    // 自动隐藏
    private boolean uiHidden = false;
    private boolean dockHidden = false;
    private long lastActivity = SystemClock.uptimeMillis();
    private final Runnable hideTask = new Runnable() {
        @Override
        public void run() {
            checkIdleHide();
        }
    };
    private final Runnable toastHide = new Runnable() {
        @Override
        public void run() {
            if (pickerToast == null) return;
            pickerToast.animate().alpha(0f).setDuration(200).withEndAction(() -> {
                if (pickerToast != null) pickerToast.setVisibility(View.GONE);
            }).start();
        }
    };
    private final Runnable searchRun = new Runnable() {
        @Override
        public void run() {
            if ("picker".equals(layer)) rebuildVisible();
        }
    };
    private final Runnable panelFocusTask = new Runnable() {
        @Override
        public void run() {
            if (!"picker".equals(layer) || usingTouch) return;
            if (chipsRow.getChildCount() > 0) chipsRow.getChildAt(0).requestFocus();
            else searchInput.requestFocus();
        }
    };
    private final Runnable queueFocusTask = new Runnable() {
        @Override
        public void run() {
            if (!"queue".equals(layer) || usingTouch) return;
            focusFirstInQueue();
        }
    };

    // ---------- 数据模型 ----------
    static class Song {
        long id;
        String title = "", artist = "", language = "", genre = "";
        int tracks = 1;
        long playCount = 0;
    }

    static class QItem {
        long queueId, songId;
        String title = "", artist = "", nickname = "", status = "";
        int tracks = 1;
    }

    public KtvPicker(MainActivity act) {
        this.act = act;
    }

    // =====================================================================
    // 构建界面
    // =====================================================================

    void attach(FrameLayout root, View playerView, View vlcView, View touchLayer,
                View controlBar, View effectToast, View qrView) {
        this.root = root;
        this.controlBar = controlBar;

        // 顺序：遮罩 → 右侧面板 → 顶栏 → 进度条 → 底部 dock → banner → toast
        buildScrimAndPanel();
        buildTopBar();
        buildProgress();
        buildDock();
        buildBanner();
        buildToast();

        songAdapter = new SongAdapter();
        queueAdapter = new QueueAdapter();
        songList.setAdapter(songAdapter);
        queueList.setAdapter(queueAdapter);

        // 触摸面板/dock 时刷新活跃时间
        View.OnTouchListener touchReset = (v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                usingTouch = true;
                kick();
            }
            return false;
        };
        dock.setOnTouchListener(touchReset);
        topBar.setOnTouchListener(touchReset);
        panelWrap.setOnTouchListener(touchReset);

        // 面板宽度：min(520dp, 52% 屏宽)
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            int h = b - t;
            if (w <= 0 || panelWrap == null) return;
            int pw = Math.min(dp(520), (int) (w * 0.52f));
            ViewGroup.LayoutParams lp = panelWrap.getLayoutParams();
            if (lp.width != pw || lp.height != h) {
                lp.width = pw;
                lp.height = h;
                panelWrap.setLayoutParams(lp);
            }
            updatePaneReserve(); // topBar/dock 布局完成后取实测高度
        });
        // topBar/dock 自身首次布局后也要同步一次预留高度
        topBar.post(this::updatePaneReserve);
        dock.post(this::updatePaneReserve);

        refreshDockLabels();
        // 初始：顶栏+底部 dock 可见（与原型一致），10s 后自动隐藏
        setControlsVisible(true);
        uiBanner.setVisibility(View.GONE);
        resetIdleTimer();
    }

    private int dp(int v) {
        return Math.round(act.getResources().getDisplayMetrics().density * v);
    }

    private TextView tv(String text, int color, float size, boolean bold) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setIncludeFontPadding(false);
        return t;
    }

    private FrameLayout.LayoutParams flp(int w, int h, int gravity) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = gravity;
        return lp;
    }

    private LinearLayout.LayoutParams llp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    private Button qBtn(String text, boolean primary) {
        Button b = new Button(act);
        b.setText(text);
        b.setTextColor(primary ? 0xFF08202B : C_TXT);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setBackgroundResource(primary ? R.drawable.sel_qbtn_primary : R.drawable.sel_qbtn);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), 0, dp(9), 0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setSingleLine(true);
        b.setLayoutParams(llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));
        return b;
    }

    // ---------- 遮罩 + 右侧面板 ----------
    private void buildScrimAndPanel() {
        scrim = new View(act);
        scrim.setBackgroundColor(0x47000000);
        scrim.setClickable(true);
        scrim.setFocusable(false);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> closeLayers());
        root.addView(scrim, flp(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, 0));

        panelWrap = new FrameLayout(act);
        panelWrap.setVisibility(View.GONE);
        FrameLayout.LayoutParams plp = flp(0, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END);
        root.addView(panelWrap, plp);

        buildPickerPane();
        buildQueuePane();
        // 面板上下留出顶栏/底部 dock 的高度（按实际测量值，不用写死 dp）：
        // 顶栏盖住的标题行、底部盖住的「清空队列/随机来一首」都不会再被遮挡
        pickerPane.setPadding(0, topReserve, 0, dockReserve);
        queuePane.setPadding(0, topReserve, 0, dockReserve);
        panelWrap.addView(pickerPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panelWrap.addView(queuePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        queuePane.setVisibility(View.GONE);
    }

    /** 面板顶部/底部需避让的像素高度（取 topBar/dock 实际测量值+间距；未测量时用兜底值）。 */
    private int topReserve, dockReserve;
    private void updatePaneReserve() {
        int top = topBar != null && topBar.getHeight() > 0 ? topBar.getHeight() : dp(50);
        int bottom = dock != null && dock.getHeight() > 0 ? dock.getHeight() : dp(66);
        // 前后各留 4dp 空隙，避免贴着胶囊/按钮边缘
        top += dp(4);
        bottom += dp(4);
        if (top != topReserve || bottom != dockReserve) {
            topReserve = top;
            dockReserve = bottom;
            if (pickerPane != null) pickerPane.setPadding(0, topReserve, 0, dockReserve);
            if (queuePane != null) queuePane.setPadding(0, topReserve, 0, dockReserve);
        }
    }

    private LinearLayout makePane() {
        LinearLayout p = new LinearLayout(act);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackgroundResource(R.drawable.bg_picker_panel);
        p.setClickable(true);
        return p;
    }

    private LinearLayout makeHead(String title, TextView[] cntOut) {
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(8), dp(12), dp(6));
        TextView t = tv(title, C_TXT, 16, true);
        head.addView(t);
        TextView cnt = tv("", C_DIM, 11, false);
        cnt.setPadding(dp(8), 0, 0, 0);
        head.addView(cnt);
        cntOut[0] = cnt;
        View sp = new View(act);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        Button x = smallBtn("✕", R.drawable.sel_pbtn, C_TXT, dp(48), dp(48));
        x.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        x.setContentDescription("关闭");
        x.setOnClickListener(v -> { kick(); closeLayers(); });
        head.addView(x, llp(dp(32), dp(32)));
        return head;
    }

    private void buildPickerPane() {
        LinearLayout p = makePane();
        pickerPane = p;
        TextView[] cnt = new TextView[1];
        p.addView(makeHead("点歌", cnt), llp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        pickerCnt = cnt[0];
        // makeHead 返回的 head（LinearLayout）第 0 个子 View 就是标题 TextView
        pickerTitle = (TextView) ((LinearLayout) p.getChildAt(0)).getChildAt(0);

        // 搜索框
        searchInput = new EditText(act);
        searchInput.setHint("搜歌名 / 歌手，或首字母（如 zjl）");
        searchInput.setHintTextColor(C_MUTE);
        searchInput.setTextColor(C_TXT);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        searchInput.setSingleLine(true);
        searchInput.setBackgroundResource(R.drawable.bg_picker_search);
        searchInput.setPadding(dp(13), dp(8), dp(13), dp(8));
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        LinearLayout.LayoutParams slp = llp(LinearLayout.LayoutParams.MATCH_PARENT, dp(38));
        slp.leftMargin = dp(14);
        slp.rightMargin = dp(14);
        slp.bottomMargin = dp(6);
        p.addView(searchInput, slp);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                keyword = e.toString().trim();
                ui.removeCallbacks(searchRun);
                ui.postDelayed(searchRun, SEARCH_DEBOUNCE);
            }
        });

        // 分类 chips
        chipsScroll = new HorizontalScrollView(act);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        chipsScroll.setFocusable(false);
        chipsRow = new LinearLayout(act);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setPadding(dp(14), 0, dp(14), dp(6));
        chipsScroll.addView(chipsRow, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT, HorizontalScrollView.LayoutParams.WRAP_CONTENT));
        p.addView(chipsScroll, llp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ListView 权重区：列表或空态提示共用同一块剩余高度（两者互斥显示，不能让空态也占权重把高度对半分）
        FrameLayout listArea = new FrameLayout(act);
        songList = makeListView();
        listArea.addView(songList, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        songEmpty = tv("", C_MUTE, 13, false);
        songEmpty.setGravity(Gravity.CENTER);
        songEmpty.setPadding(dp(20), dp(20), dp(20), dp(20));
        songEmpty.setVisibility(View.GONE);
        listArea.addView(songEmpty, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        p.addView(listArea, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 分页条
        LinearLayout pager = new LinearLayout(act);
        pager.setOrientation(LinearLayout.HORIZONTAL);
        pager.setGravity(Gravity.CENTER_VERTICAL);
        pager.setPadding(dp(14), dp(2), dp(14), dp(6));
        pagerPrev = smallBtn("上一页", R.drawable.sel_pbtn, C_TXT, dp(0), dp(28));
        pagerPrev.setPadding(dp(14), 0, dp(14), 0);
        pagerInfo = tv("1/1", C_DIM, 12, false);
        pagerInfo.setPadding(dp(12), 0, dp(12), 0);
        pagerNext = smallBtn("下一页", R.drawable.sel_pbtn, C_TXT, dp(0), dp(28));
        pagerNext.setPadding(dp(14), 0, dp(14), 0);
        pagerPrev.setOnClickListener(v -> { kick(); usingTouch = true; if (pageIndex > 0) { pageIndex--; showPage(); } });
        pagerNext.setOnClickListener(v -> { kick(); usingTouch = true; if ((pageIndex + 1) * PAGE_SIZE < visible.size()) { pageIndex++; showPage(); } });
        pager.addView(pagerPrev);
        pager.addView(pagerInfo);
        pager.addView(pagerNext);
        LinearLayout.LayoutParams pglp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pglp.leftMargin = dp(2);
        p.addView(pager, pglp);
    }

    private void buildQueuePane() {
        LinearLayout p = makePane();
        queuePane = p;
        TextView[] cnt = new TextView[1];
        p.addView(makeHead("已点歌曲", cnt), llp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        queueCnt = cnt[0];

        queueList = makeListView();
        p.addView(queueList, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        queueEmptyBox = new LinearLayout(act);
        queueEmptyBox.setOrientation(LinearLayout.VERTICAL);
        queueEmptyBox.setGravity(Gravity.CENTER);
        queueEmptyBox.setPadding(dp(20), dp(20), dp(20), dp(20));
        TextView t1 = tv("还没有待唱歌曲", C_MUTE, 13, false);
        t1.setGravity(Gravity.CENTER);
        TextView t2 = tv("点底部「点歌」去选歌", C_MUTE, 13, false);
        t2.setGravity(Gravity.CENTER);
        queueEmptyBox.addView(t1);
        queueEmptyBox.addView(t2);
        queueEmptyBox.setVisibility(View.GONE);
        p.addView(queueEmptyBox, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        queueEmptyBoxTitle = t1;
        queueEmptyBoxSub = t2;

        LinearLayout actions = new LinearLayout(act);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(dp(14), dp(8), dp(14), dp(10));
        btnClearQueue = smallBtn("清空队列", R.drawable.sel_pbtn, 0xFFFF8FB8, dp(0), dp(34));
        btnClearQueue.setTextColor(0xFFFF8FB8);
        btnRandom = smallBtn("随机来一首", R.drawable.sel_pbtn, C_TXT, dp(0), dp(34));
        btnClearQueue.setOnClickListener(v -> { kick(); usingTouch = true; act.pickerQueueClearWaiting(); });
        btnRandom.setOnClickListener(v -> { kick(); usingTouch = true; act.pickerRandomEnqueue(); });
        LinearLayout.LayoutParams q1 = llp(0, dp(34));
        q1.weight = 1f;
        LinearLayout.LayoutParams q2 = llp(0, dp(34));
        q2.weight = 1f;
        q2.leftMargin = dp(8);
        actions.addView(btnClearQueue, q1);
        actions.addView(btnRandom, q2);
        p.addView(actions, llp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private ListView makeListView() {
        ListView lv = new ListView(act);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setSelector(android.R.color.transparent);
        lv.setCacheColorHint(0);
        lv.setClipToPadding(false);
        lv.setPadding(dp(12), dp(2), dp(12), dp(14));
        lv.setVerticalScrollBarEnabled(false);
        lv.setFocusable(false);
        lv.setItemsCanFocus(true);
        lv.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        return lv;
    }

    // ---------- 顶栏 ----------
    private void buildTopBar() {
        topBar = new LinearLayout(act);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(8), dp(16), dp(8));
        topBar.setMinimumHeight(dp(46));

        tvTitle = tv("—", C_TXT, 15, true);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        tvTitle.setMaxWidth(dp(200));
        topBar.addView(tvTitle);

        tvArtist = tv("", 0xFFB9BFE6, 12, false);
        tvArtist.setSingleLine(true);
        tvArtist.setEllipsize(TextUtils.TruncateAt.END);
        tvArtist.setPadding(dp(8), 0, 0, 0);
        topBar.addView(tvArtist);

        View spacer = new View(act);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        // 「下一曲」胶囊
        LinearLayout nextChip = new LinearLayout(act);
        nextChip.setOrientation(LinearLayout.HORIZONTAL);
        nextChip.setGravity(Gravity.CENTER_VERTICAL);
        nextChip.setBackgroundResource(R.drawable.bg_chip_next);
        nextChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        nextChip.addView(tv("下一曲", C_MUTE, 10, true));
        tvNext = tv("待点歌", C_DIM, 11.5f, true);
        tvNext.setSingleLine(true);
        tvNext.setEllipsize(TextUtils.TruncateAt.END);
        tvNext.setMaxWidth(dp(120));
        tvNext.setPadding(dp(5), 0, 0, 0);
        nextChip.addView(tvNext);
        tvNextArtist = tv("", C_DIM, 11, false);
        tvNextArtist.setSingleLine(true);
        tvNextArtist.setEllipsize(TextUtils.TruncateAt.END);
        tvNextArtist.setMaxWidth(dp(80));
        tvNextArtist.setPadding(dp(5), 0, 0, 0);
        nextChip.addView(tvNextArtist);
        tvNextMore = tv("", C_CYAN, 10, true);
        tvNextMore.setPadding(dp(6), 0, 0, 0);
        nextChip.addView(tvNextMore);
        LinearLayout.LayoutParams nlp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26));
        nlp.leftMargin = dp(8);
        topBar.addView(nextChip, nlp);

        // 音轨胶囊
        LinearLayout trackChip = new LinearLayout(act);
        trackChip.setOrientation(LinearLayout.HORIZONTAL);
        trackChip.setGravity(Gravity.CENTER_VERTICAL);
        trackChip.setBackgroundResource(R.drawable.bg_chip);
        trackChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        trackChip.addView(tv("音轨", C_MUTE, 10, true));
        tvTrack = tv("—", C_DIM, 11.5f, true);
        tvTrack.setPadding(dp(5), 0, 0, 0);
        trackChip.addView(tvTrack);
        LinearLayout.LayoutParams tlp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26));
        tlp.leftMargin = dp(6);
        topBar.addView(trackChip, tlp);

        // 在线胶囊
        LinearLayout netChip = new LinearLayout(act);
        netChip.setOrientation(LinearLayout.HORIZONTAL);
        netChip.setGravity(Gravity.CENTER_VERTICAL);
        netChip.setBackgroundResource(R.drawable.bg_chip);
        netChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        netDot = new View(act);
        netDot.setBackgroundResource(R.drawable.dot_offline);
        netChip.addView(netDot, llp(dp(6), dp(6)));
        tvNet = tv("离线", C_DIM, 11.5f, true);
        tvNet.setPadding(dp(5), 0, 0, 0);
        netChip.addView(tvNet);
        LinearLayout.LayoutParams netlp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26));
        netlp.leftMargin = dp(6);
        topBar.addView(netChip, netlp);

        // 设置入口
        btnQSettings = smallBtn("⚙ 设置", R.drawable.sel_pbtn, C_TXT, dp(0), dp(28));
        btnQSettings.setPadding(dp(10), 0, dp(10), 0);
        btnQSettings.setOnClickListener(v -> { kick(); act.pickerOpenSettings(); });
        LinearLayout.LayoutParams slp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28));
        slp.leftMargin = dp(6);
        topBar.addView(btnQSettings, slp);

        root.addView(topBar, flp(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
    }

    // ---------- 底部 dock ----------
    private void buildDock() {
        dock = new LinearLayout(act);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(16), dp(10), dp(16), dp(10));

        LinearLayout tabs = new LinearLayout(act);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        tabSing = tabBtn("🎤 点歌", R.drawable.sel_tab_sing);
        tabFav = tabBtn("❤ 收藏", R.drawable.sel_tab_fav);
        tabQueue = tabBtn("🎵 已点", R.drawable.sel_tab_queue);

        queueBadge = tv("0", 0xFFFFFFFF, 11, true);
        queueBadge.setBackgroundResource(R.drawable.bg_pbadge);
        queueBadge.setPadding(dp(5), 0, dp(5), 0);
        queueBadge.setGravity(Gravity.CENTER);
        queueBadge.setMinWidth(dp(18));
        queueBadge.setMinimumHeight(dp(18));
        LinearLayout.LayoutParams bglp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(18));
        bglp.leftMargin = dp(4);
        // tabBtn 的子 View 只有标题 TextView，badge 直接加在 tabQueue(LinearLayout) 上
        tabQueue.addView(queueBadge, bglp);

        LinearLayout.LayoutParams t1 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        tabs.addView(tabSing, t1);
        LinearLayout.LayoutParams t2 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        t2.leftMargin = dp(8);
        tabs.addView(tabFav, t2);
        LinearLayout.LayoutParams t3 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        t3.leftMargin = dp(8);
        tabs.addView(tabQueue, t3);
        LinearLayout.LayoutParams tabsLp = llp(0, LinearLayout.LayoutParams.WRAP_CONTENT);
        tabsLp.weight = 1f;
        dock.addView(tabs, tabsLp);

        // 右侧播放控制组
        dockOps = new LinearLayout(act);
        dockOps.setOrientation(LinearLayout.HORIZONTAL);
        dockOps.setGravity(Gravity.CENTER_VERTICAL);
        dockOps.setBackgroundResource(R.drawable.bg_dock_ops);
        dockOps.setPadding(dp(6), 0, dp(6), 0);
        btnQDockPlay = qBtn("⏸ 暂停", true);
        btnQDockPlay.setTextColor(0xFF08202B);
        btnQDockVoice = qBtn("🎤 原唱", false);
        btnQDockRepeat = qBtn("↺ 重唱", false);
        btnQDockNext = qBtn("⏭ 切歌", false);
        btnQDockKey = qBtn("调 C", false);
        dockOps.addView(btnQDockPlay, llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));
        LinearLayout.LayoutParams o2 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)); o2.leftMargin = dp(2);
        dockOps.addView(btnQDockVoice, o2);
        LinearLayout.LayoutParams o3 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)); o3.leftMargin = dp(2);
        dockOps.addView(btnQDockRepeat, o3);
        LinearLayout.LayoutParams o4 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)); o4.leftMargin = dp(2);
        dockOps.addView(btnQDockNext, o4);
        LinearLayout.LayoutParams o5 = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)); o5.leftMargin = dp(2);
        dockOps.addView(btnQDockKey, o5);
        dock.addView(dockOps, llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)));

        tabSing.setOnClickListener(v -> onTabClick("sing"));
        tabFav.setOnClickListener(v -> onTabClick("fav"));
        tabQueue.setOnClickListener(v -> onTabClick("queue"));
        btnQDockPlay.setOnClickListener(v -> { usingTouch = true; kick(); act.pickerTogglePlay(); });
        btnQDockVoice.setOnClickListener(v -> {
            usingTouch = true; kick();
            if (!hasPlaying) { toast("先点一首歌"); return; }
            act.pickerSwitchVoice();
        });
        btnQDockRepeat.setOnClickListener(v -> {
            usingTouch = true; kick();
            if (!hasPlaying) { toast("先点一首歌"); return; }
            act.pickerRepeat();
            toast("重唱");
        });
        btnQDockNext.setOnClickListener(v -> {
            usingTouch = true; kick();
            if (!hasPlaying) { toast("还没在播放"); return; }
            act.pickerNext();
            toast("已切歌 → 下一首");
        });
        btnQDockKey.setOnClickListener(v -> {
            usingTouch = true; kick();
            if (!hasPlaying) { toast("先点一首歌"); return; }
            songKey = songKey >= 6 ? -6 : songKey + 1;
            refreshDockLabels();
            toast("调性 " + keyName(songKey));
        });

        FrameLayout.LayoutParams dlp = flp(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(dock, dlp);
    }

    private LinearLayout tabBtn(String text, int bgRes) {
        LinearLayout b = new LinearLayout(act);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(bgRes);
        b.setClickable(true);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setMinimumWidth(dp(92));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setOnFocusChangeListener((v, has) -> {
            if (has) { usingTouch = false; kick(); }
        });
        TextView t = tv(text, C_TXT, 13, true);
        t.setSingleLine(true);
        b.addView(t);
        return b;
    }

    // ---------- 进度条 / banner / toast ----------
    private void buildProgress() {
        progressFill = new View(act);
        progressFill.setBackgroundColor(C_CYAN);
        root.addView(progressFill, flp(dp(0), dp(3), Gravity.BOTTOM));
        progressFill.setVisibility(View.GONE);
    }

    private void buildBanner() {
        uiBanner = tv("按方向键 唤出操作条", 0xFFCFE6FF, 11.5f, true);
        uiBanner.setBackgroundResource(R.drawable.bg_picker_toast);
        uiBanner.setPadding(dp(14), dp(6), dp(14), dp(6));
        uiBanner.setSingleLine(true);
        uiBanner.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = flp(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(12);
        root.addView(uiBanner, lp);
    }

    private void buildToast() {
        pickerToast = tv("", 0xFFE8FBFF, 13, true);
        pickerToast.setBackgroundResource(R.drawable.bg_picker_toast);
        pickerToast.setPadding(dp(18), dp(9), dp(18), dp(9));
        pickerToast.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = flp(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(64);
        root.addView(pickerToast, lp);
    }

    void toast(String msg) {
        if (pickerToast == null) return;
        pickerToast.setText(msg);
        pickerToast.setVisibility(View.VISIBLE);
        pickerToast.setAlpha(0f);
        pickerToast.animate().alpha(1f).setDuration(180).start();
        ui.removeCallbacks(toastHide);
        ui.postDelayed(toastHide, 1600);
    }

    // =====================================================================
    // 对外回调（MainActivity 调用）
    // =====================================================================

    void setServerReady(boolean ready) {
        this.serverReady = ready;
        if (ready && allSongs.isEmpty()) songsLoaded = false;
        resetIdleTimer();
    }

    void onServerChanged() {
        songsLoaded = false;
        favLoaded = false;
        allSongs.clear();
        favSongs.clear();
        visible.clear();
        queue.clear();
        queueDisplay.clear();
        playSongId = -1;
        if (songAdapter != null) songAdapter.notifyDataSetChanged();
        if (queueAdapter != null) queueAdapter.notifyDataSetChanged();
        updateBadge();
        applyQueue(queue);
        refreshQueue();
    }

    void setOnline(boolean on) {
        online = on;
        if (tvNet == null) return;
        tvNet.setText(on ? "在线" : "离线");
        tvNet.setTextColor(on ? C_GREEN : C_DIM);
        netDot.setBackgroundResource(on ? R.drawable.dot_online : R.drawable.dot_offline);
    }

    void setPaused(boolean p) {
        paused = p;
        refreshDockLabels();
    }

    void setVoice(boolean original) {
        voiceOrig = original;
        refreshDockLabels();
    }

    void onPlaying(boolean playing, String title, String artist, boolean pausedFlag) {
        boolean changed = playing != hasPlaying || !eq(title, playingTitle) || !eq(artist, playingArtist);
        hasPlaying = playing;
        paused = pausedFlag;
        playingTitle = title == null ? "" : title;
        playingArtist = artist == null ? "" : artist;
        if (tvTitle != null) {
            tvTitle.setText(hasPlaying ? (playingTitle.isEmpty() ? "请点歌" : playingTitle) : "—");
            tvArtist.setText(hasPlaying ? playingArtist : "");
        }
        if (changed) {
            refreshDockLabels();
            if ("picker".equals(layer)) songAdapter.notifyDataSetChanged();
        }
    }

    private boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 刷新待唱队列（GET /api/queue）。 */
    void refreshQueue() {
        if (!serverReady || Api.base == null || Api.base.isEmpty()) return;
        exec.execute(() -> {
            try {
                Api.HttpResult r = Api.get("/api/queue");
                if (r.code != 200) return;
                JSONArray arr = new JSONArray(r.body);
                final List<QItem> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    QItem q = new QItem();
                    q.queueId = o.optLong("queue_id", 0);
                    q.songId = o.optLong("song_id", 0);
                    q.title = o.optString("title", "");
                    q.artist = o.optString("artist", "");
                    q.nickname = o.optString("nickname", "");
                    q.status = o.optString("status", "");
                    q.tracks = o.isNull("audio_tracks") ? 1 : o.optInt("audio_tracks", 1);
                    list.add(q);
                }
                ui.post(() -> applyQueue(list));
            } catch (Exception ignored) {
            }
        });
    }

    private void applyQueue(List<QItem> list) {
        queue = list;
        QItem playing = null, next = null;
        int waiting = 0;
        for (QItem q : list) {
            if ("playing".equals(q.status)) { if (playing == null) playing = q; }
            else if (!"done".equals(q.status)) { if (next == null) next = q; waiting++; }
        }
        playSongId = playing != null ? playing.songId : -1;
        if (tvNext != null) {
            if (next != null) {
                tvNext.setText(next.title.isEmpty() ? "未知歌曲" : next.title);
                tvNext.setTextColor(0xFFFFFFFF);
                tvNextArtist.setText(next.artist == null ? "" : next.artist);
                tvNextMore.setText(waiting > 1 ? "+" + (waiting - 1) : "");
            } else {
                tvNext.setText("待点歌");
                tvNext.setTextColor(C_DIM);
                tvNextArtist.setText("");
                tvNextMore.setText("");
            }
        }
        updateBadge();
        if ("queue".equals(layer)) renderQueueList();
        if ("picker".equals(layer)) songAdapter.notifyDataSetChanged();
    }

    private void updateBadge() {
        int n = 0;
        for (QItem q : queue) if (!"done".equals(q.status)) n++;
        if (queueBadge != null) {
            queueBadge.setText(String.valueOf(n));
            queueBadge.setVisibility(("none".equals(layer) && n > 0) ? View.VISIBLE : View.GONE);
        }
    }

    boolean isShowing() {
        return !"none".equals(layer);
    }

    void release() {
        ui.removeCallbacksAndMessages(null);
        exec.shutdownNow();
    }

    // =====================================================================
    // 交互：面板开关 / tab
    // =====================================================================

    private void onTabClick(String tab) {
        usingTouch = true;
        kick();
        if ("queue".equals(tab)) {
            if ("queue".equals(layer)) { closeLayers(); return; }
            openQueuePane();
            return;
        }
        if ("picker".equals(layer) && tab.equals(pickerTab)) { closeLayers(); return; }
        openPicker(tab);
    }

    private void openPicker(String tab) {
        pickerTab = tab;
        layer = "picker";
        panelWrap.setVisibility(View.VISIBLE);
        pickerPane.setVisibility(View.VISIBLE);
        queuePane.setVisibility(View.GONE);
        scrim.setVisibility(View.VISIBLE);
        ensureControlsVisible();
        pickerTitle.setText("fav".equals(tab) ? "收藏" : "点歌");
        chipsScroll.setVisibility("sing".equals(tab) ? View.VISIBLE : View.GONE);
        catLang = "";
        catGenre = "";
        keyword = "";
        if (!searchInput.getText().toString().isEmpty()) searchInput.setText("");
        pageIndex = 0;
        refreshTabButtons();
        renderChips();
        if ("fav".equals(tab)) {
            if (favLoaded) rebuildVisible();
            else { visible = new ArrayList<>(); showPage(); }
        } else {
            if (songsLoaded) rebuildVisible();
            else { visible = new ArrayList<>(); showPage(); }
        }
        loadDataForTab(tab);
        ui.removeCallbacks(panelFocusTask);
        ui.postDelayed(panelFocusTask, 100);
        resetIdleTimer();
    }

    private void openQueuePane() {
        layer = "queue";
        panelWrap.setVisibility(View.VISIBLE);
        pickerPane.setVisibility(View.GONE);
        queuePane.setVisibility(View.VISIBLE);
        scrim.setVisibility(View.VISIBLE);
        ensureControlsVisible();
        refreshTabButtons();
        renderQueueList();
        refreshQueue();
        ui.removeCallbacks(queueFocusTask);
        ui.postDelayed(queueFocusTask, 100);
        resetIdleTimer();
    }

    private void closeLayers() {
        layer = "none";
        panelWrap.setVisibility(View.GONE);
        scrim.setVisibility(View.GONE);
        pickerPane.setVisibility(View.GONE);
        queuePane.setVisibility(View.GONE);
        refreshTabButtons();
        hideKeyboard();
        resetIdleTimer();
        if (!usingTouch) tabSing.requestFocus();
    }

    private void refreshTabButtons() {
        tabSing.setSelected("picker".equals(layer) && "sing".equals(pickerTab));
        tabFav.setSelected("picker".equals(layer) && "fav".equals(pickerTab));
        tabQueue.setSelected("queue".equals(layer));
        if (queueBadge != null) {
            int n = 0;
            for (QItem q : queue) if (!"done".equals(q.status)) n++;
            boolean show = "none".equals(layer) && n > 0;
            queueBadge.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private void focusFirstInQueue() {
        if (!"queue".equals(layer)) return;
        if (queueDisplay.size() > 0 && queueList.getChildCount() > 0) {
            View first = queueList.getChildAt(0);
            if (first != null) {
                // 找第一条卡片的第一焦点（置顶按钮）
                View card = ((ViewGroup) first).getChildAt(0);
                if (card != null) {
                    View target = card;
                    if (card instanceof ViewGroup && ((ViewGroup) card).getChildCount() > 0) {
                        View last = ((ViewGroup) card).getChildAt(((ViewGroup) card).getChildCount() - 1);
                        if (last.isFocusable()) target = last;
                    }
                    target.requestFocus();
                    return;
                }
            }
        }
        btnClearQueue.requestFocus();
    }

    // =====================================================================
    // 数据加载
    // =====================================================================

    private void loadDataForTab(String tab) {
        if (!serverReady || Api.base == null || Api.base.isEmpty()) {
            songEmpty.setText("请先设置服务器地址");
            songEmpty.setVisibility(View.VISIBLE);
            songList.setVisibility(View.GONE);
            return;
        }
        if ("fav".equals(tab)) {
            loadFavorites();
        } else {
            loadAllSongs();
        }
    }

    private void loadAllSongs() {
        if (loadingSongs) return;
        loadingSongs = true;
        if (allSongs.isEmpty()) {
            songEmpty.setText("加载曲库中…");
            songEmpty.setVisibility(View.VISIBLE);
            songList.setVisibility(View.GONE);
            hidePager();
        }
        exec.execute(() -> {
            try {
                Api.HttpResult r = Api.get("/api/songs");
                final List<Song> out = r.code == 200 ? parseSongs(r.body) : new ArrayList<>();
                ui.post(() -> {
                    loadingSongs = false;
                    allSongs = out;
                    songsLoaded = true;
                    if ("picker".equals(layer) && "sing".equals(pickerTab)) {
                        renderChips();
                        rebuildVisible();
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    loadingSongs = false;
                    songEmpty.setText("连接服务器失败，请检查服务器地址");
                    songEmpty.setVisibility(View.VISIBLE);
                    songList.setVisibility(View.GONE);
                    hidePager();
                });
            }
        });
    }

    private void loadFavorites() {
        if (loadingSongs) {
            // 正在加载曲库 → 稍后再试（避免同一 executor 串行排队过头）
        }
        loadingSongs = true;
        if (favSongs.isEmpty()) {
            songEmpty.setText("加载收藏中…");
            songEmpty.setVisibility(View.VISIBLE);
            songList.setVisibility(View.GONE);
            hidePager();
        }
        exec.execute(() -> {
            try {
                Api.HttpResult r = Api.get("/api/favorites?device=default");
                final List<Song> out = r.code == 200 ? parseSongs(r.body) : new ArrayList<>();
                ui.post(() -> {
                    loadingSongs = false;
                    favSongs = out;
                    favLoaded = true;
                    if ("picker".equals(layer) && "fav".equals(pickerTab)) rebuildVisible();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    loadingSongs = false;
                    songEmpty.setText("连接服务器失败，请检查服务器地址");
                    songEmpty.setVisibility(View.VISIBLE);
                    songList.setVisibility(View.GONE);
                    hidePager();
                });
            }
        });
    }

    private List<Song> parseSongs(String body) {
        List<Song> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(body);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Song s = new Song();
                s.id = o.optLong("id", 0);
                s.title = o.optString("title", "");
                s.artist = o.optString("artist", "");
                s.language = o.optString("language", "");
                s.genre = o.optString("genre", "");
                s.playCount = o.optLong("play_count", 0);
                s.tracks = o.isNull("audio_tracks") ? 1 : o.optInt("audio_tracks", 1);
                if (s.id > 0) out.add(s);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // =====================================================================
    // 分类 chips（语种 / 风格，来自全量曲库现算，与手机端分类点歌一致）
    // =====================================================================

    private void renderChips() {
        chipsRow.removeAllViews();
        List<String[]> chips = new ArrayList<>();
        chips.add(new String[]{"lang", "", "全部"});
        if ("sing".equals(pickerTab)) {
            Map<String, Integer> langs = new LinkedHashMap<>();
            Map<String, Integer> genres = new LinkedHashMap<>();
            for (Song s : allSongs) {
                String l = s.language == null ? "" : s.language.trim();
                String g = s.genre == null ? "" : s.genre.trim();
                if (!l.isEmpty()) {
                    Integer c = langs.get(l);
                    langs.put(l, c == null ? 1 : c + 1);
                }
                if (!g.isEmpty()) {
                    Integer c = genres.get(g);
                    genres.put(g, c == null ? 1 : c + 1);
                }
            }
            for (String l : langs.keySet()) chips.add(new String[]{"lang", l, l + " " + langs.get(l)});
            for (String g : genres.keySet()) chips.add(new String[]{"genre", g, g + " " + genres.get(g)});
        }
        for (int i = 0; i < chips.size(); i++) {
            final String[] c = chips.get(i);
            boolean sel;
            if ("lang".equals(c[0]) && c[1].isEmpty()) sel = catLang.isEmpty() && catGenre.isEmpty();
            else if ("lang".equals(c[0])) sel = c[1].equals(catLang);
            else sel = c[1].equals(catGenre);
            Button b = new Button(act);
            b.setText(c[2]);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setSelected(sel);
            b.setTextColor(sel ? 0xFF08202B : C_DIM);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            b.setBackgroundResource(R.drawable.sel_pchip);
            b.setStateListAnimator(null);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinimumHeight(0);
            b.setPadding(dp(12), 0, dp(12), 0);
            b.setFocusable(true);
            b.setFocusableInTouchMode(false);
            LinearLayout.LayoutParams lp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26));
            if (i > 0) lp.leftMargin = dp(6);
            b.setOnClickListener(v -> {
                usingTouch = true;
                kick();
                if ("lang".equals(c[0]) && c[1].isEmpty()) { catLang = ""; catGenre = ""; }
                else if ("lang".equals(c[0])) catLang = c[1].equals(catLang) ? "" : c[1];
                else catGenre = c[1].equals(catGenre) ? "" : c[1];
                pageIndex = 0;
                renderChips();
                rebuildVisible();
            });
            b.setOnFocusChangeListener((v, has) -> {
                if (has) {
                    usingTouch = false;
                    kick();
                    chipsScroll.smoothScrollTo(Math.max(0, v.getLeft() - dp(40)), 0);
                }
            });
            chipsRow.addView(b, lp);
        }
    }

    // =====================================================================
    // 过滤 + 分页
    // =====================================================================

    private void rebuildVisible() {
        if (!"picker".equals(layer)) return;
        String kw = keyword.trim().toLowerCase();
        List<Song> src = "fav".equals(pickerTab) ? favSongs : allSongs;
        List<Song> out = new ArrayList<>();
        for (Song s : src) {
            if ("sing".equals(pickerTab)) {
                String l = s.language == null ? "" : s.language.trim();
                String g = s.genre == null ? "" : s.genre.trim();
                if (!catLang.isEmpty() && !catLang.equals(l)) continue;
                if (!catGenre.isEmpty() && !catGenre.equals(g)) continue;
            }
            if (!kw.isEmpty()) {
                String t = s.title == null ? "" : s.title.toLowerCase();
                String a = s.artist == null ? "" : s.artist.toLowerCase();
                if (!(t.contains(kw) || a.contains(kw) || initials(s.title).toLowerCase().startsWith(kw))) continue;
            }
            out.add(s);
        }
        visible = out;
        pageIndex = 0;
        showPage();
    }

    private void hidePager() {
        pagerPrev.setVisibility(View.GONE);
        pagerInfo.setVisibility(View.GONE);
        pagerNext.setVisibility(View.GONE);
    }

    private void showPage() {
        if (songList == null) return;
        int total = visible.size();
        int pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        if (pageIndex >= pages) pageIndex = pages - 1;
        int from = pageIndex * PAGE_SIZE;
        int to = Math.min(total, from + PAGE_SIZE);
        songAdapter.setData(new ArrayList<>(visible.subList(from, to)));
        pickerCnt.setText(total > 0 ? total + " 首" : "");
        boolean empty = total == 0;
        if (empty) {
            songList.setVisibility(View.GONE);
            songEmpty.setVisibility(View.VISIBLE);
            if (!loadingSongs) {
                songEmpty.setText("fav".equals(pickerTab)
                        ? "还没有收藏歌曲\n在点歌列表点右侧 ♡ 收藏"
                        : (allSongs.isEmpty() && songsLoaded ? "曲库为空，请先在管理后台扫描曲库"
                        : "没有匹配的歌曲，换个关键词试试"));
            }
            hidePager();
        } else {
            songList.setVisibility(View.VISIBLE);
            songEmpty.setVisibility(View.GONE);
            if (pages > 1) {
                pagerPrev.setVisibility(View.VISIBLE);
                pagerInfo.setVisibility(View.VISIBLE);
                pagerNext.setVisibility(View.VISIBLE);
                pagerInfo.setText((pageIndex + 1) + "/" + pages);
                pagerPrev.setEnabled(pageIndex > 0);
                pagerPrev.setAlpha(pageIndex > 0 ? 1f : 0.35f);
                pagerNext.setEnabled(pageIndex < pages - 1);
                pagerNext.setAlpha(pageIndex < pages - 1 ? 1f : 0.35f);
            } else {
                hidePager();
            }
            songList.setSelection(0);
        }
    }

    // =====================================================================
    // 列表适配器
    // =====================================================================

    private class SongAdapter extends BaseAdapter {
        private List<Song> data = new ArrayList<>();

        void setData(List<Song> l) {
            data = l;
            notifyDataSetChanged();
        }

        @Override public int getCount() { return data.size(); }

        @Override public Object getItem(int position) { return data.get(position); }

        @Override public long getItemId(int position) { return data.get(position).id; }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            Song s = data.get(position);
            boolean queued = isQueued(s.id);
            boolean inPlay = s.id == playSongId;

            LinearLayout wrap = new LinearLayout(act);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(0, dp(2), 0, dp(2));

            final LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackgroundResource(R.drawable.sel_pitem);
            card.setPadding(dp(10), dp(6), dp(10), dp(6));
            card.setFocusable(true);
            card.setFocusableInTouchMode(false);
            card.setClickable(true);
            card.setOnClickListener(v -> {
                usingTouch = true;
                kick();
                if (isQueued(s.id) || s.id == playSongId) { toast("已在队列中"); refreshQueue(); return; }
                act.pickerEnqueue(s.id, "我");
            });
            card.setOnFocusChangeListener((v, has) -> {
                if (has) {
                    usingTouch = false;
                    kick();
                    View p = (View) v.getParent();
                    if (p instanceof ListView) {
                        ((ListView) p).requestRectangleOnScreen(new Rect(0, 0, v.getWidth(), v.getHeight()), true);
                    }
                }
            });

            // 封面
            TextView cover = tv("♫", 0xCCFFFFFF, 20, true);
            cover.setGravity(Gravity.CENTER);
            cover.setBackgroundResource(R.drawable.bg_pbadge);
            card.addView(cover, llp(dp(38), dp(38)));

            // 信息
            LinearLayout info = new LinearLayout(act);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setPadding(dp(10), 0, dp(4), 0);
            LinearLayout.LayoutParams ilp = llp(0, LinearLayout.LayoutParams.WRAP_CONTENT);
            ilp.weight = 1f;
            LinearLayout titleRow = new LinearLayout(act);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = tv(s.title.isEmpty() ? "未知歌曲" : s.title, C_TXT, 13.5f, true);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            titleRow.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            boolean multi = s.tracks >= 2;
            TextView badge = tv(multi ? "双轨" : "单轨", multi ? C_GREEN : 0xFFFFD35C, 10, true);
            badge.setBackgroundResource(multi ? R.drawable.sel_pbtn_on : R.drawable.bg_pbadge);
            badge.setPadding(dp(6), dp(2), dp(6), dp(2));
            LinearLayout.LayoutParams blp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(6);
            titleRow.addView(badge, blp);
            info.addView(titleRow);
            String sub = (s.artist == null ? "" : s.artist) + (inPlay ? " · 正在播放" : "");
            TextView a = tv(sub, C_DIM, 11, false);
            a.setSingleLine(true);
            a.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(a);
            card.addView(info, ilp);

            // 收藏心形
            final boolean favOn = isFav(s.id);
            Button fav = smallBtn(favOn ? "♥" : "♡", favOn ? R.drawable.sel_pfav_on : R.drawable.sel_pfav,
                    favOn ? C_PINK : C_DIM, dp(34), dp(34));
            fav.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            fav.setContentDescription(favOn ? "取消收藏" : "收藏");
            fav.setOnClickListener(v -> {
                usingTouch = true;
                kick();
                toggleFav(s.id, !favOn);
            });
            card.addView(fav, llp(dp(34), dp(34)));

            // 缓存：缓存 → 缓存中… → 已存
            final boolean saved = cachedMap.containsKey(s.id);
            final boolean busy = saving.contains(s.id);
            Button sv;
            if (saved) sv = smallBtn("已存", R.drawable.sel_pbtn_on, C_CYAN, dp(54), dp(34));
            else if (busy) sv = smallBtn("缓存中…", R.drawable.sel_pbtn, C_CYAN, dp(54), dp(34));
            else sv = smallBtn("缓存", R.drawable.sel_pbtn, C_DIM, dp(54), dp(34));
            sv.setContentDescription(saved ? "已缓存到服务端" : "缓存到服务端");
            sv.setOnClickListener(v -> {
                usingTouch = true;
                kick();
                saveSong(s.id);
            });
            LinearLayout.LayoutParams svlp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34));
            svlp.leftMargin = dp(6);
            card.addView(sv, svlp);

            // 点歌按钮
            final boolean isQueuedNow = queued || inPlay;
            Button add = isQueuedNow
                    ? smallBtn("✓ 已点", R.drawable.sel_pbtn_on, C_GREEN, dp(62), dp(36))
                    : smallBtn("＋ 点歌", R.drawable.sel_pbtn, C_TXT, dp(62), dp(36));
            add.setOnClickListener(v -> {
                usingTouch = true;
                kick();
                if (isQueued(s.id) || s.id == playSongId) { toast("已在队列中"); refreshQueue(); return; }
                act.pickerEnqueue(s.id, "我");
            });
            LinearLayout.LayoutParams al = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36));
            al.leftMargin = dp(6);
            card.addView(add, al);

            wrap.addView(card, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            return wrap;
        }
    }

    private Button smallBtn(String text, int bgRes, int color, int w, int h) {
        Button b = new Button(act);
        b.setText(text);
        b.setTextColor(color);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setBackgroundResource(bgRes);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        LinearLayout.LayoutParams lp = llp(LinearLayout.LayoutParams.WRAP_CONTENT, h);
        if (w > 0) lp.width = w;
        b.setLayoutParams(lp);
        b.setOnFocusChangeListener((v, has) -> {
            if (has) {
                usingTouch = false;
                kick();
                View cur = v;
                while (cur != null && !(cur instanceof ListView)) cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                if (cur != null) ((ListView) cur).requestRectangleOnScreen(new Rect(0, 0, v.getWidth(), v.getHeight()), true);
            }
        });
        return b;
    }

    private boolean isQueued(long songId) {
        for (QItem q : queue) {
            if (q.songId == songId && !"done".equals(q.status)) return true;
        }
        return false;
    }

    private boolean isFav(long songId) {
        for (Song s : favSongs) if (s.id == songId) return true;
        return false;
    }

    // ---------- 收藏（服务端 /api/favorites，device=default） ----------
    private void toggleFav(long songId, boolean add) {
        if (add) {
            Song sc = null;
            for (Song s : allSongs) if (s.id == songId) { sc = s; break; }
            final String title = sc != null ? sc.title : "";
            if (sc != null && !isFav(songId)) favSongs.add(0, sc);
            favLoaded = true;
            toast("已收藏《" + title + "》");
            songAdapter.notifyDataSetChanged();
            exec.execute(() -> {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", "default");
                    Api.HttpResult r = Api.post("/api/favorites/" + songId, b);
                    if (r.code != 200) favLoaded = false;
                } catch (Exception ignored) {
                }
                ui.post(() -> { if ("picker".equals(layer) && "fav".equals(pickerTab)) rebuildVisible(); });
            });
        } else {
            Song found = null;
            for (Song s : favSongs) if (s.id == songId) { found = s; break; }
            if (found != null) favSongs.remove(found);
            toast("已取消收藏《" + (found != null ? found.title : "") + "》");
            songAdapter.notifyDataSetChanged();
            exec.execute(() -> {
                try {
                    Api.delete("/api/favorites/" + songId + "?device=default");
                } catch (Exception ignored) {
                }
                ui.post(() -> { if ("picker".equals(layer) && "fav".equals(pickerTab)) rebuildVisible(); });
            });
        }
    }

    // ---------- 手动缓存：触发该歌 HLS 转码缓存（POST /api/preload，服务端幂等） ----------
    private void saveSong(long songId) {
        if (cachedMap.containsKey(songId) || saving.contains(songId)) return;
        saving.add(songId);
        songAdapter.notifyDataSetChanged();
        exec.execute(() -> {
            boolean ok = false;
            try {
                JSONObject b = new JSONObject();
                b.put("song_id", songId);
                Api.HttpResult r = Api.post("/api/preload", b);
                ok = r.code == 200;
            } catch (Exception ignored) {
            }
            final boolean fok = ok;
            ui.post(() -> {
                saving.remove(songId);
                if (fok) {
                    cachedMap.put(songId, "1");
                    String title = "";
                    for (Song s : allSongs) if (s.id == songId) { title = s.title; break; }
                    toast("《" + title + "》已缓存到服务端");
                } else {
                    toast("缓存失败（歌曲文件缺失或服务端不支持）");
                }
                songAdapter.notifyDataSetChanged();
            });
        });
    }

    // ---------- 已点队列 ----------
    private void renderQueueList() {
        List<QItem> out = new ArrayList<>();
        for (QItem q : queue) if ("playing".equals(q.status)) out.add(q);
        for (QItem q : queue) if (!"playing".equals(q.status) && !"done".equals(q.status)) out.add(q);
        queueDisplay = out;
        queueCnt.setText(out.isEmpty() ? "" : out.size() + " 首");
        queueAdapter.notifyDataSetChanged();
        boolean empty = out.isEmpty();
        queueList.setVisibility(empty ? View.GONE : View.VISIBLE);
        queueEmptyBox.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (!empty) queueList.setSelection(0);
    }

    private class QueueAdapter extends BaseAdapter {
        @Override public int getCount() { return queueDisplay.size(); }

        @Override public Object getItem(int position) { return queueDisplay.get(position); }

        @Override public long getItemId(int position) { return queueDisplay.get(position).queueId; }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            final QItem q = queueDisplay.get(position);
            final int pos = position;
            boolean playing = "playing".equals(q.status);

            LinearLayout wrap = new LinearLayout(act);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(0, dp(2), 0, dp(2));
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackgroundResource(playing ? R.drawable.bg_qcard_playing : R.drawable.bg_qcard);
            card.setPadding(dp(10), dp(6), dp(10), dp(6));
            card.setFocusable(true);
            card.setFocusableInTouchMode(false);
            card.setClickable(true);
            card.setOnFocusChangeListener((v, has) -> {
                if (has) {
                    usingTouch = false;
                    kick();
                    View p = (View) v.getParent();
                    if (p instanceof ListView) {
                        ((ListView) p).requestRectangleOnScreen(new Rect(0, 0, v.getWidth(), v.getHeight()), true);
                    }
                }
            });

            TextView idx = tv(playing ? "▶" : String.valueOf(pos + 1), playing ? C_CYAN : C_MUTE, 12, true);
            idx.setGravity(Gravity.CENTER);
            idx.setMinWidth(dp(18));
            card.addView(idx, llp(dp(18), LinearLayout.LayoutParams.WRAP_CONTENT));

            LinearLayout qi = new LinearLayout(act);
            qi.setOrientation(LinearLayout.VERTICAL);
            qi.setPadding(dp(8), 0, dp(4), 0);
            LinearLayout.LayoutParams qlp = llp(0, LinearLayout.LayoutParams.WRAP_CONTENT);
            qlp.weight = 1f;
            TextView t = tv(q.title.isEmpty() ? "未知歌曲" : q.title, C_TXT, 13, true);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            qi.addView(t);
            String who = playing ? "播放中" : (q.nickname == null || q.nickname.isEmpty() ? "" : q.nickname);
            TextView a = tv((q.artist == null ? "" : q.artist) + (who.isEmpty() ? "" : " · " + who),
                    playing ? C_CYAN : C_DIM, 11, false);
            a.setSingleLine(true);
            a.setEllipsize(TextUtils.TruncateAt.END);
            qi.addView(a);
            card.addView(qi, qlp);

            if (!playing) {
                Button top = smallBtn("↑", R.drawable.sel_pbtn, C_DIM, dp(30), dp(30));
                top.setContentDescription("置顶");
                top.setOnClickListener(v -> {
                    usingTouch = true;
                    kick();
                    act.pickerQueueTop(q.queueId);
                    toast("已置顶");
                });
                LinearLayout.LayoutParams tl = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30));
                tl.leftMargin = dp(6);
                card.addView(top, tl);

                Button del = smallBtn("✕", R.drawable.sel_pbtn, C_DIM, dp(30), dp(30));
                del.setContentDescription("删除");
                del.setOnClickListener(v -> {
                    usingTouch = true;
                    kick();
                    act.pickerQueueDelete(q.queueId);
                });
                LinearLayout.LayoutParams dl = llp(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30));
                dl.leftMargin = dp(6);
                card.addView(del, dl);
            }
            wrap.addView(card, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            return wrap;
        }
    }

    // =====================================================================
    // dock 标签
    // =====================================================================

    private void refreshDockLabels() {
        if (btnQDockPlay == null) return;
        btnQDockPlay.setText(paused ? "▶ 继续" : "⏸ 暂停");
        if (hasPlaying) {
            btnQDockVoice.setText(voiceOrig ? "🎤 原唱" : "🎧 伴唱");
            btnQDockVoice.setTextColor(voiceOrig ? C_GREEN : 0xFFFF8FB8);
        } else {
            btnQDockVoice.setText("🎤 原唱");
            btnQDockVoice.setTextColor(C_TXT);
        }
        btnQDockKey.setText("调 " + keyName(songKey));
        if (tvTrack != null) {
            tvTrack.setText(hasPlaying ? (voiceOrig ? "原唱" : "伴唱") : "—");
            tvTrack.setTextColor(hasPlaying ? (voiceOrig ? C_GREEN : C_PINK) : C_DIM);
        }
    }

    private String keyName(int k) {
        if (k == 0) return "C";
        return (k > 0 ? "+" : "") + k;
    }

    // =====================================================================
    // 自动隐藏 / 遥控器
    // =====================================================================

    /** 用户有任何操作：刷新活跃时间；若 UI 处于隐藏态则唤回。 */
    void kick() {
        lastActivity = SystemClock.uptimeMillis();
        if (uiHidden || dockHidden) showUI();
        resetIdleTimer();
    }

    void resetIdleTimer() {
        ui.removeCallbacks(hideTask);
        if ("none".equals(layer)) ui.postDelayed(hideTask, IDLE_MS);
    }

    /** MainActivity 定时调用：到点且无面板时隐藏顶栏/底部 dock。 */
    void hideControlsByTimeout() {
        if (!"none".equals(layer)) return;
        long idle = SystemClock.uptimeMillis() - lastActivity;
        if (idle >= IDLE_MS && !uiHidden) hideUISilently();
    }

    private void checkIdleHide() {
        if (!"none".equals(layer)) return;
        if (SystemClock.uptimeMillis() - lastActivity >= IDLE_MS) hideUISilently();
    }

    private void hideUISilently() {
        if ("none".equals(layer)) return;
        uiHidden = true;
        dockHidden = false;
        setControlsVisible(false);
    }

    private void showUI() {
        boolean wasHidden = uiHidden || dockHidden;
        uiHidden = false;
        dockHidden = false;
        setControlsVisible(true);
        lastActivity = SystemClock.uptimeMillis();
        resetIdleTimer();
        if (wasHidden && !usingTouch) tabSing.requestFocus();
    }

    /** 确保顶栏/底部 dock 可见（打开面板时用，不抢焦点）。 */
    private void ensureControlsVisible() {
        uiHidden = false;
        dockHidden = false;
        setControlsVisible(true);
    }

    /** 控制顶栏/底部 dock/进度条/提示的可见性；旧的悬浮 controlBar 由 dock 取代（始终隐含）。 */
    private void setControlsVisible(boolean visible) {
        if (topBar != null) topBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (dock != null) dock.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (uiBanner != null) uiBanner.setVisibility(visible ? View.GONE : View.VISIBLE);
        if (progressFill != null) progressFill.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (controlBar != null) controlBar.setVisibility(View.GONE);
    }

    /**
     * 遥控器方向键：返回 true 表示已消费。
     * 隐藏态 → 任何方向键先唤回 UI 并聚焦「点歌」；
     * 其余 → 交给系统焦点导航（空间搜索）。
     */
    boolean handleDpadKey(int keyCode) {
        if (uiHidden || dockHidden) {
            uiHidden = false;
            dockHidden = false;
            setControlsVisible(true);
            lastActivity = SystemClock.uptimeMillis();
            resetIdleTimer();
            tabSing.requestFocus();
            return true;
        }
        View cur = act.getCurrentFocus();
        if (cur == null || !isInRoot(cur)) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) btnQDockPlay.requestFocus();
            else tabSing.requestFocus();
            return true;
        }
        return false;
    }

    private boolean isInRoot(View v) {
        View p = v;
        while (p != null) {
            if (p == root) return true;
            p = (p.getParent() instanceof View) ? (View) p.getParent() : null;
        }
        return false;
    }

    /**
     * 返回键：面板打开 → 收面板；再按 → 收底部 dock；再按 → 隐藏 UI；
     * 最后返回 false 交给 MainActivity 弹退出确认。
     */
    boolean handleBackKey() {
        if (!"none".equals(layer)) { closeLayers(); return true; }
        if (!uiHidden && !dockHidden) {
            dockHidden = true;
            uiHidden = false;
            setControlsVisible(false);
            lastActivity = SystemClock.uptimeMillis();
            return true;
        }
        if (!uiHidden) {
            hideUISilently();
            return true;
        }
        return false;
    }

    /** 触摸：点视频空白区（MainActivity touchLayer）时调用；返回 true 表示已消费。 */
    boolean handleTouchLayer() {
        usingTouch = true;
        kick();
        if (!"none".equals(layer)) { closeLayers(); return true; }
        if (!uiHidden && !dockHidden) {
            dockHidden = true;
            setControlsVisible(false);
            lastActivity = SystemClock.uptimeMillis();
            return true;
        }
        return true;
    }

    // =====================================================================
    // 拼音首字母（与网页端同一份映射表，保证搜索结果一致）
    // =====================================================================

    static final String PM_PAIRS = "啊A阿A爱A安A暗A岸A昂A傲A澳A哎A唉A挨A艾A按A案A把B八B吧B白B百B拜B班B伴B半B帮B包B宝B保B报B爸B背B被B本B比B彼B别B变B冰B病B步B布B不B波B博B奔B笔B标B才C唱C超C沉C成C城C出C春C层C灿C参C差C残C草C彩C仓C曾C丛C此C词C从C存C长C称C初C创C除C曹C采C大D当D道D地D第D懂D多D断D带D动D等D的D登D都D对D独D淡D蝶D跌D灯D点D额E而E恩E鹅E呢E俄E发F飞F分F风F父F复F放F方F烦F飘F奋F赴F费F封F丰F富F感G高G个G给G更G光G归G过G国G跟G共G孤G挂G贵G滚G干G刚G格G歌G还H海H好H和H后H花H回H害H恨H红H很H含H欢H黄H喉H呼H怀H家J见J今J经J就J记J旧J解J几J敬J降J吉J将J进J静J角J坚J开K看K哭K快K苦K靠K空K可K跨K来L浪L老L乐L了L里L留L落L泪L蓝L凉L恋L路L旅L懒L没M明M梦M面M迷M美M满M慢M么M莫M那N年N你N难N念N南N哪N哦O噢O欧O旁P漂P平P片P起Q前Q千Q情Q轻Q去Q求Q亲Q其Q切Q然R让R热R人R忍R柔R三S伤S上S少S失S说S随S生S声S思S是S岁S太T特T天T听T同T头T痛T万W为W我W无W往W忘W晚W想X象X小X心X星X现X希X寻X也Y一Y已Y忆Y因Y用Y又Y有Y眼Y烟Y要Y云Y以Y遥Y夜Y鱼Y再Z在Z找Z真Z中Z走Z总Z紫Z知Z赵Z张Z郑Z周Z庄Z怎Z醉Z";
    static final String PB_CHARS = "啊芭擦搭蛾发噶哈击喀垃妈拿哦啪期然撒塌挖昔压匝";
    static final String PB_VALS = "ABCDEFGHJKLMNOPQRSTWXYZ";

    private static HashMap<Character, Character> pmMap;
    private static final HashMap<Character, Character> pyCharCache = new HashMap<>();
    private static final HashMap<String, String> initialsCache = new HashMap<>();

    private static char getPY(char ch) {
        Character c = pyCharCache.get(ch);
        if (c != null) return c;
        char result;
        char code = ch;
        if (code < 0x4E00 || code > 0x9FFF) {
            result = ((code >= 'a' && code <= 'z') || (code >= 'A' && code <= 'Z')) ? Character.toUpperCase(code)
                    : ((code >= '0' && code <= '9') ? code : '#');
        } else {
            result = '#';
            if (pmMap == null) {
                pmMap = new HashMap<>();
                for (int i = 0; i + 1 < PM_PAIRS.length(); i += 2) {
                    pmMap.put(PM_PAIRS.charAt(i), PM_PAIRS.charAt(i + 1));
                }
            }
            Character v = pmMap.get(ch);
            if (v != null) {
                result = v;
            } else {
                // 区间兜底：取码点 <= 当前字的最后一个字母段起点
                for (int i = PB_CHARS.length() - 1; i >= 0; i--) {
                    if (code >= PB_CHARS.charAt(i)) {
                        result = PB_VALS.charAt(i);
                        break;
                    }
                }
            }
        }
        pyCharCache.put(ch, result);
        return result;
    }

    static String initials(String str) {
        if (str == null || str.isEmpty()) return "";
        String cached = initialsCache.get(str);
        if (cached != null) return cached;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < str.length(); i++) {
            char ch = str.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            sb.append(getPY(ch));
        }
        String out = sb.toString();
        if (initialsCache.size() > 4000) initialsCache.clear();
        initialsCache.put(str, out);
        return out;
    }
}
