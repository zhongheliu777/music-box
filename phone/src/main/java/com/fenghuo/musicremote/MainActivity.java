package com.fenghuo.musicremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final String PREFS = "musicremote";
    private static final String KEY_HISTORY = "history";
    private static final String KEY_LYRIC_SIZE = "lyricSize";
    private static final String KEY_LYRIC_OFFSET = "lyricOffsetMs";
    private static final String KEY_LIGHT = "lightTheme";
    private static final int REQ_PICK = 1001;

    private AutoCompleteTextView etHost;
    private ArrayAdapter<String> hostAdapter;
    private List<String> history = new ArrayList<String>();
    private TextView tvStatus, tvBottom;
    private Button btnConnectMain, btnRefreshMain, btnUploadMain;
    private LinearLayout uploadBox;
    private TextView tvUpload;
    private android.widget.ProgressBar pbUpload;
    private TextView tvPlayState, tvNowPlaying, tvNowSource, tvTime, tvLyrics;
    private LinearLayout nowCard;
    private LinearLayout songList;
    private SeekBar seek, volume;
    private EditText etSearch;
    private FrameLayout content;
    private View pageRemote, pageLibrary;
    private Button tabRemote, tabLibrary;

    private String selfVer = "";
    private boolean lightTheme = true;
    private int colBg, colCard, colCardBorder, colText, colDim, colAccent, colGreen,
            colGood, colBad, colHint, colGroup, colPrimaryText;
    private int currentPage = 0, lastPage = 0;
    private ApiClient api;
    private String host = "";
    private List<ApiClient.Track> tracks = new ArrayList<ApiClient.Track>();
    private ApiClient.Status status;
    private final Handler handler = new Handler();

    private boolean connected = false;
    private String lastErr = "未连接";
    private long lastOk = 0;
    private boolean statusBusy = false, refreshBusy = false, seekDragging = false;
    private int pollFail = 0;   // 轮询偶发失败不立刻标红，连续两次才判定掉线

    // 歌词
    private String lyricFor = "";
    private List<Lrc> lyricLines = new ArrayList<Lrc>();
    private boolean lyricLoaded = false;   // 是否已尝试加载过，用于区分"获取中"和"确实没有"
    private int lyricSize = 18;
    private int lyricOffsetMs = 0;
    private Dialog preview;
    private TextView previewTitle, previewArtist, previewTime, previewLyrics;
    private ImageView previewBg, previewCover;
    private LinearLayout previewSettings;
    private ScrollView previewScroll;
    private SeekBar previewSeek;
    private Button previewPlay, previewLoop, previewSpeed;
    private boolean previewSettingsShown = false, previewDragging = false;
    private int previewFrom = 0, previewIndex = 0;
    /** 倍速循环：当前倍速百分比（100=原速）、循环模式（0列表/1单曲/2顺序）。 */
    private int speedPct = 100, loopMode = 0;

    // 封面与折叠
    private String coverFor = "";
    private Bitmap coverBitmap = null;
    private boolean foldInternal = false, foldUsb = false;
    private final android.view.animation.AlphaAnimation fade =
            new android.view.animation.AlphaAnimation(0.2f, 1.0f);

    // 自动补全
    private String autoFixFor = "";
    private boolean autoFixBusy = false;
    private final java.util.Set<String> autoFixTried = new java.util.HashSet<String>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 原则：进入 App 绝不自动弹输入法。AutoCompleteTextView 在部分 ROM 上
        // 会因可聚焦而自动弹键盘，这里用窗口标志强制初始隐藏，只有用户点输入框才弹。
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        fade.setDuration(600);
        loadHistory();
        loadLyricPrefs();
        buildUi();
        if (!history.isEmpty()) etHost.setText(history.get(0));
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (preview != null) { try { preview.dismiss(); } catch (Exception e) {} preview = null; }
        super.onDestroy();
    }

    private int c(int dark, int light) { return lightTheme ? light : dark; }

    private void setupColors() {
        colBg = c(0xFF0E1116, 0xFFF7F9FB);
        colCard = c(0xFF1A1F27, 0xFFFFFFFF);
        colCardBorder = c(0xFF2A313C, 0xFFDDE4EB);
        colText = c(0xFFF2F4F8, 0xFF1F2A44);
        colDim = c(0xFF8A94A6, 0xFF6B7A8C);
        colAccent = 0xFFF0B429;
        colGreen = c(0xFF00BFA5, 0xFF00987F);
        colGood = c(0xFF69F0AE, 0xFF2E7D32);
        colBad = c(0xFFFF8A80, 0xFFC62828);
        colHint = c(0xFF8A94A6, 0xFF7A8899);
        colGroup = c(0xFF141922, 0xFFEFF3F7);
        colPrimaryText = 0xFF171A21;
    }

    private void buildUi() {
        setupColors();
        try {
            selfVer = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignore) {}
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colBg);
        root.setPadding(dp(16), dp(2), dp(16), 0);

        // 顶部紧凑状态行，替代原来的系统 ActionBar 和大标题
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        statusRow.setMinimumHeight(dp(30));
        tvBottom = new TextView(this);
        tvBottom.setText("v" + selfVer);
        tvBottom.setTextSize(12);
        tvBottom.setTextColor(colDim);
        tvBottom.setSingleLine(true);
        statusRow.addView(tvBottom, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button themeBtn = button(lightTheme ? "深色" : "浅色");
        themeBtn.setTextSize(12);
        themeBtn.setMinWidth(dp(60));
        themeBtn.setMinHeight(dp(30));
        themeBtn.setPadding(dp(10), 0, dp(10), 0);
        themeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_LIGHT, !lightTheme).commit();
                recreate();
            }
        });
        statusRow.addView(themeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(statusRow);

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        pageRemote = buildRemotePage();
        content.addView(pageRemote, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pageLibrary = buildLibraryPage();
        content.addView(pageLibrary, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pageLibrary.setVisibility(View.GONE);

        root.addView(buildTaskBar());

        setContentView(root);
        showPage(0);
        renderConn();
        updateStatus();
        startPolling();
    }

    private View buildRemotePage() {
        // 固定一屏：不再整体滚动，大卡片吃掉剩余高度
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(0, dp(4), 0, 0);

        etHost = new AutoCompleteTextView(this);
        etHost.setHint("盒子IP，只填IP不带端口 (如 192.168.43.1)");
        etHost.setHintTextColor(colDim);
        etHost.setTextColor(colText);
        etHost.setTextSize(16);
        etHost.setSingleLine(true);
        etHost.setBackground(rounded(colCard, 12, colCardBorder));
        etHost.setPadding(dp(14), dp(9), dp(14), dp(9));
        etHost.setInputType(InputType.TYPE_CLASS_TEXT);
        etHost.setThreshold(1);
        hostAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_dropdown_item_1line, history);
        etHost.setAdapter(hostAdapter);
        p.addView(etHost);

        LinearLayout rowConn = new LinearLayout(this);
        btnConnectMain = button("连接");
        btnConnectMain.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { connect(); }
        });
        btnRefreshMain = button("刷新曲库");
        btnRefreshMain.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refresh(); }
        });
        btnUploadMain = button("上传音乐");
        btnUploadMain.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { chooseUploadTarget(); }
        });
        btnUploadMain.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { showFsDiag(); return true; }
        });
        btnConnectMain.setBackground(rounded(colAccent, 12, colAccent));
        btnConnectMain.setTextColor(colPrimaryText);
        btnConnectMain.setTypeface(null, android.graphics.Typeface.BOLD);
        btnConnectMain.setMinHeight(dp(44));
        btnRefreshMain.setMinHeight(dp(44));
        btnUploadMain.setMinHeight(dp(44));
        rowConn.setPadding(0, dp(8), 0, 0);
        LinearLayout.LayoutParams connLp = new LinearLayout.LayoutParams(
                0, dp(44), 1f);
        connLp.leftMargin = dp(4); connLp.rightMargin = dp(4);
        rowConn.addView(btnConnectMain, connLp);
        LinearLayout.LayoutParams connLp2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        connLp2.leftMargin = dp(4); connLp2.rightMargin = dp(4);
        rowConn.addView(btnRefreshMain, connLp2);
        LinearLayout.LayoutParams connLp3 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        connLp3.leftMargin = dp(4); connLp3.rightMargin = dp(4);
        rowConn.addView(btnUploadMain, connLp3);
        p.addView(rowConn);

        // 连接状态放在按钮下方，顶部只留版本
        tvStatus = new TextView(this);
        tvStatus.setTextSize(12);
        tvStatus.setTextColor(colDim);
        tvStatus.setPadding(dp(2), dp(6), dp(2), dp(2));
        p.addView(tvStatus);

        uploadBox = new LinearLayout(this);
        uploadBox.setOrientation(LinearLayout.VERTICAL);
        uploadBox.setPadding(0, dp(6), 0, dp(2));
        uploadBox.setVisibility(View.GONE);
        tvUpload = new TextView(this);
        tvUpload.setTextSize(13);
        tvUpload.setTextColor(colGood);
        tvUpload.setSingleLine(false);
        uploadBox.addView(tvUpload);
        pbUpload = new android.widget.ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        pbUpload.setMax(1000);
        uploadBox.addView(pbUpload, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10)));
        p.addView(uploadBox);

        nowCard = new LinearLayout(this);
        nowCard.setOrientation(LinearLayout.VERTICAL);
        nowCard.setBackground(rounded(colCard, 16, colCardBorder));
        nowCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        nowCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openPreview(); }
        });
        tvPlayState = new TextView(this);
        tvPlayState.setText("● 待机");
        tvPlayState.setTextSize(12);
        tvPlayState.setTextColor(colAccent);
        nowCard.addView(tvPlayState);
        tvNowPlaying = new TextView(this);
        tvNowPlaying.setText("未播放歌曲");
        tvNowPlaying.setTextSize(22);
        tvNowPlaying.setTextColor(colText);
        nowCard.addView(tvNowPlaying);
        tvNowSource = new TextView(this);
        tvNowSource.setText("点曲库里的歌播放 · 点卡片看歌词");
        tvNowSource.setTextSize(11);
        tvNowSource.setTextColor(colDim);
        nowCard.addView(tvNowSource);
        tvTime = new TextView(this);
        tvTime.setText("0:00 / 0:00");
        tvTime.setTextSize(11);
        tvTime.setTextColor(colAccent);
        nowCard.addView(tvTime);
        tvLyrics = new TextView(this);
        tvLyrics.setTextSize(14);
        tvLyrics.setTextColor(colText);
        tvLyrics.setPadding(0, dp(6), 0, 0);
        ScrollView lyricScroll = new ScrollView(this);
        lyricScroll.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        lyricScroll.addView(tvLyrics);
        nowCard.addView(lyricScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        // 卡片吃掉剩余高度：屏幕高就大，屏幕矮就自动缩，永远不用上下滑
        nowCard.setMinimumHeight(dp(170));
        p.addView(nowCard, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        seek = new SeekBar(this);
        styleSeek(seek, colAccent);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar s) { seekDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                seekDragging = false;
                if (api == null) { toast("请先连接盒子"); return; }
                pool(new ActionTask("seek", null, s.getProgress()));
            }
        });
        // 进度条加「进度」标签，和下面的「音量」对齐
        LinearLayout rowProg = new LinearLayout(this);
        rowProg.setOrientation(LinearLayout.HORIZONTAL);
        rowProg.setGravity(android.view.Gravity.CENTER_VERTICAL);
        rowProg.setPadding(0, dp(8), 0, 0);
        TextView progLabel = new TextView(this);
        progLabel.setText("进度");
        progLabel.setTextSize(12);
        progLabel.setTextColor(colDim);
        progLabel.setMinWidth(dp(40));
        rowProg.addView(progLabel);
        rowProg.addView(seek, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        p.addView(rowProg);

        // 音量单独一组，和进度条拉开距离
        LinearLayout rowVol = new LinearLayout(this);
        rowVol.setPadding(0, dp(6), 0, dp(6));
        TextView volLabel = new TextView(this);
        volLabel.setText("音量");
        volLabel.setTextSize(12);
        volLabel.setTextColor(colDim);
        volLabel.setMinWidth(dp(40));
        rowVol.addView(volLabel);
        volume = new SeekBar(this);
        volume.setMax(100);
        styleSeek(volume, colGreen);
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar s) { volumeDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                volumeDragging = false;
                if (api == null) { toast("请先连接盒子"); return; }
                pool(new ActionTask("volume", null, s.getProgress()));
            }
        });
        rowVol.addView(volume, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        p.addView(rowVol);

        // 播放控制固定在遥控页最下边
        LinearLayout rowCtl = new LinearLayout(this);
        rowCtl.setPadding(0, dp(2), 0, dp(8));
        Button prev = button("上一首");
        Button playPause = button("播放/暂停");
        Button next = button("下一首");
        prev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act("prev"); }
        });
        playPause.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePlayPause(); }
        });
        next.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act("next"); }
        });
        prev.setMinHeight(dp(44));
        playPause.setMinHeight(dp(44));
        next.setMinHeight(dp(44));
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        c1.leftMargin = dp(4); c1.rightMargin = dp(4);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        c2.leftMargin = dp(4); c2.rightMargin = dp(4);
        LinearLayout.LayoutParams c3 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        c3.leftMargin = dp(4); c3.rightMargin = dp(4);
        rowCtl.addView(prev, c1); rowCtl.addView(playPause, c2); rowCtl.addView(next, c3);
        p.addView(rowCtl, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return p;
    }

    private View buildLibraryPage() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(0, dp(6), 0, 0);

        etSearch = new EditText(this);
        etSearch.setHint("搜索歌名 / 歌手");
        etSearch.setHintTextColor(colDim);
        etSearch.setTextColor(colText);
        etSearch.setTextSize(15);
        etSearch.setSingleLine(true);
        etSearch.setBackground(rounded(colCard, 10, colCardBorder));
        etSearch.setPadding(dp(14), dp(12), dp(14), dp(12));
        etSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int d) { renderList(); }
            @Override public void afterTextChanged(android.text.Editable e) {}
        });
        p.addView(etSearch, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        songList = new LinearLayout(this);
        songList.setOrientation(LinearLayout.VERTICAL);
        songList.setPadding(0, dp(8), 0, 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(songList);
        p.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return p;
    }

    private View buildTaskBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(colCard);
        bar.setPadding(dp(12), dp(4), dp(12), dp(4));

        // 底部只留两个导航入口；播放控制/进度都在遥控页，歌词页点大卡片进入
        LinearLayout tabs = new LinearLayout(this);
        tabRemote = flatButton("遥控");
        tabLibrary = flatButton("曲库");
        tabRemote.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPage(0); }
        });
        tabLibrary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPage(1); }
        });
        tabRemote.setMinHeight(dp(44));
        tabLibrary.setMinHeight(dp(44));
        tabs.addView(tabRemote, new LinearLayout.LayoutParams(0, dp(44), 1f));
        tabs.addView(tabLibrary, new LinearLayout.LayoutParams(0, dp(44), 1f));
        bar.addView(tabs, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    private void showPage(int page) {
        if (pageRemote == null) return;
        if (page < 2) lastPage = page;
        currentPage = page;
        pageRemote.setVisibility(page == 0 ? View.VISIBLE : View.GONE);
        pageLibrary.setVisibility(page == 1 ? View.VISIBLE : View.GONE);
        Button[] tabs = {tabRemote, tabLibrary};
        for (int i = 0; i < tabs.length; i++) {
            boolean on = (i == page);
            tabs[i].setTextColor(on ? colAccent : colDim);
            tabs[i].setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(colText);
        b.setMinHeight(dp(48));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setBackground(rounded(colCard, 12, colCardBorder));
        return b;
    }

    private android.graphics.drawable.GradientDrawable rounded(int fill, int radiusDp, int stroke) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), stroke);
        return g;
    }

    /** 浅色页面上的无边框按钮：文字仍保持 48dp 可点区域。 */
    private Button flatButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(colDim);
        b.setTextSize(15);
        b.setMinWidth(dp(48)); b.setMinHeight(dp(48));
        b.setBackgroundDrawable(null);
        return b;
    }

    private android.graphics.drawable.GradientDrawable circle(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    /** 细进度条：浅灰轨道 + 绿色进度，不用系统默认的大灰条。 */
    private void styleSeek(SeekBar sb, int accent) {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(colGroup); bg.setCornerRadius(dp(3));
        android.graphics.drawable.GradientDrawable pg = new android.graphics.drawable.GradientDrawable();
        pg.setColor(accent); pg.setCornerRadius(dp(3));
        android.graphics.drawable.ClipDrawable clip = new android.graphics.drawable.ClipDrawable(
                pg, android.view.Gravity.LEFT, android.graphics.drawable.ClipDrawable.HORIZONTAL);
        android.graphics.drawable.LayerDrawable ld =
                new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{bg, clip});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        sb.setProgressDrawable(ld);
        android.graphics.drawable.GradientDrawable thumb = new android.graphics.drawable.GradientDrawable();
        thumb.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        thumb.setColor(accent); thumb.setSize(dp(14), dp(14));
        sb.setThumb(thumb);
        sb.setSplitTrack(false);
    }

    /** 网易云封面常返回 PNG，不能只认 JPEG 头，否则抓到的封面会被整个丢掉。 */
    private static boolean isImage(byte[] b) {
        if (b == null || b.length < 16) return false;
        boolean jpeg = (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
        boolean png = b[0] == (byte) 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
        boolean webp = b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F';
        return jpeg || png || webp;
    }

    private int previewCoverW = 0;

    private void setPreviewBitmap(Bitmap b) {
        if (previewCover == null) return;
        Bitmap use = (b != null && !b.isRecycled()) ? b : placeholderCover();
        // 按封面真实宽高比设高度，避免纵向/横向封面被方形容器裁掉
        int w = previewCoverW > 0 ? previewCoverW
                : (previewCover.getWidth() > 0 ? previewCover.getWidth() : 0);
        if (w > 0 && use.getWidth() > 0) {
            int h = (int) (w * (float) use.getHeight() / use.getWidth());
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.45f);
            h = Math.max(dp(120), Math.min(h, maxH));
            android.view.ViewGroup.LayoutParams lp = previewCover.getLayoutParams();
            if (lp != null && lp.height != h) {
                lp.height = h;
                previewCover.setLayoutParams(lp);
            }
        }
        previewCover.setImageDrawable(new RoundedDrawable(use));
    }

    /** 没抓到封面时也给海报位一个体面的占位图，而不是空白。 */
    private Bitmap placeholderCover() {
        Bitmap bm = Bitmap.createBitmap(480, 480, Bitmap.Config.RGB_565);
        android.graphics.Canvas c = new android.graphics.Canvas(bm);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFEAF0F5); c.drawRect(0, 0, 480, 480, p);
        p.setColor(0xFFB6C4D2); p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setTextSize(230); c.drawText("♪", 240, 330, p);
        return bm;
    }

    /** 圆角封面：用 BitmapShader 画圆角矩形，Android 4.4 也能用。 */
    private static final class RoundedDrawable extends android.graphics.drawable.Drawable {
        private final Bitmap bmp;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        RoundedDrawable(Bitmap b) {
            bmp = b;
            paint.setShader(new android.graphics.BitmapShader(b,
                    android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP));
        }
        @Override public void draw(android.graphics.Canvas c) {
            android.graphics.RectF r = new android.graphics.RectF(getBounds());
            // BitmapShader 默认按 bounds 拉伸：非方形封面被裁掉。
            // 这里按 FIT_CENTER 算缩放矩阵，整张图完整落在 bounds 内。
            float s = Math.min(r.width() / bmp.getWidth(), r.height() / bmp.getHeight());
            float dw = bmp.getWidth() * s, dh = bmp.getHeight() * s;
            float dx = r.left + (r.width() - dw) / 2f;
            float dy = r.top + (r.height() - dh) / 2f;
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(s, s);
            m.postTranslate(dx, dy);
            paint.getShader().setLocalMatrix(m);
            android.graphics.RectF d = new android.graphics.RectF(dx, dy, dx + dw, dy + dh);
            float radius = Math.min(d.width(), d.height()) * 0.055f;
            c.drawRoundRect(d, radius, radius, paint);
        }
        @Override public void setAlpha(int a) { paint.setAlpha(a); invalidateSelf(); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {
            paint.setColorFilter(cf); invalidateSelf();
        }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private LinearLayout.LayoutParams wp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        p.leftMargin = dp(4);
        p.rightMargin = dp(4);
        return p;
    }

    // ============ 连接 ============
    private void connect() {
        String ip = ApiClient.normalizeHost(etHost.getText().toString());
        if (ip.length() == 0) { toast("请输入盒子IP"); return; }
        saveHistory(ip);
        hideKeyboard();
        host = ip;
        api = new ApiClient(ip);
        connected = false;
        lastErr = "正在连接 " + ip + " …";
        renderConn();
        pool(new PingTask(ip));
    }

    private void refresh() {
        if (refreshBusy) { toast("正在刷新曲库…"); return; }
        if (api == null) {
            String ip = ApiClient.normalizeHost(etHost.getText().toString());
            if (ip.length() == 0) { toast("请先连接"); return; }
            host = ip;
            api = new ApiClient(ip);
        }
        refreshBusy = true;
        toast("正在刷新曲库…");
        pool(new RefreshTask());
    }

    private void markOk() {
        connected = true;
        lastErr = "";
        lastOk = System.currentTimeMillis();
    }

    private void markFail(String err) {
        connected = false;
        lastErr = (err == null || err.length() == 0) ? "未知错误" : err;
    }

    private void renderConn() {
        if (tvStatus == null) return;
        if (connected) {
            tvStatus.setText("● 已连接 " + host + " · 曲库 " + (status == null ? 0 : status.count) + " 首");
            tvStatus.setTextColor(colGood);
        } else {
            tvStatus.setText("● 未连接 · " + (host.length() == 0 ? "填 IP 后点连接" : host));
            tvStatus.setTextColor(colBad);
        }
        if (btnRefreshMain != null) btnRefreshMain.setEnabled(connected);
        if (btnUploadMain != null) btnUploadMain.setEnabled(connected);
    }

    // ============ 播放控制 ============
    private void togglePlayPause() {
        if (api == null) { toast("请先连接盒子"); return; }
        if (status != null && status.playing) pool(new ActionTask("pause", null, 0));
        else if (status != null && status.paused) pool(new ActionTask("resume", null, 0));
        else pool(new ActionTask("play", null, 0));
    }

    private void act(String a) {
        if (api == null) { toast("请先连接盒子"); return; }
        pool(new ActionTask(a, null, 0));
    }

    private void playSong(ApiClient.Track t) {
        if (api == null) { toast("请先连接盒子"); return; }
        toast("已点歌：" + t.name);
        pool(new ActionTask("play", t.path, 0));
        // 点歌即有网时自动抓歌词/封面；已有歌词则内部直接跳过，不联网。
        adaptLyric(t, false);
    }

    // ============ 上传 ============
    private String uploadTarget = "internal";

    private void chooseUploadTarget() {
        if (api == null) { toast("请先连接盒子"); return; }
        new AlertDialog.Builder(this)
                .setTitle("上传到哪里？")
                .setItems(new CharSequence[]{"内部存储 (/sdcard/Music)", "U盘 (自动探测挂载点)"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                uploadTarget = (which == 1) ? "usb" : "internal";
                                pickFile();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("audio/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try { startActivityForResult(Intent.createChooser(i, "选择音乐"), REQ_PICK); }
        catch (Exception e) { toast("无文件管理器"); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String name = displayName(uri);
            if (api == null) { toast("请先连接盒子"); return; }
            pool(new UploadTask(uri, name, uploadTarget));
        }
    }

    private String displayName(Uri uri) {
        String name = null;
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        if (c != null) {
            try {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0 && c.moveToFirst()) name = c.getString(i);
            } finally { c.close(); }
        }
        if (name == null) name = "music_" + System.currentTimeMillis() + ".mp3";
        return name;
    }

    // ============ 曲库 ============
    private void renderList() {
        if (songList == null) return;
        songList.removeAllViews();
        String kw = etSearch == null ? "" : etSearch.getText().toString().trim().toLowerCase(Locale.US);
        List<ApiClient.Track> show = new ArrayList<ApiClient.Track>();
        for (ApiClient.Track t : tracks) {
            if (kw.length() == 0 || t.name.toLowerCase(Locale.US).contains(kw)
                    || (t.path != null && t.path.toLowerCase(Locale.US).contains(kw))) show.add(t);
        }
        int internalCount = 0, usbCount = 0;
        for (ApiClient.Track t : show) {
            if ("usb".equals(t.source)) usbCount++; else internalCount++;
        }
        addGroupHeader("内部存储 · " + internalCount + " 首", colAccent, true);
        if (!foldInternal) {
            boolean anyInternal = false;
            for (ApiClient.Track t : show) {
                if ("usb".equals(t.source)) continue;
                anyInternal = true;
                songList.addView(makeSongRow(t));
            }
            if (!anyInternal) addHint("（暂无，点「遥控」页的上传音乐添加）");
        }

        addGroupHeader("U 盘 · " + usbCount + " 首", colGreen, false);
        if (!foldUsb) {
            boolean anyUsb = false;
            for (ApiClient.Track t : show) {
                if (!"usb".equals(t.source)) continue;
                anyUsb = true;
                songList.addView(makeSongRow(t));
            }
            if (!anyUsb) addHint("（暂无，把音乐放进U盘或选“上传到U盘”）");
        }
        if (show.isEmpty()) addHint("没有匹配的歌曲，换个关键词试试");
    }

    /** 分组标题可点击折叠，状态写 SharedPreferences 记住。 */
    private void addGroupHeader(final String text, int color, final boolean internal) {
        final boolean folded = internal ? foldInternal : foldUsb;
        TextView h = new TextView(this);
        h.setText((folded ? "▸ " : "▾ ") + text);
        h.setTextSize(13);
        h.setTextColor(color);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        h.setBackgroundColor(colGroup);
        h.setMinHeight(dp(56));
        h.setGravity(android.view.Gravity.CENTER_VERTICAL);
        h.setPadding(dp(12), dp(12), dp(12), dp(12));
        h.setContentDescription(text + "，点击折叠或展开");
        h.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (internal) foldInternal = !foldInternal; else foldUsb = !foldUsb;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(internal ? "foldInternal" : "foldUsb",
                                internal ? foldInternal : foldUsb).commit();
                renderList();
            }
        });
        songList.addView(h);
    }

    private void addHint(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(colHint);
        tv.setPadding(dp(12), dp(8), dp(4), dp(8));
        songList.addView(tv);
    }

    private View makeSongRow(final ApiClient.Track t) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        TextView name = new TextView(this);
        name.setText(t.name);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setTextSize(15);
        name.setTextColor(colText);
        TextView sub = new TextView(this);
        sub.setText(("usb".equals(t.source) ? "U盘" : "内部存储")
                + (t.size > 0 ? " · " + kb(t.size) : ""));
        sub.setTextSize(11);
        sub.setTextColor(colDim);
        row.addView(name);
        row.addView(sub);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { playSong(t); }
        });
        row.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { askSongAction(t); return true; }
        });
        return row;
    }

    private void askSongAction(final ApiClient.Track t) {
        new AlertDialog.Builder(this)
                .setTitle(t.name)
                .setItems(new CharSequence[]{"重命名", "重新适配歌词", "复制到U盘", "删除这首歌"}, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) askRename(t);
                        else if (which == 1) adaptLyric(t, true);
                        else if (which == 2) {
                            if (api == null) { toast("请先连接盒子"); return; }
                            pool(new CopyToUsbTask(t));
                        }
                        else new AlertDialog.Builder(MainActivity.this)
                                .setTitle("确认删除")
                                .setMessage("从" + ("usb".equals(t.source) ? "U盘" : "内部存储")
                                        + "删除《" + t.name + "》？不可恢复。")
                                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface dd, int w) {
                                        if (api == null) { toast("请先连接盒子"); return; }
                                        pool(new DeleteTask(t));
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private class CopyToUsbTask extends AsyncTask<Void, Void, String> {
        private final ApiClient.Track t;
        CopyToUsbTask(ApiClient.Track t) { this.t = t; }
        @Override protected String doInBackground(Void... v) {
            try {
                String r = api.copyToUsb(t.path);
                if (ApiClient.respOk(r)) return null;
                Object root = MiniJson.parse(r);
                String msg = MiniJson.str(MiniJson.path(root, "msg"));
                return msg.length() > 0 ? msg : "复制失败";
            } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            toast(err == null ? "已复制到U盘：" + shortName(t.name) : ("复制失败：" + err));
            if (err == null) refresh();
        }
    }

    private void askRename(final ApiClient.Track t) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setText(t.name);
        et.setSelection(t.name.length());
        new AlertDialog.Builder(this)
                .setTitle("重命名歌曲")
                .setMessage("输入新名称（扩展名可省略）")
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        String nn = et.getText().toString().trim();
                        if (nn.length() == 0) { toast("名称不能为空"); return; }
                        if (api == null) { toast("请先连接盒子"); return; }
                        pool(new RenameTask(t.path, nn));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ============ 状态 ============
    private String currentName() {
        if (status == null || status.path == null || status.path.length() == 0) return "";
        for (ApiClient.Track t : tracks) if (t.path.equals(status.path)) return t.name;
        return new File(status.path).getName();
    }

    private void updateStatus() {
        renderConn();
        int pos = 0, dur = 0;
        String state = "● 盒子待机";
        String info = "点曲库歌名让盒子播放";
        if (status != null) {
            pos = status.position;
            dur = status.duration;
            ApiClient.Track cur = null;
            for (ApiClient.Track t : tracks) if (t.path.equals(status.path)) { cur = t; break; }
            if (status.playing) state = "▶ 盒子播放中";
            else if (status.paused) state = "❚❚ 盒子已暂停";
            info = cur != null
                    ? ("盒子 · " + ("usb".equals(cur.source) ? "U盘" : "内部存储")
                    + " · 第 " + (indexOfTrack(cur) + 1) + "/" + status.count + " 首 · 音量 " + status.volume + "%")
                    : "点曲库歌名让盒子播放";
        }
        tvPlayState.setText(state);
        tvPlayState.setTextColor(status != null && status.playing ? colGood
                : (status != null && status.paused ? colAccent : colDim));
        String name = currentName();
        tvNowPlaying.setText(name.length() > 0 ? name : "未播放歌曲");
        tvNowSource.setText(info);
        tvTime.setText(fmtMs(pos) + " / " + fmtMs(dur));
        int maxSec = Math.max(1, dur / 1000);
        if (!seekDragging) {
            seek.setMax(maxSec);
            seek.setProgress(Math.min(maxSec, pos / 1000));
        }
        if (volume != null && status != null && !volumeDragging) volume.setProgress(status.volume);

        syncLyric();
        renderLyrics(pos);
        syncCover();
        autoFixMissing();
        renderConn();
    }

    private boolean volumeDragging = false;

    private int indexOfTrack(ApiClient.Track t) {
        if (t == null) return -1;
        for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).path.equals(t.path)) return i;
        return -1;
    }

    private static String fmtMs(int ms) {
        int sec = Math.max(0, ms / 1000);
        return (sec / 60) + ":" + String.format("%02d", sec % 60);
    }

    private static String shortName(String s) {
        if (s == null) return "";
        return s.length() > 12 ? s.substring(0, 12) + "…" : s;
    }

    // ============ 歌词预览 ============
    private void loadLyricPrefs() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        lyricSize = sp.getInt(KEY_LYRIC_SIZE, 18);
        lyricOffsetMs = sp.getInt(KEY_LYRIC_OFFSET, 0);
        foldInternal = sp.getBoolean("foldInternal", false);
        foldUsb = sp.getBoolean("foldUsb", false);
        lightTheme = sp.getBoolean(KEY_LIGHT, true);
    }

    private void saveLyricPrefs() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_LYRIC_SIZE, lyricSize)
                .putInt(KEY_LYRIC_OFFSET, lyricOffsetMs)
                .commit();
    }

    private void openPreview() {
        if (preview != null) { try { preview.dismiss(); } catch (Exception e) {} preview = null; }
        previewSettingsShown = false;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(colBg);

        // 留白风格：不放暗色大图背景，封面本身就是主角
        previewBg = new ImageView(this);
        previewBg.setBackgroundColor(colBg);
        root.addView(previewBg, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView eyebrow = new TextView(this);
        eyebrow.setText("N O W   P L A Y I N G");
        eyebrow.setTextSize(12);
        eyebrow.setTextColor(colDim);
        eyebrow.setGravity(android.view.Gravity.CENTER);
        FrameLayout.LayoutParams ep = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        ep.topMargin = dp(28);
        root.addView(eyebrow, ep);

        Button close = flatButton("×");
        close.setTextSize(26);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(56), dp(56));
        cp.gravity = android.view.Gravity.TOP | android.view.Gravity.RIGHT;
        cp.topMargin = dp(12); cp.rightMargin = dp(8);
        root.addView(close, cp);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (preview != null) preview.dismiss(); }
        });

        // 固定竖向布局：封面/歌名/歌词在上方可滚动区吃满剩余高度，控制条永远固定在底部。
        LinearLayout previewPage = new LinearLayout(this);
        previewPage.setOrientation(LinearLayout.VERTICAL);
        previewPage.setPadding(dp(20), dp(4), dp(20), dp(10));
        FrameLayout.LayoutParams pageLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        pageLp.topMargin = dp(46);
        root.addView(previewPage, pageLp);

        // 封面/歌名固定在上方，只有歌词区滚动（之前整页滚动会把封面滚没）
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        previewPage.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        previewCover = new ImageView(this);
        previewCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        setPreviewBitmap(coverBitmap);
        int cw = (int) Math.min(getResources().getDisplayMetrics().widthPixels * 0.42,
                getResources().getDisplayMetrics().heightPixels * 0.18);
        previewCoverW = cw;
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cw, cw);
        clp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        clp.bottomMargin = dp(10);
        head.addView(previewCover, clp);

        previewTitle = new TextView(this);
        previewTitle.setTextSize(20);
        previewTitle.setTextColor(colText);
        previewTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        previewTitle.setGravity(android.view.Gravity.CENTER);
        previewTitle.setSingleLine(true);
        previewTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(previewTitle);

        previewArtist = new TextView(this);
        previewArtist.setTextSize(14);
        previewArtist.setTextColor(colDim);
        previewArtist.setGravity(android.view.Gravity.CENTER);
        previewArtist.setPadding(0, dp(4), 0, dp(6));
        head.addView(previewArtist);

        ScrollView lyricScroll = new ScrollView(this);
        lyricScroll.setFillViewport(true);
        previewScroll = lyricScroll;
        previewPage.addView(lyricScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        previewLyrics = new TextView(this);
        previewLyrics.setTextSize(lyricSize);
        previewLyrics.setTextColor(colText);
        previewLyrics.setGravity(android.view.Gravity.CENTER);
        previewLyrics.setLineSpacing(dp(14), 1f);
        previewLyrics.setPadding(dp(10), dp(40), dp(10), dp(40));
        lyricScroll.addView(previewLyrics, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        previewLyrics.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                previewSettingsShown = !previewSettingsShown;
                if (previewSettings != null)
                    previewSettings.setVisibility(previewSettingsShown ? View.VISIBLE : View.GONE);
                return true;
            }
        });
        previewLyrics.setClickable(true);
        previewLyrics.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {}
        });

        // 底部固定区：时间/进度/播放控制/设置
        // 进度/时长分列两端：左=播放进度，右=歌曲总时长
        LinearLayout rowTime = new LinearLayout(this);
        rowTime.setOrientation(LinearLayout.HORIZONTAL);
        rowTime.setPadding(0, dp(6), 0, dp(2));
        previewTime = new TextView(this);
        previewTime.setTextSize(12);
        previewTime.setTextColor(colDim);
        previewTime.setGravity(android.view.Gravity.START);
        TextView tvDuration = new TextView(this);
        tvDuration.setTextSize(12);
        tvDuration.setTextColor(colDim);
        tvDuration.setGravity(android.view.Gravity.END);
        previewTime.setText("0:00");
        tvDuration.setText("0:00");
        previewTime.setTag(tvDuration);
        rowTime.addView(previewTime, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rowTime.addView(tvDuration, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        previewPage.addView(rowTime);

        previewSeek = new SeekBar(this);
        previewSeek.setMax(1000);
        styleSeek(previewSeek, colGreen);
        previewSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar s) { previewDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                previewDragging = false;
                if (api == null) return;
                int dur = status == null ? 0 : status.duration;
                pool(new ActionTask("seek", null, (int) (dur * (s.getProgress() / 1000.0))));
            }
        });
        previewPage.addView(previewSeek, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout rowC = new LinearLayout(this);
        rowC.setOrientation(LinearLayout.HORIZONTAL);
        rowC.setGravity(android.view.Gravity.CENTER);
        rowC.setPadding(0, dp(4), 0, dp(2));
        previewLoop = flatButton("列表↻"); previewLoop.setTextSize(13); previewLoop.setTextColor(colGreen);
        previewPlay = new Button(this);
        previewPlay.setText("▶");
        previewPlay.setTextSize(20);
        previewPlay.setTextColor(0xFFFFFFFF);
        previewPlay.setMinWidth(dp(56)); previewPlay.setMinHeight(dp(56));
        previewPlay.setBackground(circle(colGreen));
        previewSpeed = flatButton("1.0×"); previewSpeed.setTextSize(13); previewSpeed.setTextColor(colAccent);
        previewLoop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (api == null) { toast("请先连接盒子"); return; }
                pool(new ActionTask("loop", null, 0));
            }
        });
        previewPlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePlayPause(); }
        });
        previewSpeed.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (api == null) { toast("请先连接盒子"); return; }
                // 盒子是 Android 4.4(API19) 时 MediaPlayer 没有变速 API，静默点没反应
                if (status != null && !status.speedok) {
                    toast("盒子系统 Android " + (status.sdk <= 19 ? "4.4" : "旧版")
                            + " 不支持倍速（需 Android 6.0+）");
                    return;
                }
                int[] steps = {50, 75, 100, 125, 150, 200};
                int at = 0;
                for (int i = 0; i < steps.length; i++) if (steps[i] == speedPct) { at = i; break; }
                int nextPct = steps[(at + 1) % steps.length];
                pool(new ActionTask("speed", null, nextPct));
            }
        });
        LinearLayout.LayoutParams ctrl = new LinearLayout.LayoutParams(dp(64), dp(56));
        ctrl.leftMargin = dp(8); ctrl.rightMargin = dp(8);
        LinearLayout.LayoutParams side = new LinearLayout.LayoutParams(dp(64), dp(56));
        rowC.addView(previewLoop, side);
        rowC.addView(previewPlay, ctrl);
        rowC.addView(previewSpeed, side);
        previewPage.addView(rowC, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        previewSettings = new LinearLayout(this);
        previewSettings.setOrientation(LinearLayout.VERTICAL);
        previewSettings.setVisibility(View.GONE);
        previewSettings.setBackgroundColor(c(0xFF1F2933, 0xFFE8EDF2));
        previewSettings.setPadding(dp(10), dp(12), dp(10), dp(10));
        LinearLayout r1 = new LinearLayout(this);
        Button smaller = button("字号 -");
        Button bigger = button("字号 +");
        Button earlier = button("提前0.5秒");
        Button later = button("延后0.5秒");
        smaller.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                lyricSize = Math.max(12, lyricSize - 2); saveLyricPrefs(); updateStatus();
            }
        });
        bigger.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                lyricSize = Math.min(36, lyricSize + 2); saveLyricPrefs(); updateStatus();
            }
        });
        earlier.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                lyricOffsetMs = Math.min(10000, lyricOffsetMs + 500); saveLyricPrefs(); updateStatus();
            }
        });
        later.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                lyricOffsetMs = Math.max(-10000, lyricOffsetMs - 500); saveLyricPrefs(); updateStatus();
            }
        });
        r1.addView(smaller, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r1.addView(bigger, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r1.addView(earlier, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r1.addView(later, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        previewSettings.addView(r1);

        LinearLayout r2 = new LinearLayout(this);
        Button reset = button("重置字号/偏移");
        Button closeSettings = button("关闭");
        reset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                lyricSize = 18; lyricOffsetMs = 0; saveLyricPrefs(); updateStatus();
            }
        });
        closeSettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { if (preview != null) preview.dismiss(); }
        });
        r2.addView(reset, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r2.addView(closeSettings, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        previewSettings.addView(r2);
        previewPage.addView(previewSettings);

        // 页面已通过 previewPage 添加到 root，无需再挂 contentScroll。
        root.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (preview != null) preview.dismiss(); }
        });

        preview = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        preview.setContentView(root);
        preview.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                preview = null;
                previewTitle = null; previewArtist = null; previewTime = null;
                previewLyrics = null; previewBg = null; previewCover = null;
                previewSettings = null; previewSeek = null; previewPlay = null;
                previewLoop = null; previewSpeed = null; previewScroll = null;
            }
        });
        preview.show();
        updateStatus();
    }

    private void syncLyric() {
        String p = status == null || status.path == null ? "" : status.path;
        if (!p.equals(lyricFor)) loadLyric(p);
    }

    private void loadLyric(String path) {
        lyricFor = path == null ? "" : path;
        lyricLines = new ArrayList<Lrc>();
        lyricLoaded = false;
        renderLyrics(0);
        if (api == null || lyricFor.length() == 0) return;
        pool(new LyricTask(lyricFor));
    }

    /** 逐句显示：上一句小字、当前句大字高亮、下一句小字。 */
    private int currentLyricOffset(int idx) {
        int off = 0;
        for (int i = 0; i < idx && i < lyricLines.size(); i++)
            off += lyricLines.get(i).text.length() + 1;
        return off;
    }

    private void renderLyrics(int posMs) {
        if (tvLyrics == null) return;
        long p = posMs + lyricOffsetMs;
        if (p < 0) p = 0;
        int idx = 0;
        for (int i = 0; i < lyricLines.size(); i++) {
            if (lyricLines.get(i).at <= p) idx = i; else break;
        }
        previewIndex = idx;

        int from = Math.max(0, idx - 1);
        previewFrom = from;

        SpannableStringBuilder card = new SpannableStringBuilder();
        SpannableStringBuilder pre = new SpannableStringBuilder();
        if (lyricLines.isEmpty()) {
            String hint = lyricLoaded
                    ? "（这首歌暂无歌词，可再点【刷新曲库】自动重试）"
                    : "（正在获取歌词…）";
            card.append(hint);
            pre.append(hint);
        } else {
            // 卡片：上一句 / 当前句 / 下一句
            int[] around = {idx - 1, idx, idx + 1};
            for (int i : around) {
                if (i < 0 || i >= lyricLines.size()) continue;
                int s = card.length();
                String t = lyricLines.get(i).text;
                if (i == idx) {
                    card.append("▶ ").append(t);
                    card.setSpan(new ForegroundColorSpan(colAccent), s, card.length(),
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    card.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            s, card.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    card.append("  ").append(t);
                    card.setSpan(new ForegroundColorSpan(colDim), s, card.length(),
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                card.append('\n');
            }
            // 全屏歌词页：显示全部歌词，当前句高亮；已唱过的浅灰，未唱的中灰
            final int currentLineOffset = currentLyricOffset(idx);
            for (int i = 0; i < lyricLines.size(); i++) {
                int s = pre.length();
                pre.append(lyricLines.get(i).text).append("\n");
                if (i == idx) {
                    pre.setSpan(new android.text.style.AbsoluteSizeSpan(lyricSize + 2, true), s,
                            pre.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    pre.setSpan(new ForegroundColorSpan(colAccent), s, pre.length(),
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    pre.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            s, pre.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    pre.setSpan(new android.text.style.AbsoluteSizeSpan(lyricSize - 1, true), s,
                            pre.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    pre.setSpan(new ForegroundColorSpan(i < idx ? c(0xFFC3CCD6, 0xFFB8C4D0) : colDim),
                            s, pre.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            // 唱到哪滚到哪：当前行放在可视区中间
            if (previewScroll != null) {
                previewScroll.post(new Runnable() {
                    @Override public void run() {
                        if (previewLyrics == null || previewScroll == null) return;
                        android.text.Layout lay = previewLyrics.getLayout();
                        if (lay == null) return;
                        int line = lay.getLineForOffset(currentLineOffset);
                        int y = lay.getLineTop(line) - previewScroll.getHeight() / 2
                                + (lay.getLineBottom(line) - lay.getLineTop(line)) / 2;
                        previewScroll.scrollTo(0, Math.max(0, y));
                    }
                });
            }
        }
        tvLyrics.setTextSize(lyricSize);
        tvLyrics.setText(card);
        if (preview != null && previewLyrics != null) {
            previewLyrics.setText(pre);
            if (previewTitle != null) {
                String nm = currentName();
                previewTitle.setText(nm.length() > 0 ? nm : "未播放歌曲");
            }
            if (previewArtist != null) {
                String nm = currentName();
                String artist = "";
                int dash = nm.indexOf(" - ");
                if (dash > 0) artist = nm.substring(dash + 3).trim();
                if (artist.length() == 0 && status != null) {
                    ApiClient.Track cur = null;
                    for (ApiClient.Track t : tracks) if (t.path.equals(status.path)) { cur = t; break; }
                    artist = cur != null ? ("usb".equals(cur.source) ? "U盘" : "内部存储") : "";
                }
                previewArtist.setText(artist);
            }
            if (previewTime != null && status != null) {
                previewTime.setText(fmtMs(status.position));
                Object tag = previewTime.getTag();
                if (tag instanceof TextView) ((TextView) tag).setText(fmtMs(status.duration));
            }
            if (previewPlay != null && status != null) {
                previewPlay.setText(status.playing && !status.paused ? "Ⅱ" : "▶");
            }
            if (status != null) {
                loopMode = status.loop;
                if (status.speed > 0) speedPct = status.speed;
            }
            if (previewLoop != null) {
                previewLoop.setText(loopMode == 1 ? "单曲①" : (loopMode == 2 ? "顺序→" : "列表↻"));
            }
            if (previewSpeed != null) {
                String s1 = speedPct % 100 == 0 ? (speedPct / 100) + ".0×"
                        : (speedPct % 10 == 0 ? (speedPct / 100) + "." + (speedPct % 100 / 10) + "×"
                        : String.format(java.util.Locale.US, "%.2f×", speedPct / 100.0));
                previewSpeed.setText(s1);
            }
            if (previewSeek != null && status != null && !previewDragging) {
                int dur = Math.max(1, status.duration);
                previewSeek.setProgress((int) (status.position * 1000L / dur));
            }
        }
    }

    // ============ 封面 ============
    private void syncCover() {
        String path = status == null || status.path == null ? "" : status.path;
        if (path.equals(coverFor)) return;
        coverFor = path;
        coverBitmap = null;
        applyCover();
        // 切歌当帧就把海报位清成占位图，不能让上一首的封面留到新封面下载完
        setPreviewBitmap(null);
        if (api != null && path.length() > 0) pool(new CoverTask(path));
    }

    private void applyCover() {
        if (nowCard == null) return;
        if (coverBitmap != null && !coverBitmap.isRecycled()) {
            // 等比裁切铺满卡片（CENTER_CROP 效果）：不再拉伸变形，也不会只露出上半截。
            final Bitmap bmp = coverBitmap;
            android.graphics.drawable.Drawable bg = new android.graphics.drawable.Drawable() {
                private final android.graphics.Paint paint =
                        new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
                @Override public void draw(android.graphics.Canvas canvas) {
                    android.graphics.Rect bounds = getBounds();
                    if (bounds.width() <= 0 || bounds.height() <= 0 || bmp.isRecycled()) return;
                    float scale = Math.max((float) bounds.width() / bmp.getWidth(),
                            (float) bounds.height() / bmp.getHeight());
                    float dw = bmp.getWidth() * scale;
                    float dh = bmp.getHeight() * scale;
                    float left = bounds.left + (bounds.width() - dw) / 2f;
                    float top = bounds.top + (bounds.height() - dh) / 2f;
                    canvas.save();
                    canvas.clipRect(bounds);
                    canvas.drawBitmap(bmp, null,
                            new android.graphics.RectF(left, top, left + dw, top + dh), paint);
                    canvas.restore();
                }
                @Override public void setAlpha(int alpha) {}
                @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
                @Override public int getOpacity() { return android.graphics.PixelFormat.OPAQUE; }
            };
            android.graphics.drawable.ColorDrawable mask =
                    new android.graphics.drawable.ColorDrawable(0xB3000000);
            nowCard.setBackgroundDrawable(new android.graphics.drawable.LayerDrawable(
                    new android.graphics.drawable.Drawable[]{bg, mask}));
        } else {
            nowCard.setBackgroundColor(colCard);
        }
    }

    private class CoverTask extends AsyncTask<Void, Void, Bitmap> {
        private final String path;
        CoverTask(String path) { this.path = path; }
        @Override protected Bitmap doInBackground(Void... v) {
            try {
                if (api == null) return null;
                byte[] b = null;
                // 老盒子偶发 "unexpected end of stream"，重试两次基本就拿到了
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        b = LyricFinder.httpBytes(api.coverUrl(path), null);
                        if (b != null && b.length > 1024) break;
                    } catch (Exception e) {
                        android.util.Log.w("cover", "try" + attempt + " " + e);
                        try { Thread.sleep(250); } catch (InterruptedException ignore) {}
                    }
                }
                if (b == null) return null;
                if (b.length < 1024) { android.util.Log.w("cover", "no cover " + path); return null; }
                if (b[0] != (byte) 0xFF || b[1] != (byte) 0xD8) {   // 非 JPEG，可能是 PNG
                    if (!(b[0] == (byte) 0x89 && b[1] == 'P')) {
                        android.util.Log.w("cover", "not image " + path);
                        return null;
                    }
                }
                // 大封面先降采样，避免 OOM 后静默失败（这就是之前"有时没图"的原因）
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(b, 0, b.length, o);
                int scale = 1;
                while (o.outWidth / scale > 900) scale *= 2;
                o.inJustDecodeBounds = false;
                o.inSampleSize = scale;
                Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length, o);
                android.util.Log.i("cover", "decoded " + (bm == null ? "null" : bm.getWidth() + "x" + bm.getHeight()) + " from " + b.length + "B");
                return bm;
            } catch (Exception e) {
                android.util.Log.w("cover", "err " + e);
                return null;
            } catch (OutOfMemoryError e) {
                android.util.Log.w("cover", "oom");
                return null;
            }
        }
        @Override protected void onPostExecute(Bitmap b) {
            // 切歌后旧任务的结果直接丢掉，避免封面串到新歌上
            if (!path.equals(coverFor)) return;
            coverBitmap = b;
            applyCover();
            if (b != null) nowCard.startAnimation(fade);
            if (preview != null) setPreviewBitmap(b);
        }
    }

    // ============ 自动补全歌词/封面 ============
    /** 点歌时自动抓（有歌词则跳过）；长按「重新适配歌词」时 force=true 强制重抓覆盖。 */
    private void adaptLyric(final ApiClient.Track t, final boolean force) {
        if (api == null || t == null) return;
        if (!force) autoFixTried.add(t.path);
        pool(new AutoFixTask(t, force));
    }

    /** 每首歌只尝试一次；有网才成功，无网静默跳过。 */
    private void autoFixMissing() {
        if (api == null || autoFixBusy || tracks.isEmpty()) return;
        ApiClient.Track t = null;
        for (ApiClient.Track x : tracks) {
            if (autoFixTried.contains(x.path)) continue;
            t = x;
            break;
        }
        if (t == null) return;
        autoFixTried.add(t.path);   // 每首只联网一次，避免反复请求
        autoFixBusy = true;
        pool(new AutoFixTask(t));
    }

    private class AutoFixTask extends AsyncTask<Void, Void, String> {
        private final ApiClient.Track t;
        private final boolean force;
        AutoFixTask(ApiClient.Track t) { this(t, false); }
        AutoFixTask(ApiClient.Track t, boolean force) { this.t = t; this.force = force; }
        @Override protected String doInBackground(Void... v) {
            autoFixFor = t.path;
            StringBuilder done = new StringBuilder();
            try {
                String[] ta = LyricFinder.parseFileName(t.name);
                String title = ta[0], artist = ta[1];
                // 文件名可能写错（往事如风 vs 往事随风），优先用 MP3 内嵌 ID3 歌名搜索
                try {
                    String mj = api.meta(t.path);
                    Object root = MiniJson.parse(mj);
                    String it = MiniJson.str(MiniJson.path(root, "title"));
                    String ia = MiniJson.str(MiniJson.path(root, "artist"));
                    if (it.length() > 0) title = it;
                    if (ia.length() > 0) artist = ia;
                } catch (Exception ignore) {}
                boolean hasCover = false;
                try {
                    byte[] c = LyricFinder.httpBytes(api.coverUrl(t.path), null);
                    hasCover = isImage(c) && c.length > 1024;
                } catch (Exception ignore) {}

                // 已有歌词时先看质量：句数太少（只有几句残句）或全是元信息，视为没有，重新抓。
                // force=true（长按「重新适配歌词」）时无视已有歌词，强制重抓覆盖。
                String lyric = "";
                try { lyric = api.lyric(t.path); } catch (Exception ignore) {}
                List<Lrc> local = LyricParser.parse(lyric);
                boolean needLyric = force || local.size() < 4;

                if (needLyric || !hasCover) {
                    LyricFinder.Result r = LyricFinder.find(title, artist);
                    if (needLyric && r != null && r.lines.size() >= 2) {
                        String resp = api.saveAsset(t.path, "lyric", r.lrc.getBytes("UTF-8"));
                        if (ApiClient.respOk(resp)) done.append("歌词(").append(r.source).append(") ");
                        local = r.lines;
                    }
                    if (!hasCover) {
                        String url = r != null && r.coverUrl.length() > 10
                                ? r.coverUrl : LyricFinder.coverUrl(title, artist);
                        if (url.length() > 10) {
                            byte[] pic = LyricFinder.httpBytes(url, "https://music.163.com/");
                            if (isImage(pic) && pic.length > 1024) {
                                String resp = api.saveAsset(t.path, "cover", pic);
                                if (ApiClient.respOk(resp)) done.append("封面 ");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                return "";
            }
            return done.toString();
        }
        @Override protected void onPostExecute(String done) {
            autoFixBusy = false;
            if (done.length() > 0) {
                toast("已自动补上《" + shortName(t.name) + "》的 " + done.trim());
                if (status != null && t.path.equals(status.path)) {
                    lyricFor = "";
                    coverFor = "";
                    updateStatus();
                }
            }
        }
    }

    // ============ 轮询 ============
    private void requestStatus() {
        if (api == null || statusBusy || refreshBusy) return;
        statusBusy = true;
        pool(new StatusTask());
    }

    private void startPolling() {
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                requestStatus();
                handler.postDelayed(this, 2500);
            }
        }, 2500);
    }

    private void pool(AsyncTask task) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.HONEYCOMB) {
            // 必须显式传 Void[]：原始类型 AsyncTask 擦除后 executeOnExecutor 会创建 Object[]，
            // 桥接方法转型成 Void[] 时抛 ClassCastException，进程直接闪退（点连接必崩的就是它）。
            task.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR, new Void[0]);
        } else {
            task.execute();
        }
    }

    // ============ 异步任务 ============
    private class PingTask extends AsyncTask<Void, Void, String> {
        private final String target;
        PingTask(String ip) { this.target = ip; }
        @Override protected String doInBackground(Void... v) {
            try { return new ApiClient(target).ping() ? null : "盒子无响应"; }
            catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            if (err == null) {
                markOk(); renderConn();
                String ver;
                if (api == null) ver = "";
                else if (api.serverName != null && api.serverName.length() > 0)
                    ver = "（电视端 v" + api.serverName + "）"
                            + (api.serverVer >= 3 ? "" : "，协议较旧，上传会慢，请装新版电视端 APK");
                else
                    ver = "（电视端是旧包，没上报版本号，上传会慢，请装新版电视端 APK）";
                toast("已连接 " + target + ver);
                refresh();
            } else {
                markFail(err); renderConn(); toast("连接失败:" + err);
            }
        }
    }

    private class RefreshTask extends AsyncTask<Void, Void, String> {
        @Override protected String doInBackground(Void... v) {
            try {
                List<ApiClient.Track> ts = api.listTracks();
                ApiClient.Status st = api.status();
                tracks = ts;
                status = st;
                return null;
            } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            refreshBusy = false;
            if (err != null) { markFail(err); renderConn(); toast("曲库刷新失败:" + err); }
            else {
                markOk(); renderList(); updateStatus();
                // 明确反馈：点了按钮要有结果，否则看起来像没反应
                toast("曲库已刷新 · " + tracks.size() + " 首"
                        + (tracks.isEmpty() ? "（盒子曲库为空，先上传音乐）" : ""));
            }
        }
    }

    private class StatusTask extends AsyncTask<Void, Void, String> {
        @Override protected String doInBackground(Void... v) {
            try { status = api.status(); return null; }
            catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            statusBusy = false;
            if (err != null) {
                // 单次超时很常见（盒子在写盘/忙），连续两次失败才判定掉线，避免状态闪红
                if (++pollFail >= 2) { markFail(err); renderConn(); }
            } else {
                pollFail = 0;
                if (!connected) markOk();
                renderConn();
                updateStatus();
            }
        }
    }

    private class ActionTask extends AsyncTask<Void, Void, String> {
        private final String a, p;
        private final int val;
        ActionTask(String a, String p, int val) { this.a = a; this.p = p; this.val = val; }
        @Override protected String doInBackground(Void... v) {
            try {
                String r = api.action(a, p, val);
                if (r.contains("\"ok\":false")) return errText(r);
                return null;
            } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            if (err != null) { toast("操作失败:" + err); markFail(err); renderConn(); }
            else {
                if (!connected) markOk();
                renderConn(); requestStatus();
                // 切歌后电视端状态可能晚一拍，补一次刷新让歌名/封面尽快同步
                handler.postDelayed(new Runnable() {
                    @Override public void run() { requestStatus(); }
                }, 500);
            }
        }
    }

    private class LyricTask extends AsyncTask<Void, Void, String> {
        private final String path;
        LyricTask(String path) { this.path = path; }
        @Override protected String doInBackground(Void... v) {
            try { return api.lyric(path); }
            catch (Exception e) { return ""; }
        }
        @Override protected void onPostExecute(String text) {
            if (!path.equals(lyricFor)) return;
            lyricLines = LyricParser.parse(text);
            lyricLoaded = true;
            renderLyrics(status == null ? 0 : status.position);
        }
    }

    private class UploadTask extends AsyncTask<Void, Object, String> {
        private final Uri uri;
        private final String name;
        private final String target;
        private long lastPush = 0;
        /** 盒子把 USB 上传回退到内部存储时为 true（U 盘卷不可写），提示要如实说明落点。 */
        private boolean fallback = false;
        UploadTask(Uri uri, String name, String target) {
            this.uri = uri; this.name = name; this.target = target;
        }
        @Override protected void onPreExecute() {
            uploadBox.setVisibility(View.VISIBLE);
            tvUpload.setSingleLine(false);
            pbUpload.setProgress(0);
            tvUpload.setTextColor(colAccent);
            tvUpload.setText("准备上传《" + name + "》到"
                    + ("usb".equals(target) ? "U盘" : "内部存储") + "… 0%");
        }
        /** percent / 已发字节 / 总字节 / 阶段说明。 */
        private void push(final int percent, final long sent, final long total, final String phase, boolean force) {
            long now = System.currentTimeMillis();
            if (!force && now - lastPush < 30) return;
            lastPush = now;
            final int pct = Math.max(0, Math.min(100, percent));
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (tvUpload == null) return;
                    pbUpload.setProgress(pct * 10);
                    tvUpload.setText(phase + "  " + kb(sent) + " / " + kb(total)
                            + "  ·  " + pct + "%" + speed(sent, total)
                            + ((api != null && !api.fastUpload && api.serverVer > 0)
                               ? "\n盒子端是旧版，写盘很慢，建议先装新版电视端 APK" : ""));
                }
            });
        }
        @Override protected String doInBackground(Void... v) {
            File tmp = null;
            try {
                // 清掉上次失败留下的缓存：同名文件存在时 renameTo 会失败，
                // 结果会把 up_xxx.tmp 当文件名传给盒子（大文件容易踩到）。
                File[] stale = getCacheDir().listFiles();
                if (stale != null) {
                    for (File f : stale) {
                        if (f.getName().startsWith("up_") && f.getName().endsWith(".tmp")) f.delete();
                    }
                }
                // 第一步：把选择器给的内容流落到缓存（0~10%），这一步也有进度，避免"点了没反应"
                tmp = File.createTempFile("up_", ".tmp", getCacheDir());
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) return "读不到文件";
                long sizeHint = 0;
                try { sizeHint = Long.parseLong(displaySize(uri)); } catch (Exception ignore) {}
                FileOutputStream out = new FileOutputStream(tmp);
                byte[] buf = new byte[65536];
                int n;
                long copied = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    copied += n;
                    if (sizeHint > 0) push((int) (copied * 30 / sizeHint), copied, sizeHint, "读取文件", false);
                    else push(0, copied, 0, "读取文件", false);
                }
                out.close(); in.close();

                // 不再依赖缓存文件名：显式把选择器里的真实文件名传给盒子
                final long totalReal = tmp.length();
                String r = api.upload(tmp, target, new ApiClient.Progress() {
                    @Override public void onProgress(long sent, long total) {
                        int pct = total <= 0 ? 30 : (int) (30 + sent * 70 / total);
                        // 字节发完但还没收到盒子回执时，明确告诉用户"在等盒子写盘"
                        push(pct, sent, total, (total > 0 && sent >= total) ? "等待盒子写盘确认" : "上传中", false);
                    }
                }, name);
                push(100, totalReal, totalReal, "上传中", true);
                if (r.contains("\"ok\":false")) return errText(r);
                // 盒子在 U 盘卷不可写时会自动改存内部存储，并回 fallback:true
                fallback = r.contains("\"fallback\":true");
                return null;
            } catch (Exception e) {
                String m = e.getMessage();
                if (m == null || m.length() == 0) m = "未知错误";
                if (m.toLowerCase(Locale.US).contains("broken pipe"))
                    m = "盒子提前断开连接（U盘只读/空间不足/文件过大），请先看盒子上的提示";
                return m;
            } finally { if (tmp != null) tmp.delete(); }
        }
        @Override protected void onProgressUpdate(Object... vals) {
            int pct = (Integer) vals[0];
            long sent = (Long) vals[1];
            long total = (Long) vals[2];
            String phase = (String) vals[3];
            pbUpload.setProgress(Math.max(0, Math.min(1000, pct * 10)));
            tvUpload.setText(phase + "  " + kb(sent) + " / " + kb(total)
                    + "  ·  " + pct + "%" + speed(sent, total)
                    + ((api != null && !api.fastUpload && api.serverVer > 0) ? "\n盒子端是旧版，写盘很慢，建议先装新版电视端 APK" : ""));
        }
        @Override protected void onPostExecute(String err) {
            if (err != null) {
                tvUpload.setTextColor(colBad);
                tvUpload.setSingleLine(false);
                tvUpload.setText("✘ 上传失败：" + err);
                uploadBox.setVisibility(View.VISIBLE);
                // U盘失败时自动拉一次诊断，把挂载/可写/剩余空间写进提示
                if ("usb".equals(target) && api != null) pool(new UsbDiagTask());
                handler.postDelayed(new Runnable() {
                    @Override public void run() { uploadBox.setVisibility(View.GONE); }
                }, "usb".equals(target) ? 18000 : 9000);
                toast("上传失败");
            } else {
                pbUpload.setProgress(1000);
                tvUpload.setTextColor(colGood);
                String where = ("usb".equals(target) && !fallback) ? "U盘" : "内部存储";
                tvUpload.setText("✔ 已上传到" + where
                        + (fallback ? "（U盘不可写，已自动改存本地）" : "")
                        + "：" + name + "（1 首）");
                toast(fallback ? "U盘不可写，已存到内部存储" : "上传成功");
                refresh();
                handler.postDelayed(new Runnable() {
                    @Override public void run() { uploadBox.setVisibility(View.GONE); }
                }, fallback ? 9000 : 2500);
            }
        }
    }

    /** 长按「上传音乐」查看各目录真实可写性与 mp3 分布。 */
    private void showFsDiag() {
        if (api == null) { toast("请先连接盒子"); return; }
        pool(new FsDiagTask());
    }

    private class FsDiagTask extends AsyncTask<Void, Void, String> {
        @Override protected String doInBackground(Void... v) {
            try { return api.fsInfo(); } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String json) {
            if (json == null) return;
            String msg;
            if (!json.contains("\"dirs\"")) msg = "诊断失败:" + json;
            else {
                StringBuilder sb = new StringBuilder("存储诊断（可写 / mp3 数）\n");
                String[] parts = json.split("\\{", 3);
                String body = json.substring(json.indexOf("\"dirs\":[") + 8);
                String[] items = body.split("\\}");
                for (String it : items) {
                    String p = ApiClient.firstStrPublic(it, "p");
                    if (p.length() == 0) continue;
                    boolean w = it.contains("\"w\":true");
                    String e = ApiClient.firstStrPublic(it, "e");
                    int n = 0;
                    try { n = Integer.parseInt(ApiClient.numPublic(it, "mp3")); } catch (Exception ignore) {}
                    sb.append(p).append(" ").append(w ? "可写" : "不可写")
                            .append(" · mp3:").append(n);
                    if (!w && e.length() > 0) sb.append(" (").append(e).append(")");
                    sb.append("\n");
                }
                msg = sb.toString();
            }
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("盒子存储诊断")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .show();
        }
    }

    /** U盘上传失败后的诊断：显示挂载参数、是否可写、剩余空间。 */
    private class UsbDiagTask extends AsyncTask<Void, Void, ApiClient.UsbInfo> {
        @Override protected ApiClient.UsbInfo doInBackground(Void... v) {
            try { return ApiClient.usb(api.usbInfo()); } catch (Exception e) { return null; }
        }
        @Override protected void onPostExecute(ApiClient.UsbInfo u) {
            if (u == null || tvUpload == null || uploadBox.getVisibility() != View.VISIBLE) return;
            String mount = u.mount == null ? "未找到挂载行" : u.mount;
            if (mount.length() > 90) mount = mount.substring(0, 90) + "…";
            String err = u.error == null ? "" : u.error;
            String why = err.contains("EACCES") || err.contains("Permission denied")
                    ? " · 权限被拒(挂载uid=1023，盒子app无写权限)"
                    : (err.length() > 0 ? " · " + err : "");
            StringBuilder sb = new StringBuilder("✘ 上传失败 · U盘诊断\n挂载: ").append(mount)
                    .append("\n可写: ").append(u.writable).append(why)
                    .append("\n剩余: ").append(kb(u.free)).append(" / ").append(kb(u.total))
                    .append(" · 曲目: ").append(u.tracks).append(" · root: ").append(u.root)
                    .append(" · 存储权限: ").append(u.perm ? "已授予" : "未授予");
            if (u.candidates.size() > 0) {
                sb.append("\n候选挂载点:");
                for (int i = 0; i < u.candidates.size() && i < 10; i++) {
                    String[] c = u.candidates.get(i);
                    sb.append("\n  ").append(c[0]).append(" ").append(c[1]);
                }
            }
            tvUpload.setText(sb.toString());
        }
    }

    // 上传速度统计：记录起点时间，按已发字节估算瞬时速度
    private long speedT0 = 0, speedBytes = 0;
    private String speed(long sent, long total) {
        long now = System.currentTimeMillis();
        if (speedT0 == 0 || sent < speedBytes) { speedT0 = now; speedBytes = sent; return ""; }
        long dt = now - speedT0;
        if (dt < 400) return "";
        double mbps = (sent - speedBytes) / 1048576.0 / (dt / 1000.0);
        speedT0 = now; speedBytes = sent;
        if (mbps <= 0) return "";
        return "  ·  " + String.format("%.1f", mbps) + " MB/s";
    }

    private String displaySize(Uri uri) {
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        if (c != null) {
            try {
                int i = c.getColumnIndex(OpenableColumns.SIZE);
                if (i >= 0 && c.moveToFirst()) return String.valueOf(c.getLong(i));
            } finally { c.close(); }
        }
        return "0";
    }

    /** 1234567 -> "1.18 MB"，数字小的时候显示 KB，看起来一直在跳。 */
    private static String kb(long bytes) {
        if (bytes >= 1048576) return String.format("%.2f MB", bytes / 1048576.0);
        return (bytes / 1024) + " KB";
    }

    private class DeleteTask extends AsyncTask<Void, Void, String> {
        private final ApiClient.Track t;
        DeleteTask(ApiClient.Track t) { this.t = t; }
        @Override protected String doInBackground(Void... v) {
            try {
                String r = api.deleteByPath(t.path);
                if (r.contains("\"ok\":false")) return errText(r);
                return null;
            } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            if (err != null) toast("删除失败:" + err);
            else { toast("已删除:" + t.name); refresh(); }
        }
    }

    private class RenameTask extends AsyncTask<Void, Void, String> {
        private final String path, name;
        RenameTask(String path, String name) { this.path = path; this.name = name; }
        @Override protected String doInBackground(Void... v) {
            try {
                String r = api.rename(path, name);
                if (r.contains("\"ok\":false")) return errText(r);
                return null;
            } catch (Exception e) { return e.getMessage(); }
        }
        @Override protected void onPostExecute(String err) {
            if (err != null) toast("重命名失败:" + err);
            else { toast("已重命名"); refresh(); }
        }
    }

    private static String errText(String json) {
        if (json == null) return "未知错误";
        String e = ApiClient.respError(json);
        return e.length() > 0 ? e : json;
    }

    // ============ 历史 IP ============
    private void loadHistory() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String s = sp.getString(KEY_HISTORY, "");
        if (s.length() > 0) history = new ArrayList<String>(Arrays.asList(s.split(",")));
    }

    private void saveHistory(String ip) {
        List<String> l = new ArrayList<String>();
        l.add(ip);
        for (String h : history) if (!h.equals(ip)) l.add(h);
        if (l.size() > 8) l = l.subList(0, 8);
        history = l;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(","); sb.append(l.get(i)); }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HISTORY, sb.toString()).commit();
        hostAdapter.clear();
        hostAdapter.addAll(history);
        hostAdapter.notifyDataSetChanged();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(etHost.getWindowToken(), 0);
    }

    private void toast(String m) {
        Toast t = Toast.makeText(this, m, Toast.LENGTH_SHORT);
        // 放到封面卡片最下沿（进度条上方）：从屏幕底部数，底部Tab栏+播放控制行+
        // 进度/音量两行约 190dp，Toast 落在其上，正好是封面图底部红框位置。
        t.setGravity(android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL,
                0, dp(190));
        t.show();
    }
}
