package com.hiweny.geminiagent;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.Animation;
import android.view.animation.ScaleAnimation;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int TAB_CONTROL = 0, TAB_WEB = 1, TAB_CHAT = 2;
    private static final int REQ_FILE = 1001;
    private static final int REQ_NOTIF = 1002;
    private static final String[] UA = new String[]{};

    private Theme theme;
    private LinearLayout rootView, bottomNav;
    private OnBackInvokedCallback backCallback;
    private ScrollView controlScroll;
    private FrameLayout webPanel;
    private View controlPanel;
    private LinearLayout chatPanel, chatList;
    private ScrollView chatScroll;
    private boolean chatAtBottom = true;
    private boolean pendingScrollToBottom = false;
    private TextView chatJumpBottomBtn;
    private android.widget.EditText chatInput;
    private android.widget.Button chatSendBtn;
    private final List<String[]> chatHistory = new ArrayList<>();
    private ChatDbHelper chatDb;
    private long currentSessionId = -1;
    private volatile boolean chatBusy = false;
    private volatile boolean chatStoppedByUser = false;
    private volatile HttpURLConnection activeChatConn;
    private volatile String chatLiveStatus = "";
    private LinearLayout chatTypingRow;
    private TextView chatTypingTv;
    private int chatTypingTick = 0;
    private final Runnable chatTypingTask = new Runnable() {
        @Override public void run() {
            if (!chatBusy || chatTypingTv == null) return;
            String[] dots = new String[]{".", "..", "..."};
            int idx = chatTypingTick % dots.length;
            String baseLabel = (chatLiveStatus != null && !chatLiveStatus.isEmpty())
                ? "Menjalankan " + chatLiveStatus + " "
                : "Memproses AI & MCP ";
            chatTypingTv.setText(baseLabel + dots[idx]);
            if (chatSendBtn != null) {
                chatSendBtn.setText("Stop");
            }
            chatTypingTick++;
            handler.postDelayed(this, 450);
        }
    };
    private int currentTab = TAB_CONTROL;

    private TextView tvService, tvWeb, tvLogin, tvCalls, tvCtx, tvLast, tvBase, tvKey, tvLog, tvMcp;
    private LinearLayout navIconBoxControl, navIconBoxWeb, navIconBoxChat;
    private TextView navIconControl, navIconWeb, navIconChat, navLabelControl, navLabelWeb, navLabelChat;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastBack = 0;

    private ValueCallback<Uri[]> filePathCallback;

    private final Runnable statsTask = new Runnable() {
        @Override public void run() {
            refreshStats();
            handler.postDelayed(this, 2000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        theme = Theme.of(this);
        enableEdgeToEdge();
        buildUi();
        WebHost.setActivity(this);
        WebHost.setDark(theme.dark);
        WebHost.setFileChooser(this::onShowFileChooser);
        ApiService.start(this);
        BionicEnvContainer.init(this);
        requestNotifPermission();
        requestBatteryWhitelist();
        if (Util.prefs(this).getBoolean("keep_screen", true)) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        handler.post(attachWebRunnable);
        handler.postDelayed(statsTask, 1500L);
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        WebHost.ensure(this, WebHost.loadBridgeJs(this));
    }

    private final Runnable attachWebRunnable = new Runnable() {
        int tries = 0;
        @Override public void run() {
            if (WebHost.get() != null) {
                if (webPanel != null) WebHost.attachTo(webPanel);
            } else if (tries++ < 20) {
                handler.postDelayed(this, 300L);
            }
        }
    };

    /* ================= Jendela / Tema ================= */

    @SuppressWarnings("deprecation")
    private void enableEdgeToEdge() {
        Window w = getWindow();
        View decor = w.getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        w.setStatusBarColor(android.graphics.Color.TRANSPARENT);
        w.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        applyBarIcons();
    }

    @SuppressWarnings("deprecation")
    private void applyBarIcons() {
        View decor = getWindow().getDecorView();
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (!theme.dark) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(flags);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean nowDark = (newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (nowDark != theme.dark) {
            theme = Theme.of(this);
            WebHost.setDark(theme.dark);
            buildUi();
            WebHost.attachTo(webPanel);
            handler.post(attachWebRunnable);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webPanel != null) WebHost.attachTo(webPanel);
        refreshStats();
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); } catch (Exception ignored) {}
            backCallback = null;
        }
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        WebHost.setActivity(null);
        WebHost.detachFromParent();
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() { handleBack(); }

    private void handleBack() {
        if (currentTab == TAB_WEB || currentTab == TAB_CHAT) { switchTab(TAB_CONTROL); return; }
        long now = System.currentTimeMillis();
        if (now - lastBack < 2000) { super.onBackPressed(); moveTaskToBack(true); }
        else { lastBack = now; toast("Tekan kembali sekali lagi untuk keluar (layanan tetap berjalan di latar belakang)"); }
    }

    /* ================= Penyusunan UI ================= */

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable roundedBg(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }
    private GradientDrawable strokeBg(int color, int stroke, int radiusDp) {
        GradientDrawable g = roundedBg(color, radiusDp);
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private void buildUi() {
        rootView = new LinearLayout(this);
        rootView.setOrientation(LinearLayout.VERTICAL);
        rootView.setBackgroundColor(theme.bg());
        FrameLayout container = new FrameLayout(this);
        controlPanel = buildControlPanel();
        container.addView(controlPanel, new FrameLayout.LayoutParams(-1, -1));
        webPanel = new FrameLayout(this);
        webPanel.setBackgroundColor(theme.bg());
        webPanel.setClipChildren(true);
        webPanel.setClipToPadding(true);
        webPanel.setVisibility(View.GONE);
        container.addView(webPanel, new FrameLayout.LayoutParams(-1, -1));
        chatPanel = buildChatPanel();
        chatPanel.setVisibility(View.GONE);
        container.addView(chatPanel, new FrameLayout.LayoutParams(-1, -1));
        rootView.addView(container, new LinearLayout.LayoutParams(-1, 0, 1f));
        rootView.addView(buildBottomNav(), new LinearLayout.LayoutParams(-1, -2));
        setContentView(rootView);
        applyWindowInsets();
        updateNavStyle();
    }

    @SuppressWarnings("deprecation")
    private void applyWindowInsets() {
        if (rootView == null) return;
        rootView.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            if (controlScroll != null) {
                controlScroll.setPadding(dp(14), top + dp(12), dp(14), dp(12));
                controlScroll.setClipToPadding(false);
            }
            if (webPanel != null) {
                webPanel.setPadding(0, top, 0, 0);
            }
            if (chatPanel != null) {
                chatPanel.setPadding(0, top, 0, 0);
            }
            if (bottomNav != null) bottomNav.setPadding(0, 0, 0, bottom);
            return insets;
        });
        rootView.requestApplyInsets();
    }

    private View buildBottomNav() {
        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.VERTICAL);
        bottomNav.setBackgroundColor(theme.headerBg());
        bottomNav.setElevation(dp(10));
        View divider = new View(this);
        divider.setBackgroundColor(theme.divider());
        bottomNav.addView(divider, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(24), dp(8), dp(24), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        LinearLayout c = buildNavItem("\uD83C\uDF9B", "Kontrol", v -> switchTab(TAB_CONTROL));
        LinearLayout w = buildNavItem("\uD83D\uDCAC", "Obrolan", v -> switchTab(TAB_WEB));
        LinearLayout a = buildNavItem("\u26A1", "AI MCP", v -> switchTab(TAB_CHAT));
        row.addView(c, lp);
        row.addView(w, lp);
        row.addView(a, lp);
        bottomNav.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return bottomNav;
    }

    private LinearLayout buildNavItem(String icon, String label, final View.OnClickListener onClick) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        final LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(dp(22), dp(5), dp(22), dp(5));
        GradientDrawable g = roundedBg(theme.accent(), 20);
        g.setAlpha(0);
        pill.setBackground(g);
        TextView ic = new TextView(this);
        ic.setText(icon);
        ic.setTextSize(21f);
        pill.addView(ic);
        col.addView(pill);
        TextView lb = new TextView(this);
        lb.setText(label);
        lb.setTextSize(11.5f);
        lb.setGravity(Gravity.CENTER);
        lb.setPadding(0, dp(3), 0, 0);
        col.addView(lb);
        if ("\uD83C\uDF9B".equals(icon)) { navIconBoxControl = pill; navIconControl = ic; navLabelControl = lb; }
        else if ("\u26A1".equals(icon)) { navIconBoxChat = pill; navIconChat = ic; navLabelChat = lb; }
        else { navIconBoxWeb = pill; navIconWeb = ic; navLabelWeb = lb; }
        col.setOnClickListener(v -> { onClick.onClick(v); animateNavPill(pill); });
        return col;
    }

    private void animateNavPill(LinearLayout pill) {
        ScaleAnimation a = new ScaleAnimation(0.7f, 1f, 0.7f, 1f, 1, 0.5f, 1, 0.5f);
        a.setDuration(200);
        pill.startAnimation(a);
    }

    private void switchTab(int tab) {
        currentTab = tab;
        boolean control = tab == TAB_CONTROL;
        boolean web = tab == TAB_WEB;
        boolean chat = tab == TAB_CHAT;
        controlPanel.setVisibility(control ? View.VISIBLE : View.GONE);
        webPanel.setVisibility(web ? View.VISIBLE : View.GONE);
        if (chatPanel != null) chatPanel.setVisibility(chat ? View.VISIBLE : View.GONE);
        if (web) WebHost.attachTo(webPanel);
        updateNavStyle();
        if (control) refreshStats();
    }

    private void updateNavStyle() {
        styleNav(navIconBoxControl, navLabelControl, currentTab == TAB_CONTROL);
        styleNav(navIconBoxWeb, navLabelWeb, currentTab == TAB_WEB);
        styleNav(navIconBoxChat, navLabelChat, currentTab == TAB_CHAT);
    }

    private void styleNav(LinearLayout pill, TextView label, boolean active) {
        if (pill == null || pill.getBackground() == null) return;
        ((GradientDrawable) pill.getBackground()).setAlpha(active ? 40 : 0);
        label.setTextColor(active ? theme.accent() : theme.textSub());
        label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
    }

    /* ================= Panel kontrol ================= */

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(strokeBg(theme.cardBg(), theme.divider(), 16));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(6), 0, dp(6));
        c.setLayoutParams(lp);
        return c;
    }

    private TextView cardTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13.5f);
        t.setTextColor(theme.accent());
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    private TextView line(String label, String value) {
        TextView t = new TextView(this);
        t.setText(label + ": " + value);
        t.setTextSize(13.5f);
        t.setTextColor(theme.text());
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    private View buildControlPanel() {
        controlScroll = new ScrollView(this);
        controlScroll.setBackgroundColor(theme.bg());
        controlScroll.setFillViewport(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        controlScroll.addView(col, new LinearLayout.LayoutParams(-1, -2));

        // Judul
        TextView h = new TextView(this);
        h.setText("Gemini Agent");
        h.setTextSize(20f);
        h.setTextColor(theme.text());
        h.setTypeface(null, Typeface.BOLD);
        col.addView(h);
        TextView sub = new TextView(this);
        sub.setText("Bungkus situs gemini.google.com menjadi API lokal kompatibel OpenAI");
        sub.setTextSize(12f);
        sub.setTextColor(theme.textSub());
        sub.setPadding(0, dp(2), 0, dp(6));
        col.addView(sub);

        // Status
        LinearLayout st = card();
        st.addView(cardTitle("Status layanan"));
        tvService = line("Layanan", "—"); st.addView(tvService);
        tvWeb = line("Halaman", "—"); st.addView(tvWeb);
        tvLogin = line("Masuk", "—"); st.addView(tvLogin);
        tvCalls = line("Panggilan", "—"); st.addView(tvCalls);
        tvCtx = line("Konteks sesi", "—"); st.addView(tvCtx);
        tvLast = line("Terakhir", "—"); st.addView(tvLast);
        col.addView(st);

        // Antarmuka
        LinearLayout api = card();
        api.addView(cardTitle("Info antarmuka"));
        tvBase = line("URL Dasar", "—"); api.addView(tvBase);
        tvKey = line("Kunci API", "—"); api.addView(tvKey);
        api.addView(rowButtons(new String[][]{
                {"Salin URL Dasar", "copy_base"}, {"Salin Kunci API", "copy_key"}
        }));
        col.addView(api);

        // Pengaturan
        LinearLayout set = card();
        set.addView(cardTitle("Pengaturan"));
        set.addView(makeRow("Port", "port"));
        set.addView(makeRow("Kunci API", "apikey"));
        set.addView(makeRow("Waktu tunggu (detik)", "timeout"));
        set.addView(makeRowCycle("Strategi berpikir", "thinking_mode", new String[]{"auto", "on", "off"}, "Ikuti / paksa aktif / paksa nonaktif"));
        set.addView(makeRowCycle("Strategi pencarian", "search_mode", new String[]{"auto", "on", "off"}, "Ikuti / paksa aktif / paksa nonaktif"));
        set.addView(makeSwitch("Mode tanpa status", "Kirim seluruh percakapan setiap kali (tidak bergantung pada memori sesi situs)", "stateless"));
        set.addView(makeSwitch("Percakapan baru otomatis", "Buat percakapan baru saat konteks mencapai ambang batas", "auto_newchat"));
        set.addView(makeRow("Batas konteks (token)", "context_tokens"));
        set.addView(makeRow("Ambang percakapan baru (%)", "newchat_threshold"));
        set.addView(makeRow("Batas panjang prompt (karakter)", "max_prompt_chars"));
        set.addView(makeRow("Maksimum gambar referensi", "max_ref_images"));
        set.addView(makeRow("Batas waktu total MCP (detik)", "mcp_total_timeout"));
        set.addView(makeSwitch("Layar tetap menyala", "Tingkatkan peluang tetap hidup di latar belakang (bisa dimatikan)", "keep_screen"));
        set.addView(makeSwitch("Bola mengambang (akses cepat / bantu keep-alive)", "Bola kecil selalu tampil; beranimasi saat AI menjawab; ketuk untuk kembali ke aplikasi", "floating_ball"));
        col.addView(set);

        // MCP
        LinearLayout mcp = card();
        mcp.addView(cardTitle("MCP (Model Context Protocol)"));
        mcp.addView(makeSwitch("Aktifkan MCP",
                "Gabungkan alat dari server MCP ke permintaan Gemini", "mcp_enabled"));
        mcp.addView(makeSwitch("Jalankan alat MCP otomatis",
                "Server menjalankan alat MCP dan melanjutkan jawaban tanpa campur tangan klien", "mcp_auto"));
        mcp.addView(makeRow("Maksimum putaran MCP", "mcp_max_rounds"));
        mcp.addView(rowButtons(new String[][]{{"Kelola server MCP", "mcp_manage"}}));
        tvMcp = line("Status MCP", "—");
        mcp.addView(tvMcp);
        col.addView(mcp);

        // Tindakan
        LinearLayout act = card();
        act.addView(cardTitle("Tindakan"));
        act.addView(rowButtons(new String[][]{
                {"Mulai layanan", "start_svc"}, {"Hentikan layanan", "stop_svc"}
        }));
        act.addView(rowButtons(new String[][]{
                {"Percakapan baru", "new_chat"}, {"Muat ulang halaman", "reload"}
        }));
        act.addView(rowButtons(new String[][]{
                {"Pengaturan aksesibilitas", "access"}, {"Daftar putih baterai", "battery"}
        }));
        act.addView(rowButtons(new String[][]{
                {"Izin notifikasi", "notif"}, {"Bersihkan log", "clearlog"}
        }));
        col.addView(act);

        // Log
        LinearLayout logCard = card();
        logCard.addView(cardTitle("Log layanan"));
        tvLog = new TextView(this);
        tvLog.setTextSize(11.5f);
        tvLog.setTextColor(theme.textSub());
        tvLog.setLineSpacing(0, 1.15f);
        logCard.addView(tvLog);
        col.addView(logCard);

        return controlScroll;
    }

    private LinearLayout makeRow(final String name, final String key) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));
        TextView t = new TextView(this);
        t.setText(name);
        t.setTextSize(13.5f);
        t.setTextColor(theme.text());
        t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(t);
        TextView v = new TextView(this);
        v.setText(String.valueOf(currentSetting(key)));
        v.setTextSize(13.5f);
        v.setTextColor(theme.accent());
        v.setTag(key);
        row.addView(v);
        row.setOnClickListener(x -> editSetting(name, key, (TextView) v));
        return row;
    }

    private LinearLayout makeRowCycle(final String name, final String key, final String[] values, final String hint) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        TextView t = new TextView(this);
        t.setText(name); t.setTextSize(13.5f); t.setTextColor(theme.text());
        col.addView(t);
        TextView h = new TextView(this);
        h.setText(hint); h.setTextSize(11f); h.setTextColor(theme.textSub());
        col.addView(h);
        row.addView(col);
        final TextView v = new TextView(this);
        v.setText(cycleLabel(String.valueOf(currentSetting(key))));
        v.setTextSize(13.5f);
        v.setTextColor(theme.accent());
        row.addView(v);
        row.setOnClickListener(x -> {
            String cur = String.valueOf(currentSetting(key));
            int idx = 0;
            for (int i = 0; i < values.length; i++) if (values[i].equals(cur)) idx = i;
            String next = values[(idx + 1) % values.length];
            putSetting(key, next);
            v.setText(cycleLabel(next));
            GeminiController.get().configure(
                    String.valueOf(currentSetting("thinking_mode")), String.valueOf(currentSetting("search_mode")));
            toast(name + " → " + cycleLabel(next));
        });
        return row;
    }

    private static String cycleLabel(String value) {
        if ("auto".equals(value)) return "Otomatis";
        if ("on".equals(value)) return "Aktif";
        if ("off".equals(value)) return "Nonaktif";
        return value;
    }

    private View makeSwitch(final String name, String desc, final String key) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        TextView t = new TextView(this);
        t.setText(name); t.setTextSize(13.5f); t.setTextColor(theme.text());
        col.addView(t);
        TextView h = new TextView(this);
        h.setText(desc); h.setTextSize(11f); h.setTextColor(theme.textSub());
        col.addView(h);
        row.addView(col);
        Switch sw = new Switch(this);
        boolean defOn = "keep_screen".equals(key) || "stateless".equals(key) || "auto_newchat".equals(key)
                || "mcp_enabled".equals(key) || "mcp_auto".equals(key);
        sw.setChecked(Util.prefs(this).getBoolean(key, defOn));
        sw.setOnCheckedChangeListener((b, checked) -> {
            Util.prefs(this).edit().putBoolean(key, checked).apply();
            if ("keep_screen".equals(key)) {
                if (checked) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            if ("floating_ball".equals(key)) {
                if (checked) {
                    if (!ApiService.canOverlay(MainActivity.this)) {
                        Toast.makeText(MainActivity.this, "Beri izin \"Tampil di atas aplikasi lain\" terlebih dahulu, lalu aktifkan sakelar ini kembali", Toast.LENGTH_LONG).show();
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception ignored) {}
                        sw.setChecked(false);   // aktifkan setelah izin diberikan
                        return;
                    }
                    ApiService.start(MainActivity.this);
                    ApiService svc = ApiService.instance();
                    if (svc != null) svc.showFloatingBall();
                } else {
                    ApiService svc = ApiService.instance();
                    if (svc != null) svc.hideFloatingBall();
                }
            }
        });
        row.addView(sw);
        return row;
    }

    private LinearLayout rowButtons(String[][] items) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        for (String[] it : items) {
            TextView b = new TextView(this);
            b.setText(it[0]);
            b.setTextSize(13f);
            b.setTextColor(theme.text());
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(10), dp(10), dp(10), dp(10));
            b.setBackground(strokeBg(theme.btnBg(), theme.btnStroke(), 12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            b.setLayoutParams(lp);
            final String action = it[1];
            b.setOnClickListener(v -> onAction(action));
            row.addView(b);
        }
        return row;
    }

    /* ================= Baca/tulis pengaturan ================= */

    private Object currentSetting(String key) {
        android.content.SharedPreferences sp = Util.prefs(this);
        switch (key) {
            case "port": {
                int active = sp.getInt("port_active", 0);
                return active > 0 ? active : sp.getInt("port", 8787);
            }
            case "apikey": return sp.getString("api_key", "sk-geminiagent");
            case "timeout": return sp.getInt("timeout", 300);
            case "thinking_mode": return sp.getString("thinking_mode", "on");
            case "search_mode": return sp.getString("search_mode", "off");
            case "context_tokens": return sp.getInt("context_tokens", 1000000);
            case "newchat_threshold": return sp.getInt("newchat_threshold", 70);
            case "mcp_max_rounds": return sp.getInt("mcp_max_rounds", 10);
            case "max_prompt_chars": return sp.getInt("max_prompt_chars", 32000);
            case "max_ref_images": return sp.getInt("max_ref_images", 40);
            case "mcp_total_timeout": return sp.getInt("mcp_total_timeout", 900);
        }
        return "";
    }

    private void putSetting(String key, String value) {
        android.content.SharedPreferences.Editor e = Util.prefs(this).edit();
        boolean portChanged = false;
        if ("port".equals(key)) {
            try {
                int pv = Integer.parseInt(value);
                if (pv < 1024 || pv > 65535) pv = 8787;
                e.putInt("port", pv);
                e.remove("port_active");
                portChanged = true;
            } catch (Exception ignored) {}
        }
        else if ("timeout".equals(key)) { try { e.putInt("timeout", Math.max(5, Integer.parseInt(value))); } catch (Exception ignored) {} }
        else if ("context_tokens".equals(key)) { try { e.putInt("context_tokens", Math.max(8000, Integer.parseInt(value))); } catch (Exception ignored) {} }
        else if ("newchat_threshold".equals(key)) { try { e.putInt("newchat_threshold", Math.max(10, Math.min(100, Integer.parseInt(value)))); } catch (Exception ignored) {} }
        else if ("mcp_max_rounds".equals(key)) { try { e.putInt("mcp_max_rounds", Math.max(1, Math.min(30, Integer.parseInt(value)))); } catch (Exception ignored) {} }
        else if ("max_prompt_chars".equals(key)) { try { e.putInt("max_prompt_chars", Math.max(1000, Math.min(32000, Integer.parseInt(value)))); } catch (Exception ignored) {} }
        else if ("max_ref_images".equals(key)) { try { e.putInt("max_ref_images", Math.max(0, Math.min(200, Integer.parseInt(value)))); } catch (Exception ignored) {} }
        else if ("mcp_total_timeout".equals(key)) { try { e.putInt("mcp_total_timeout", Math.max(60, Math.min(3600, Integer.parseInt(value)))); } catch (Exception ignored) {} }
        else e.putString(key, value);
        e.apply();
        if (portChanged) {
            ApiService svc = ApiService.instance();
            if (svc != null) {
                try { svc.restartHttp(); } catch (Exception ignored) {}
            }
        }
    }

    private void editSetting(final String name, final String key, final TextView view) {
        final EditText et = new EditText(this);
        et.setText(String.valueOf(currentSetting(key)));
        et.setTextColor(theme.text());
        et.setInputType(("port".equals(key) || "timeout".equals(key) || "context_tokens".equals(key)
                || "newchat_threshold".equals(key) || "mcp_max_rounds".equals(key)
                || "max_prompt_chars".equals(key) || "max_ref_images".equals(key)
                || "mcp_total_timeout".equals(key)) ? InputType.TYPE_CLASS_NUMBER : InputType.TYPE_CLASS_TEXT);
        new AlertDialog.Builder(this).setTitle("Ubah " + name).setView(et)
                .setPositiveButton("Simpan", (d, w) -> {
                    String v = et.getText().toString().trim();
                    putSetting(key, v);
                    view.setText(String.valueOf(currentSetting(key)));
                    if ("port".equals(key)) { toast("Port diubah; layanan HTTP dimulai ulang"); }
                    else if ("apikey".equals(key)) { toast("Kunci API diubah"); }
                    refreshStats();
                })
                .setNegativeButton("Batal", null).show();
    }

    /* ================= Tindakan ================= */

    private void onAction(String action) {
        switch (action) {
            case "copy_base": copy("http://127.0.0.1:" + currentSetting("port") + "/v1"); break;
            case "copy_key": copy(String.valueOf(currentSetting("apikey"))); break;
            case "start_svc": ApiService.start(this); toast("Memulai layanan…"); handler.postDelayed(this::refreshStats, 800); break;
            case "stop_svc": ApiService.stop(this); toast("Layanan dihentikan"); handler.postDelayed(this::refreshStats, 800); break;
            case "new_chat": doNewChat(); break;
            case "reload": WebHost.reload(); toast("Memuat ulang halaman…"); break;
            case "access": openAccessibility(); break;
            case "battery": requestBatteryWhitelist(); break;
            case "notif": requestNotifPermission(); break;
            case "clearlog": Util.clearLog(); refreshStats(); toast("Log dibersihkan"); break;
            case "mcp_manage": showMcpManager(); break;
        }
    }

    private void doNewChat() {
        ApiService.resetContext();
        new Thread(() -> {
            JSONObject r = GeminiController.get().newChat();
            handler.post(() -> toast(r.optBoolean("ok") ? "Percakapan baru dibuat (hitungan konteks direset)" : "Gagal membuat percakapan baru (lakukan manual di halaman obrolan)"));
        }).start();
    }

    /* ================= Manajemen server MCP ================= */

    private void showMcpManager() {
        final List<McpConfig.Server> servers = McpConfig.load(this);
        final AlertDialog[] holder = new AlertDialog[1];

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));

        if (servers.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Belum ada server MCP. Ketuk \"Tambah\" untuk menambahkan.");
            empty.setTextSize(13f);
            empty.setTextColor(theme.textSub());
            empty.setPadding(0, dp(8), 0, dp(8));
            box.addView(empty);
        }

        for (final McpConfig.Server s : servers) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            TextView info = new TextView(this);
            String state = s.enabled ? "" : " (nonaktif)";
            info.setText(s.displayName() + state + "\n" + s.transport.toUpperCase() + " · " + s.url);
            info.setTextSize(12.5f);
            info.setTextColor(theme.text());
            info.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
            row.addView(info);

            TextView edit = smallButton("Ubah");
            edit.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                showMcpEditor(s, servers);
            });
            row.addView(edit);

            TextView del = smallButton("Hapus");
            del.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("Hapus server MCP")
                    .setMessage("Hapus \"" + s.displayName() + "\"?")
                    .setPositiveButton("Hapus", (d, w) -> {
                        servers.remove(s);
                        McpConfig.save(this, servers);
                        if (holder[0] != null) holder[0].dismiss();
                        showMcpManager();
                    })
                    .setNegativeButton("Batal", null)
                    .show());
            row.addView(del);
            box.addView(row);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Server MCP")
                .setView(scroll)
                .setPositiveButton("Tambah", null)
                .setNegativeButton("Tutup", null)
                .create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            dlg.dismiss();
            showMcpEditor(null, servers);
        }));
        holder[0] = dlg;
        dlg.show();
    }

    private void showMcpEditor(final McpConfig.Server existing, final List<McpConfig.Server> servers) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));

        final EditText name = mcpInput("Nama server (mis. Filesystem)", existing == null ? "" : existing.name);
        box.addView(mcpLabel("Nama"));
        box.addView(name);

        final EditText url = mcpInput("https://contoh.com/mcp", existing == null ? "" : existing.url);
        box.addView(mcpLabel("URL"));
        box.addView(url);

        box.addView(mcpLabel("Transport"));
        final android.widget.Spinner transport = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, new String[]{"http", "sse"});
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        transport.setAdapter(adapter);
        if (existing != null && McpConfig.TRANSPORT_SSE.equals(existing.transport)) transport.setSelection(1);
        box.addView(transport);

        final EditText prefix = mcpInput("Awalan nama alat (opsional)", existing == null ? "" : existing.prefix);
        box.addView(mcpLabel("Awalan alat"));
        box.addView(prefix);

        final EditText headers = mcpInput("{\"Authorization\":\"Bearer ...\"}",
                existing == null ? "" : existing.headers.toString());
        headers.setSingleLine(false);
        headers.setMinLines(2);
        headers.setGravity(Gravity.TOP);
        headers.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(mcpLabel("Header HTTP (JSON, opsional)"));
        box.addView(headers);

        final EditText timeout = mcpInput("30", String.valueOf(existing == null ? 30 : existing.timeoutSec));
        timeout.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(mcpLabel("Waktu tunggu (detik)"));
        box.addView(timeout);

        final Switch enabled = new Switch(this);
        enabled.setText("Aktif");
        enabled.setTextColor(theme.text());
        enabled.setChecked(existing == null || existing.enabled);
        box.addView(enabled);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Tambah server MCP" : "Ubah server MCP")
                .setView(scroll)
                .setPositiveButton("Simpan", null)
                .setNegativeButton("Batal", null)
                .create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String u = url.getText().toString().trim();
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                toast("URL harus diawali http:// atau https://");
                return;
            }
            JSONObject h;
            String rawHeaders = headers.getText().toString().trim();
            if (rawHeaders.isEmpty()) {
                h = new JSONObject();
            } else {
                try {
                    h = new JSONObject(rawHeaders);
                } catch (Exception e) {
                    toast("Header HTTP bukan JSON yang valid");
                    return;
                }
            }
            int t;
            try {
                t = McpConfig.clampTimeout(Integer.parseInt(timeout.getText().toString().trim()));
            } catch (Exception e) {
                t = 30;
            }
            McpConfig.Server s = existing == null ? new McpConfig.Server() : existing;
            s.name = name.getText().toString().trim();
            s.url = u;
            s.transport = transport.getSelectedItemPosition() == 1 ? McpConfig.TRANSPORT_SSE : McpConfig.TRANSPORT_HTTP;
            s.prefix = prefix.getText().toString().trim();
            s.headers = h;
            s.timeoutSec = t;
            s.enabled = enabled.isChecked();
            if (existing == null) servers.add(s);
            McpConfig.save(this, servers);
            toast("Server MCP disimpan");
            dlg.dismiss();
            showMcpManager();
        }));
        dlg.show();
    }

    private TextView mcpLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12f);
        t.setTextColor(theme.textSub());
        t.setPadding(0, dp(8), 0, dp(2));
        return t;
    }

    private EditText mcpInput(String hint, String value) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setTextSize(13.5f);
        et.setTextColor(theme.text());
        et.setHintTextColor(theme.textSub());
        return et;
    }

    private TextView smallButton(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(12f);
        b.setTextColor(theme.accent());
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(10), dp(7), dp(10), dp(7));
        b.setBackground(strokeBg(theme.btnBg(), theme.btnStroke(), 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(4), 0, 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void copy(String s) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("ds", s));
        toast("Disalin: " + s);
    }

    private void openAccessibility() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            toast("Aktifkan \"Layanan aksesibilitas API\" agar lebih tahan di latar belakang");
        } catch (Exception e) { toast("Tidak dapat membuka pengaturan aksesibilitas"); }
    }

    private void requestBatteryWhitelist() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (!pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            }
        } catch (Exception ignored) {}
    }

    private void requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }
    }

    /* ================= Segarkan status ================= */

    private void refreshStats() {
        if (tvService == null) return;
        tvService.setText(ApiService.serviceRunning ? ApiService.state() : "Tidak berjalan (ketuk untuk memulai)");
        tvWeb.setText(WebHost.isReady() ? "gemini.google.com dimuat" : (WebHost.get() != null ? "Memuat…" : "Belum diinisialisasi"));
        tvLogin.setText(ApiService.isLoggedInText());
        tvCalls.setText("Total " + ApiService.totalCallsText());
        tvCtx.setText(ApiService.contextInfoText());
        tvLast.setText(ApiService.lastCallText());
        tvBase.setText("http://127.0.0.1:" + currentSetting("port") + "/v1");
        tvKey.setText(String.valueOf(currentSetting("apikey")));
        tvMcp.setText(ApiService.mcpStatusText());
        if (tvLog != null) tvLog.setText(Util.logText());
    }

    /* ================= Pemilih berkas ================= */

    private boolean onShowFileChooser(ValueCallback<Uri[]> cb, WebChromeClient.FileChooserParams params) {
        if (filePathCallback != null) { filePathCallback.onReceiveValue(null); }
        filePathCallback = cb;
        try {
            Intent intent = params.createIntent();
            startActivityForResult(intent, REQ_FILE);
            return true;
        } catch (Exception e) {
            filePathCallback = null;
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    List<Uri> list = new ArrayList<>();
                    for (int i = 0; i < n; i++) list.add(data.getClipData().getItemAt(i).getUri());
                    results = list.toArray(new Uri[0]);
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    /** Utilitas kecil: agar baca/tulis pengaturan tetap memakai pembungkus Util.prefs. */
    private static class SharedPreferencesHelper {
        private final android.content.Context ctx;
        SharedPreferencesHelper(android.content.Context c) { this.ctx = c; }
    }

    /* ================= Panel AI Chat (MCP) ================= */

    private LinearLayout buildChatPanel() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.bg());

        // Header (diberi jarak status bar agar tidak nabrak jam/sinyal/baterai)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int statusBarH = 0;
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) statusBarH = getResources().getDimensionPixelSize(resId);
        header.setPadding(dp(16), statusBarH + dp(12), dp(12), dp(12));
        header.setBackgroundColor(theme.headerBg());

        TextView title = new TextView(this);
        title.setText("AI Chat (MCP)");
        title.setTextColor(theme.text());
        title.setTextSize(17f);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        android.widget.Button btnNew = new android.widget.Button(this);
        btnNew.setText("+ Baru");
        btnNew.setTextSize(12f);
        btnNew.setAllCaps(false);
        btnNew.setTextColor(0xFF0A0A0B);
        btnNew.setBackground(roundedBg(theme.accent(), 10));
        btnNew.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnNew.setOnClickListener(v -> {
            if (chatBusy) {
                Toast.makeText(this, "Tunggu AI selesai menjawab...", Toast.LENGTH_SHORT).show();
                return;
            }
            if (chatDb == null) chatDb = new ChatDbHelper(this);
            currentSessionId = chatDb.createSession("Sesi Baru");
            Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
            chatHistory.clear();
            if (chatList != null) chatList.removeAllViews();
            addChatBubble("system", "Sesi baru dibuat. Riwayat sebelumnya tetap tersimpan di tombol 'Sesi'.");
        });
        android.widget.Button btnSessions = new android.widget.Button(this);
        btnSessions.setText("Sesi");
        btnSessions.setTextSize(12f);
        btnSessions.setAllCaps(false);
        btnSessions.setTextColor(theme.text());
        btnSessions.setBackground(roundedBg(theme.cardBg(), 10));
        btnSessions.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.rightMargin = dp(8);
        btnSessions.setOnClickListener(v -> showSessionPicker());
        header.addView(btnSessions, slp);
        header.addView(btnNew);
        root.addView(header);

        // Area pesan
        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatList = new LinearLayout(this);
        chatList.setOrientation(LinearLayout.VERTICAL);
        chatList.setPadding(dp(12), dp(10), dp(12), dp(28));
        chatScroll.addView(chatList);

        android.widget.FrameLayout chatWrap = new android.widget.FrameLayout(this);
        chatWrap.addView(chatScroll, new android.widget.FrameLayout.LayoutParams(-1, -1));

        chatJumpBottomBtn = new TextView(this);
        chatJumpBottomBtn.setText("\u2193");
        chatJumpBottomBtn.setTextSize(20f);
        chatJumpBottomBtn.setTypeface(null, Typeface.BOLD);
        chatJumpBottomBtn.setTextColor(0xFF0A0A0B);
        chatJumpBottomBtn.setGravity(Gravity.CENTER);
        chatJumpBottomBtn.setBackground(roundedBg(theme.accent(), 24));
        chatJumpBottomBtn.setVisibility(View.GONE);
        chatJumpBottomBtn.setOnClickListener(v -> {
            chatAtBottom = true;
            scrollChatToBottomForce();
        });
        android.widget.FrameLayout.LayoutParams jlp =
                new android.widget.FrameLayout.LayoutParams(dp(44), dp(44));
        jlp.gravity = Gravity.BOTTOM | Gravity.END;
        jlp.rightMargin = dp(14);
        jlp.bottomMargin = dp(14);
        chatWrap.addView(chatJumpBottomBtn, jlp);

        chatScroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (pendingScrollToBottom) return;
            chatAtBottom = isChatAtBottom();
            updateJumpButton();
        });

        root.addView(chatWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

        addChatBubble("system", "Siap. Semua pesan di tab ini melewati /v1/chat/completions (jembatan teks host MCP & Bionic aktif). Ketuk pesan untuk menyalin.");
        loadChatHistory();

        // Bar input
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(8), dp(10), dp(10));
        bar.setBackgroundColor(theme.headerBg());

        chatInput = new android.widget.EditText(this);
        chatInput.setHint("Tulis pesan untuk AI + MCP...");
        chatInput.setTextColor(theme.text());
        chatInput.setHintTextColor(theme.textSub());
        chatInput.setTextSize(14f);
        chatInput.setMaxLines(4);
        chatInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        chatInput.setBackground(roundedBg(theme.cardBg(), 12));
        bar.addView(chatInput, new LinearLayout.LayoutParams(0, -2, 1f));

        chatSendBtn = new android.widget.Button(this);
        chatSendBtn.setText("Kirim");
        chatSendBtn.setAllCaps(false);
        chatSendBtn.setTextColor(0xFF0A0A0B);
        chatSendBtn.setBackground(roundedBg(theme.accent(), 12));
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(-2, -2);
        sbp.leftMargin = dp(8);
        chatSendBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        chatSendBtn.setOnClickListener(v -> sendChatMessage());
        bar.addView(chatSendBtn, sbp);

        root.addView(bar);
        return root;
    }

    private boolean isChatAtBottom() {
        if (chatScroll == null) return true;
        View child = chatScroll.getChildAt(0);
        if (child == null) return true;
        int diff = child.getBottom() - (chatScroll.getHeight() + chatScroll.getScrollY());
        return diff <= dp(48);
    }

    private void scrollChatToBottom() {
        if (chatScroll == null) return;
        if (!chatAtBottom) return;
        scrollChatToBottomForce();
    }

    private void scrollChatToBottomForce() {
        if (chatScroll == null) return;
        pendingScrollToBottom = true;
        final Runnable r = () -> {
            if (chatScroll == null || chatList == null) return;
            int target = Math.max(0, chatList.getHeight() - chatScroll.getHeight());
            chatScroll.smoothScrollTo(0, target);
        };
        chatScroll.postOnAnimation(r);
        chatScroll.postDelayed(r, 80);
        chatScroll.postDelayed(r, 250);
        chatScroll.postDelayed(() -> {
            pendingScrollToBottom = false;
            chatAtBottom = isChatAtBottom();
            updateJumpButton();
        }, 400);
    }

    private void updateJumpButton() {
        if (chatJumpBottomBtn == null) return;
        if (pendingScrollToBottom) {
            chatJumpBottomBtn.setVisibility(View.GONE);
            return;
        }
        if (!chatAtBottom) {
            if (chatJumpBottomBtn.getVisibility() != View.VISIBLE) {
                chatJumpBottomBtn.setVisibility(View.VISIBLE);
                chatJumpBottomBtn.setAlpha(0f);
                chatJumpBottomBtn.animate().alpha(1f).setDuration(150).start();
            }
        } else {
            if (chatJumpBottomBtn.getVisibility() == View.VISIBLE) {
                chatJumpBottomBtn.animate().alpha(0f).setDuration(150).withEndAction(() -> {
                    if (chatJumpBottomBtn != null && chatAtBottom && !pendingScrollToBottom) {
                        chatJumpBottomBtn.setVisibility(View.GONE);
                    }
                }).start();
            }
        }
    }


    private void addChatBubble(String role, String text) {
        handler.post(() -> {
            if (chatList == null) return;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            boolean isUser = "user".equals(role);
            boolean isSys = "system".equals(role);
            row.setGravity(isUser ? Gravity.END : Gravity.START);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.bottomMargin = dp(8);

            if (!isUser && !isSys && text.contains("```")) {
                LinearLayout box = new LinearLayout(this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(dp(12), dp(9), dp(12), dp(9));
                box.setBackground(roundedBg(theme.cardBg(), 14));
                String[] parts = text.split("```", -1);
                for (int i = 0; i < parts.length; i++) {
                    String part = parts[i];
                    if (i % 2 == 1) {
                        int nl = part.indexOf('\n');
                        String lang = "";
                        String code = part;
                        if (nl >= 0) {
                            String first = part.substring(0, nl).trim();
                            if (first.matches("[a-zA-Z0-9_+#-]{1,20}")) {
                                lang = first;
                                code = part.substring(nl + 1);
                            }
                        }
                        final String copyCode = code.replaceFirst("\n$", "");
                        LinearLayout card = new LinearLayout(this);
                        card.setOrientation(LinearLayout.VERTICAL);
                        card.setBackground(strokeBg(Color.parseColor("#111113"), theme.divider(), 12));
                        card.setPadding(dp(12), dp(8), dp(12), dp(10));

                        LinearLayout hdr = new LinearLayout(this);
                        hdr.setOrientation(LinearLayout.HORIZONTAL);
                        hdr.setGravity(Gravity.CENTER_VERTICAL);
                        TextView ltv = new TextView(this);
                        ltv.setText(lang.isEmpty() ? "CODE" : lang.toUpperCase());
                        ltv.setTextSize(10.5f);
                        ltv.setTypeface(null, Typeface.BOLD);
                        ltv.setTextColor(Color.parseColor("#A1A1AA"));
                        hdr.addView(ltv, new LinearLayout.LayoutParams(0, -2, 1f));

                        TextView btnCopy = new TextView(this);
                        btnCopy.setText("Salin");
                        btnCopy.setTextSize(10.5f);
                        btnCopy.setTypeface(null, Typeface.BOLD);
                        btnCopy.setTextColor(0xFF0A0A0B);
                        btnCopy.setBackground(roundedBg(theme.accent(), 6));
                        btnCopy.setPadding(dp(8), dp(3), dp(8), dp(3));
                        btnCopy.setOnClickListener(v -> {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("code", copyCode));
                                Toast.makeText(this, "Kode disalin", Toast.LENGTH_SHORT).show();
                            }
                        });
                        hdr.addView(btnCopy);
                        card.addView(hdr);

                        TextView ctv = new TextView(this);
                        SpannableStringBuilder csb = new SpannableStringBuilder(copyCode);
                        csb.setSpan(new TypefaceSpan("monospace"), 0, copyCode.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        csb.setSpan(new RelativeSizeSpan(0.86f), 0, copyCode.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        csb.setSpan(new ForegroundColorSpan(Color.parseColor("#E6EDF3")), 0, copyCode.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        highlightCode(csb, 0, copyCode.length(), copyCode);
                        ctv.setText(csb);
                        ctv.setTextIsSelectable(true);
                        ctv.setPadding(0, dp(4), 0, 0);
                        card.addView(ctv);

                        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
                        clp.topMargin = dp(6);
                        clp.bottomMargin = dp(6);
                        box.addView(card, clp);
                    } else if (!part.trim().isEmpty()) {
                        TextView ptv = new TextView(this);
                        ptv.setText(renderMarkdown(part.trim()));
                        ptv.setTextIsSelectable(true);
                        ptv.setTextSize(14f);
                        ptv.setTextColor(theme.text());
                        box.addView(ptv);
                    }
                }
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
                blp.rightMargin = dp(24);
                row.addView(box, blp);
            } else {
                TextView tv = new TextView(this);
                if (!isUser && !isSys) {
                    tv.setText(renderMarkdown(text));
                } else {
                    tv.setText(text);
                }
                tv.setTextIsSelectable(true);
                tv.setTextSize(isSys ? 12.5f : 14f);
                tv.setTextColor(isSys ? theme.textSub() : (isUser ? 0xFF0A0A0B : theme.text()));
                tv.setPadding(dp(12), dp(9), dp(12), dp(9));
                int bgColor = isUser ? theme.accent() : theme.cardBg();
                tv.setBackground(isUser ? roundedBg(bgColor, 14) : strokeBg(bgColor, theme.divider(), 14));
                tv.setOnClickListener(v -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("chat", text));
                        Toast.makeText(this, "Pesan disalin", Toast.LENGTH_SHORT).show();
                    }
                });

                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
                if (isUser) tlp.leftMargin = dp(48);
                else tlp.rightMargin = dp(32);
                row.addView(tv, tlp);
            }
            chatList.addView(row, rlp);
            updateJumpButton();
            scrollChatToBottom();
        });
    }

    private void sendChatMessage() {
        if (chatBusy) {
            chatStoppedByUser = true;
            if (activeChatConn != null) {
                final HttpURLConnection c = activeChatConn;
                new Thread(() -> { try { c.disconnect(); } catch (Exception ignored) {} }).start();
            }
            chatSendBtn.setEnabled(false);
            chatSendBtn.setText("...");
            Toast.makeText(this, "Menghentikan proses AI...", Toast.LENGTH_SHORT).show();
            return;
        }
        String msg = chatInput.getText().toString().trim();
        if (msg.isEmpty()) return;
        chatInput.setText("");
        boolean firstMsg = chatHistory.isEmpty();
        chatHistory.add(new String[]{"user", msg});
        saveChatMessageDb("user", msg, firstMsg ? msg : null);
        chatAtBottom = true;
        addChatBubble("user", msg);

        chatBusy = true;
        chatStoppedByUser = false;
        chatLiveStatus = "";
        chatSendBtn.setEnabled(true);
        chatSendBtn.setText("Stop");
        chatSendBtn.setBackground(roundedBg(Color.parseColor("#3F3F46"), 12));
        showChatTyping();

        android.content.SharedPreferences sp = Util.prefs(this);
        int active = sp.getInt("port_active", 0);
        int port = active > 0 ? active : sp.getInt("port", 8787);
        String apiKey = sp.getString("api_key", "sk-geminiagent");
        String endpoint = "http://127.0.0.1:" + port + "/v1/chat/completions";

        new Thread(() -> {
            HttpURLConnection conn = null;
            StringBuilder contentBuf = new StringBuilder();
            StringBuilder thinkBuf = new StringBuilder();
            try {
                URL url = new URL(endpoint);
                conn = (HttpURLConnection) url.openConnection();
                activeChatConn = conn;
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(1900000);
                conn.setDoOutput(true);

                JSONObject payload = new JSONObject();
                payload.put("model", "gemini-2.5-flash");
                payload.put("stream", true);
                payload.put("client", "inapp_mcp");
                JSONArray msgs = new JSONArray();
                int userCount = 0;
                boolean hasSys = false;
                for (String[] item : chatHistory) {
                    if ("system".equals(item[0])) hasSys = true;
                    if ("user".equals(item[0])) userCount++;
                }
                if (!hasSys) {
                    JSONObject sys = new JSONObject();
                    sys.put("role", "system");
                    String sysContent = "Anda adalah asisten AI Gemini. Jawab ringkas, akurat, dan langsung ke inti. Jika alat MCP tersedia dan diperlukan, panggil alat tersebut.";
                    if (userCount > 1) {
                        sysContent += " Ini adalah lanjutan percakapan yang sudah berjalan; jangan mengulang jawaban atau memulai dari awal, lanjutkan dari konteks terakhir.";
                    }
                    sys.put("content", sysContent);
                    msgs.put(sys);
                }
                for (String[] item : chatHistory) {
                    if (item[1].startsWith("Error") || item[1].startsWith("⚠")) continue;
                    if ("assistant".equals(item[0]) && item[1].startsWith("[Pemikiran]")) continue;
                    JSONObject obj = new JSONObject();
                    obj.put("role", item[0]);
                    obj.put("content", item[1]);
                    msgs.put(obj);
                }
                payload.put("messages", msgs);

                OutputStream os = conn.getOutputStream();
                os.write(payload.toString().getBytes("UTF-8"));
                os.flush();
                os.close();

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    java.io.InputStream errStream = conn.getErrorStream();
                    if (errStream == null) errStream = conn.getInputStream();
                    BufferedReader er = new BufferedReader(new InputStreamReader(errStream, "UTF-8"));
                    StringBuilder es = new StringBuilder();
                    String el;
                    while ((el = er.readLine()) != null) es.append(el);
                    er.close();
                    addChatBubble("system", "Error HTTP " + code + ": " + es);
                    return;
                }

                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    if (line.startsWith(":")) continue;
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.equals("[DONE]")) break;
                    try {
                        JSONObject ev = new JSONObject(data);
                        JSONArray choices = ev.optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject ch = choices.optJSONObject(0);
                        if (ch == null) continue;
                        JSONObject d = ch.optJSONObject("delta");
                        if (d != null) {
                            if (d.has("content") && !d.isNull("content")) contentBuf.append(d.optString("content"));
                            if (d.has("reasoning_content") && !d.isNull("reasoning_content")) thinkBuf.append(d.optString("reasoning_content"));
                        }
                    } catch (Exception ignored) {}
                }
                br.close();

                String reply = contentBuf.toString().trim();
                if (reply.isEmpty() && thinkBuf.length() > 0) reply = "[Pemikiran] " + thinkBuf.toString().trim();
                if (reply.isEmpty()) reply = "⏳ AI belum selesai berpikir - kirim 'lanjutkan' untuk meneruskan.";
                chatHistory.add(new String[]{"assistant", reply});
                saveChatMessageDb("assistant", reply, null);
                addChatBubble("assistant", reply);
            } catch (Exception e) {
                String partial = contentBuf.toString().trim();
                String pth = thinkBuf.toString().trim();
                if (!partial.isEmpty() || !pth.isEmpty()) {
                    String pr = !partial.isEmpty() ? partial : ("[Pemikiran] " + pth);
                    chatHistory.add(new String[]{"assistant", pr});
                    saveChatMessageDb("assistant", pr, null);
                    addChatBubble("assistant", pr);
                    addChatBubble("system", "⚠ Koneksi terputus; jawaban parsial disimpan. Kirim 'lanjutkan' untuk meneruskan.");
                } else {
                    if (chatStoppedByUser) {
                        addChatBubble("system", "⏹ Proses AI dihentikan oleh pengguna.");
                    } else {
                        if (!chatHistory.isEmpty()) {
                            String[] last = chatHistory.get(chatHistory.size() - 1);
                            if ("user".equals(last[0]) && msg.equals(last[1])) {
                                chatHistory.remove(chatHistory.size() - 1);
                            }
                        }
                        addChatBubble("system", "Error koneksi (" + endpoint + "): " + e.getMessage());
                    }
                }
            } finally {
                activeChatConn = null;
                chatLiveStatus = "";
                if (conn != null) conn.disconnect();
                handler.post(() -> {
                    chatBusy = false;
                    chatStoppedByUser = false;
                    hideChatTyping();
                    if (chatSendBtn != null) {
                        chatSendBtn.setEnabled(true);
                        chatSendBtn.setText("Kirim");
                        chatSendBtn.setBackground(roundedBg(theme.accent(), 12));
                    }
                });
            }
        }).start();
    }

    /* ================= Markdown & Syntax Highlight Ringan ================= */

    private CharSequence renderMarkdown(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] parts = raw.split("```", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (i % 2 == 1) {
                // Blok kode fenced
                int nl = part.indexOf('\n');
                String lang = "";
                String code = part;
                if (nl >= 0) {
                    String first = part.substring(0, nl).trim();
                    if (first.matches("[a-zA-Z0-9_+#-]{1,20}")) {
                        lang = first;
                        code = part.substring(nl + 1);
                    }
                }
                code = code.replaceFirst("\n$", "");
                int start = out.length();
                if (!lang.isEmpty()) {
                    String hdr = "  " + lang.toUpperCase() + "\n";
                    out.append(hdr);
                    int hs = start;
                    int he = out.length();
                    out.setSpan(new ForegroundColorSpan(Color.parseColor("#8AB4F8")), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new RelativeSizeSpan(0.78f), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new StyleSpan(Typeface.BOLD), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                int cs = out.length();
                out.append(code);
                int ce = out.length();
                out.setSpan(new TypefaceSpan("monospace"), cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(0.88f), cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(Color.parseColor("#11131A")), start, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.parseColor("#E6EDF3")), cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                highlightCode(out, cs, ce, code);
                out.append("\n");
            } else {
                appendMarkdownText(out, part);
            }
        }
        return out;
    }

    private void appendMarkdownText(SpannableStringBuilder out, String text) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineStart = out.length();
            if (line.startsWith("### ")) {
                out.append(line.substring(4));
                int end = out.length();
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.06f), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.parseColor("#C5D8FF")), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (line.startsWith("## ")) {
                out.append(line.substring(3));
                int end = out.length();
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.14f), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.parseColor("#A8C7FA")), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (line.startsWith("# ")) {
                out.append(line.substring(2));
                int end = out.length();
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.22f), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.parseColor("#8AB4F8")), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (line.trim().startsWith("|") && line.trim().endsWith("|")) {
                out.append(line);
                int end = out.length();
                out.setSpan(new TypefaceSpan("monospace"), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(0.84f), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(Color.parseColor("#181C26")), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(line.contains("---") ? Color.parseColor("#5C6B8A") : Color.parseColor("#DCE6F5")), lineStart, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                appendInlineMarkdown(out, line);
            }
            if (i < lines.length - 1) out.append("\n");
        }
    }

    private void appendInlineMarkdown(SpannableStringBuilder out, String line) {
        Pattern p = Pattern.compile("(`[^`]+`|\\*\\*[^*]+\\*\\*)");
        Matcher m = p.matcher(line);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) out.append(line.substring(last, m.start()));
            String tok = m.group(1);
            int s = out.length();
            if (tok.startsWith("`") && tok.endsWith("`")) {
                out.append(tok.substring(1, tok.length() - 1));
                int e = out.length();
                out.setSpan(new TypefaceSpan("monospace"), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(0.9f), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.parseColor("#F5B971")), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(Color.parseColor("#1D2230")), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (tok.startsWith("**") && tok.endsWith("**")) {
                out.append(tok.substring(2, tok.length() - 2));
                int e = out.length();
                out.setSpan(new StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(Color.WHITE), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            last = m.end();
        }
        if (last < line.length()) out.append(line.substring(last));
    }

    private void highlightCode(SpannableStringBuilder out, int base, int limit, String code) {
        // Keyword umum (Java/Kotlin/Python/JS/Bash/C)
        applySpan(out, base, limit, code,
                "\b(public|private|protected|class|interface|extends|implements|return|if|else|for|while|switch|case|break|continue|new|try|catch|finally|throw|throws|void|int|long|boolean|double|float|String|var|val|fun|def|import|from|export|const|let|function|async|await|echo|cd|ls|grep|sed|awk|python3?|bash|sh|true|false|null|None|self|this)\b",
                Color.parseColor("#FF7B72"));
        // Angka
        applySpan(out, base, limit, code, "\\b\\d+(?:\\.\\d+)?\\b", Color.parseColor("#79C0FF"));
        // String kutip ganda & tunggal
        applySpan(out, base, limit, code, "\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'", Color.parseColor("#A5D6FF"));
        // Komentar // dan #
        applySpan(out, base, limit, code, "(//[^\n]*|#[^\n]*)", Color.parseColor("#8B949E"));
    }

    private void applySpan(SpannableStringBuilder out, int base, int limit, String code, String regex, int color) {
        Matcher m = Pattern.compile(regex).matcher(code);
        while (m.find()) {
            int s = base + m.start();
            int e = base + m.end();
            if (e <= limit && s < e) {
                out.setSpan(new ForegroundColorSpan(color), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    private void showChatTyping() {
        handler.post(() -> {
            hideChatTypingNow();
            if (chatList == null) return;
            chatTypingRow = new LinearLayout(this);
            chatTypingRow.setOrientation(LinearLayout.HORIZONTAL);
            chatTypingRow.setGravity(Gravity.START);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.bottomMargin = dp(8);

            chatTypingTv = new TextView(this);
            chatTypingTv.setText("Memproses AI & MCP .");
            chatTypingTv.setTextSize(13f);
            chatTypingTv.setTextColor(Color.parseColor("#8AB4F8"));
            chatTypingTv.setPadding(dp(12), dp(9), dp(14), dp(9));
            chatTypingTv.setBackground(roundedBg(theme.cardBg(), 14));

            chatTypingRow.addView(chatTypingTv, new LinearLayout.LayoutParams(-2, -2));
            chatList.addView(chatTypingRow, rlp);
            updateJumpButton();
            chatTypingTick = 0;
            handler.removeCallbacks(chatTypingTask);
            handler.postDelayed(chatTypingTask, 450);
            startChatStatusPoller();
            scrollChatToBottom();
        });
    }

    private void hideChatTyping() {
        handler.post(this::hideChatTypingNow);
    }

    private void hideChatTypingNow() {
        handler.removeCallbacks(chatTypingTask);
        if (chatTypingRow != null && chatList != null) {
            chatList.removeView(chatTypingRow);
        }
        chatTypingRow = null;
        chatTypingTv = null;
    }

    private void saveChatHistory() {
        try {
            JSONArray arr = new JSONArray();
            int start = Math.max(0, chatHistory.size() - 60);
            for (int i = start; i < chatHistory.size(); i++) {
                String[] item = chatHistory.get(i);
                JSONObject o = new JSONObject();
                o.put("role", item[0]);
                o.put("content", item[1]);
                arr.put(o);
            }
            Util.prefs(this).edit().putString("mcp_chat_history", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    private void saveChatMessageDb(String role, String content, String maybeTitle) {
        try {
            if (chatDb == null) chatDb = new ChatDbHelper(this);
            if (currentSessionId <= 0) {
                currentSessionId = chatDb.createSession(maybeTitle != null ? maybeTitle : "Sesi Baru");
                Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
            }
            chatDb.addMessage(currentSessionId, role, content);
            if (maybeTitle != null) chatDb.touchSession(currentSessionId, maybeTitle);
        } catch (Exception ignored) {}
    }

    private String formatSessionTime(long ts) {
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("dd MMM, HH:mm", java.util.Locale.getDefault());
            java.text.SimpleDateFormat day = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault());
            java.util.Date d = new java.util.Date(ts);
            if (day.format(d).equals(day.format(new java.util.Date()))) {
                return "Hari ini " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(d);
            }
            return fmt.format(d);
        } catch (Exception e) {
            return "";
        }
    }

    private void showSessionPicker() {
        if (chatBusy) {
            Toast.makeText(this, "Tunggu atau tekan Stop dulu.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (chatDb == null) chatDb = new ChatDbHelper(this);
        final List<String[]> sessions = chatDb.listSessions();

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(strokeBg(Color.parseColor("#111113"), theme.divider(), 18));
        root.setPadding(dp(16), dp(16), dp(16), dp(14));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(12));

        TextView title = new TextView(this);
        title.setText("Riwayat Sesi (" + sessions.size() + ")");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView btnClose = new TextView(this);
        btnClose.setText("Tutup");
        btnClose.setTextColor(theme.textSub());
        btnClose.setTextSize(13f);
        btnClose.setPadding(dp(10), dp(6), dp(10), dp(6));
        btnClose.setOnClickListener(v -> dialog.dismiss());
        header.addView(btnClose);
        root.addView(header);

        // Daftar sesi dalam ScrollView
        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        if (sessions.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Belum ada sesi tersimpan.");
            empty.setTextColor(theme.textSub());
            empty.setTextSize(13.5f);
            empty.setPadding(dp(4), dp(12), dp(4), dp(12));
            list.addView(empty);
        } else {
            for (int i = 0; i < sessions.size(); i++) {
                final String[] sess = sessions.get(i);
                final long sid = Long.parseLong(sess[0]);
                final String stitle = sess[1];
                final long sts = sess.length > 2 ? Long.parseLong(sess[2]) : System.currentTimeMillis();
                final int scount = sess.length > 3 ? Integer.parseInt(sess[3]) : 0;
                final boolean isActive = (sid == currentSessionId);

                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(12), dp(10), dp(10), dp(10));
                GradientDrawable bg = roundedBg(isActive ? Color.parseColor("#27272A") : Color.parseColor("#18181B"), 12);
                if (isActive) bg.setStroke(Math.max(1, dp(1)), theme.accent());
                card.setBackground(bg);

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                info.setOnClickListener(v -> {
                    switchToSession(sid);
                    dialog.dismiss();
                });

                LinearLayout titleRow = new LinearLayout(this);
                titleRow.setOrientation(LinearLayout.HORIZONTAL);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);

                TextView tvName = new TextView(this);
                tvName.setText(stitle);
                tvName.setTextColor(Color.WHITE);
                tvName.setTextSize(14f);
                tvName.setTypeface(null, isActive ? Typeface.BOLD : Typeface.NORMAL);
                tvName.setSingleLine(true);
                tvName.setEllipsize(android.text.TextUtils.TruncateAt.END);
                titleRow.addView(tvName, new LinearLayout.LayoutParams(0, -2, 1f));

                if (isActive) {
                    TextView badge = new TextView(this);
                    badge.setText("Aktif");
                    badge.setTextSize(10f);
                    badge.setTypeface(null, Typeface.BOLD);
                    badge.setTextColor(0xFF0A0A0B);
                    badge.setBackground(roundedBg(theme.accent(), 6));
                    badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
                    blp.leftMargin = dp(6);
                    titleRow.addView(badge, blp);
                }
                info.addView(titleRow);

                TextView tvMeta = new TextView(this);
                String meta = scount + " pesan  •  " + formatSessionTime(sts);
                tvMeta.setText(meta);
                tvMeta.setTextColor(theme.textSub());
                tvMeta.setTextSize(11.5f);
                tvMeta.setPadding(0, dp(3), 0, 0);
                info.addView(tvMeta);

                card.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

                TextView btnDel = new TextView(this);
                btnDel.setText("Hapus");
                btnDel.setTextSize(11f);
                btnDel.setTypeface(null, Typeface.BOLD);
                btnDel.setTextColor(Color.parseColor("#FF7B72"));
                btnDel.setPadding(dp(10), dp(6), dp(8), dp(6));
                btnDel.setOnClickListener(v -> {
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("Hapus sesi ini?")
                        .setMessage("Obrolan \"" + stitle + "\" akan dihapus permanen.")
                        .setPositiveButton("Hapus", (d, w) -> {
                            chatDb.deleteSession(sid);
                            List<String[]> left = chatDb.listSessions();
                            if (sid == currentSessionId) {
                                if (!left.isEmpty()) {
                                    switchToSession(Long.parseLong(left.get(0)[0]));
                                } else {
                                    currentSessionId = chatDb.createSession("Sesi Baru");
                                    Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
                                    chatHistory.clear();
                                    if (chatList != null) chatList.removeAllViews();
                                    addChatBubble("system", "Sesi dihapus. Sesi baru dibuat.");
                                }
                            }
                            dialog.dismiss();
                            showSessionPicker();
                        })
                        .setNegativeButton("Batal", null)
                        .show();
                });
                card.addView(btnDel);

                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
                clp.bottomMargin = dp(8);
                list.addView(card, clp);
            }
        }
        sv.addView(list);
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.48f);
        root.addView(sv, new LinearLayout.LayoutParams(-1, Math.min(maxH, dp(360))));

        // Tombol utama bawah: + Sesi Baru
        android.widget.Button btnNewSess = new android.widget.Button(this);
        btnNewSess.setText("+ Sesi Baru");
        btnNewSess.setAllCaps(false);
        btnNewSess.setTextColor(0xFF0A0A0B);
        btnNewSess.setTextSize(14f);
        btnNewSess.setTypeface(null, Typeface.BOLD);
        btnNewSess.setBackground(roundedBg(theme.accent(), 12));
        btnNewSess.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
        nlp.topMargin = dp(10);
        btnNewSess.setOnClickListener(v -> {
            currentSessionId = chatDb.createSession("Sesi Baru");
            Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
            chatHistory.clear();
            if (chatList != null) chatList.removeAllViews();
            addChatBubble("system", "Sesi baru dibuat.");
            dialog.dismiss();
        });
        root.addView(btnNewSess, nlp);

        dialog.setContentView(root);
        if (dialog.getWindow() != null) {
            int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.90f);
            dialog.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void switchToSession(long sessionId) {
        if (chatDb == null) chatDb = new ChatDbHelper(this);
        currentSessionId = sessionId;
        Util.prefs(this).edit().putLong("mcp_active_session_id", sessionId).apply();
        chatHistory.clear();
        if (chatList != null) chatList.removeAllViews();
        List<String[]> msgs = chatDb.getMessages(sessionId);
        for (String[] m : msgs) {
            chatHistory.add(m);
            addChatBubble(m[0], m[1]);
        }
        if (msgs.isEmpty()) {
            addChatBubble("system", "Sesi kosong. Mulai ketik pesan di bawah.");
        }
    }

    private void loadChatHistory() {
        try {
            if (chatDb == null) chatDb = new ChatDbHelper(this);
            long savedId = Util.prefs(this).getLong("mcp_active_session_id", -1);
            List<String[]> sessions = chatDb.listSessions();
            if (savedId > 0) {
                boolean exists = false;
                for (String[] sess : sessions) {
                    if (Long.parseLong(sess[0]) == savedId) { exists = true; break; }
                }
                if (exists) {
                    switchToSession(savedId);
                    return;
                }
            }
            if (!sessions.isEmpty()) {
                switchToSession(Long.parseLong(sessions.get(0)[0]));
                return;
            }
            // Migrasi otomatis dari SharedPreferences lama (mcp_chat_history) jika ada
            String oldRaw = Util.prefs(this).getString("mcp_chat_history", "");
            if (oldRaw != null && !oldRaw.isEmpty()) {
                JSONArray arr = new JSONArray(oldRaw);
                if (arr.length() > 0) {
                    currentSessionId = chatDb.createSession("Sesi Sebelumnya");
                    Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        String role = o.optString("role", "user");
                        String content = o.optString("content", "");
                        if (!content.isEmpty()) {
                            chatDb.addMessage(currentSessionId, role, content);
                            chatHistory.add(new String[]{role, content});
                            addChatBubble(role, content);
                        }
                    }
                    return;
                }
            }
            currentSessionId = chatDb.createSession("Sesi Utama");
            Util.prefs(this).edit().putLong("mcp_active_session_id", currentSessionId).apply();
        } catch (Exception ignored) {}
    }

    private void _unused_old_load() {
        try {
            String raw = Util.prefs(this).getString("mcp_chat_history", "");
            if (raw == null || raw.isEmpty()) return;
            JSONArray arr = new JSONArray(raw);
            chatHistory.clear();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String role = o.optString("role", "user");
                String content = o.optString("content", "");
                if (!content.isEmpty()) {
                    chatHistory.add(new String[]{role, content});
                    addChatBubble(role, content);
                }
            }
        } catch (Exception ignored) {}
    }

    private void startChatStatusPoller() {
        new Thread(() -> {
            android.content.SharedPreferences sp = Util.prefs(this);
            int active = sp.getInt("port_active", 0);
            int port = active > 0 ? active : sp.getInt("port", 8787);
            String healthUrl = "http://127.0.0.1:" + port + "/health";
            while (chatBusy) {
                HttpURLConnection hc = null;
                try {
                    hc = (HttpURLConnection) new URL(healthUrl).openConnection();
                    hc.setConnectTimeout(1500);
                    hc.setReadTimeout(1500);
                    if (hc.getResponseCode() == 200) {
                        BufferedReader r = new BufferedReader(new InputStreamReader(hc.getInputStream(), "UTF-8"));
                        StringBuilder sb = new StringBuilder();
                        String ln;
                        while ((ln = r.readLine()) != null) sb.append(ln);
                        r.close();
                        JSONObject jo = new JSONObject(sb.toString());
                        chatLiveStatus = jo.optString("current_tool", "");
                    }
                } catch (Exception ignored) {
                } finally {
                    if (hc != null) hc.disconnect();
                }
                try { Thread.sleep(800); } catch (InterruptedException e) { break; }
            }
        }).start();
    }
}
