package com.hiweny.geminiagent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;


public class ApiService extends Service {

    public static final String ACTION_START = "com.hiweny.geminiagent.START";
    public static final String ACTION_STOP = "com.hiweny.geminiagent.STOP";
    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "geminiagent";

    public static volatile boolean serviceRunning = false;
    private static volatile ApiService sInstance;
    
    public static ApiService instance() { return sInstance; }
    public static volatile long lastPingOk = 0L;
    private static volatile String sState = "Belum berjalan";

    private HttpBridgeServer server;
    private PowerManager.WakeLock wakeLock;
    private McpRegistry mcpRegistry;
    private final ExecutorService chatExec = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "geminiagent-chat");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService pingExec = Executors.newScheduledThreadPool(2);
    private final Handler watchdog = new Handler(Looper.getMainLooper());
    private static final AtomicInteger inflight = new AtomicInteger(0);
    public static volatile String currentTool = "";
    private static final AtomicInteger totalCalls = new AtomicInteger(0);
    private static final AtomicInteger okCalls = new AtomicInteger(0);
    private static volatile String lastCallInfo = "—";
    private static volatile boolean lastProbeLoggedIn = false, lastProbeReady = false;


    private static final Object ctxLock = new Object();
    private static volatile long sSessionTokens = 0L;
    private static volatile String sTrackedSessionId = "";
    private static volatile String sContextInfo = "—";
    private static final long DEFAULT_CONTEXT_TOKENS = 1000000L;
    
    private static volatile java.util.Set<String> sLastToolNames = java.util.Collections.emptySet();
    private static final int DEFAULT_THRESHOLD_PCT = 70;

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, ApiService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, ApiService.class));
    }

    public static String state() { return sState; }
    public static String isLoggedInText() { return lastProbeLoggedIn ? "Sudah masuk" : "Belum masuk (silakan masuk di halaman Obrolan)"; }
    public static String totalCallsText() { return totalCalls.get() + " panggilan (berhasil " + okCalls.get() + ")"; }
    public static String lastCallText() { return lastCallInfo; }
    public static String mcpStatusText() {
        ApiService s = sInstance;
        if (s == null || s.mcpRegistry == null) return "Layanan belum berjalan";
        if (!McpConfig.isEnabled(s)) return "Nonaktif";
        int servers = McpConfig.enabledServers(s).size();
        int tools = s.mcpRegistry.tools().size();
        return servers + " server · " + tools + " alat";
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        serviceRunning = true;
        try {
            SharedPreferences _sp0 = Util.prefs(this);
            if (!_sp0.contains("api_key")) _sp0.edit().putString("api_key", "sk-geminiagent").apply();
        } catch (Throwable ignored) {}
        mcpRegistry = new McpRegistry(this);
        BionicEnvContainer.init(this);
        createChannel();
        startForegroundCompat();
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GeminiAgent::svc");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(24 * 60 * 60 * 1000L);
        } catch (Throwable ignored) {}
        KeepAlive.scheduleHeartbeat(this);


        String bridgeJs = WebHost.loadBridgeJs(this);
        WebHost.ensure(this, bridgeJs);

        startHttp();
        startWatchdog();
        KeepAliveJobService.schedule(this);
        maybeShowFloatingBall();
        updateNotification();
        Util.log("ApiService dimulai");
    }

    private void startHttp() {
        final int port = port();
        try {
            server = new HttpBridgeServer(port, this::route);
            server.start();
            Util.prefs(this).edit().putInt("port_active", port).apply();
        } catch (Exception e) {
            Util.log("Gagal memulai HTTP (port " + port + "): " + e.getMessage());

            for (int p = port + 1; p < port + 20; p++) {
                try {
                    server = new HttpBridgeServer(p, this::route);
                    server.start();
                    Util.prefs(this).edit().putInt("port_active", p).apply();
                    Util.log("Menggunakan port " + p);
                    break;
                } catch (Exception ignored) {}
            }
        }
        lastPingOk = System.currentTimeMillis();
    }

    /** Mulai ulang server HTTP dengan port konfigurasi terbaru tanpa mematikan layanan. */
    public synchronized void restartHttp() {
        try {
            if (server != null) { server.stop(); server = null; }
        } catch (Exception ignored) {}
        Util.prefs(this).edit().remove("port_active").apply();
        startHttp();
        updateNotification();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            Util.prefs(this).edit().putBoolean("service_enabled", false).apply();
            KeepAliveJobService.cancel(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        Util.prefs(this).edit().putBoolean("service_enabled", true).apply();
        KeepAlive.scheduleHeartbeat(this);
        return START_STICKY;
    }

    private final Runnable watchdogTask = new Runnable() {
        @Override public void run() {
            try {
                if (server == null) startHttp();
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(24 * 60 * 60 * 1000L);
                if (WebHost.get() == null) {
                    WebHost.ensure(ApiService.this, WebHost.loadBridgeJs(ApiService.this));
                } else {
                    GeminiController.get().injectBridge();
                }
                updateNotification();
                sState = WebHost.isReady() ? (lastProbeLoggedIn ? "Berjalan (siap)" : "Berjalan (menunggu login)") : "Berjalan (halaman memuat)";
                lastPingOk = System.currentTimeMillis();
            } catch (Exception e) {
                Util.log("Galat watchdog: " + e.getMessage());
            }
            watchdog.postDelayed(this, 60000L);
        }
    };

    private void startWatchdog() { watchdog.removeCallbacks(watchdogTask); watchdog.postDelayed(watchdogTask, 60000L); }

    @Override public void onTaskRemoved(Intent rootIntent) {
        KeepAlive.scheduleServiceRestart(this, 1000L);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        boolean intentional = !Util.prefs(this).getBoolean("service_enabled", false);
        if (sInstance == this) sInstance = null;
        serviceRunning = false;
        sState = "Dihentikan";
        watchdog.removeCallbacks(watchdogTask);
        hideFloatingBall();
        if (server != null) { server.stop(); server = null; }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        chatExec.shutdownNow();
        pingExec.shutdownNow();
        if (mcpRegistry != null) { mcpRegistry.close(); mcpRegistry = null; }
        if (intentional) { KeepAlive.cancelHeartbeat(this); WebHost.destroy(); }
        else KeepAlive.scheduleServiceRestart(this, 3000L);
        Util.log("ApiService dihancurkan");
        super.onDestroy();
    }

    

    public static void onBridgeStatus(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String type = o.optString("type");
            if ("probe".equals(type) || "boot".equals(type)) {
                if (o.has("loggedIn")) lastProbeLoggedIn = o.optBoolean("loggedIn");
                if (o.has("ready")) lastProbeReady = o.optBoolean("ready");
            } else if ("session".equals(type)) {
                String sid = o.optString("sessionId", "");
                synchronized (ctxLock) {
                    if (!sid.equals(sTrackedSessionId)) {
                        sTrackedSessionId = sid;
                        sSessionTokens = 0;
                        sContextInfo = "Sesi baru · 0";
                        Util.log("Sesi berganti → hitungan konteks direset" + (sid.isEmpty() ? "" : " (" + shortId(sid) + ")"));
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    

    public static String contextInfoText() { return sContextInfo; }

    
    public static void resetContext() {
        synchronized (ctxLock) {
            sSessionTokens = 0;
            sTrackedSessionId = "";
            sContextInfo = "0 / " + fmtTokens(DEFAULT_CONTEXT_TOKENS);
        }
    }

    private long contextLimitTokens() {
        int v = Util.prefs(this).getInt("context_tokens", (int) DEFAULT_CONTEXT_TOKENS);
        if (v < 8000) v = 8000;
        return v;
    }

    private int newChatThresholdPct() {
        int v = Util.prefs(this).getInt("newchat_threshold", DEFAULT_THRESHOLD_PCT);
        if (v < 10) v = 10;
        if (v > 100) v = 100;
        return v;
    }

    private boolean autoNewChat() { return Util.prefs(this).getBoolean("auto_newchat", true); }

    
    private int maxPromptChars() {
        int v = Util.prefs(this).getInt("max_prompt_chars", 32000);
        // Frontend textarea gemini.google.com membatasi input ke ~32k karakter.
        // Cap di 32000 untuk mencegah toast error "Content is too long. Please shorten it and try again."
        if (v <= 0 || v > 32000) return 32000;
        return v;
    }

    
    private int maxRefImages() {
        return Math.max(0, Util.prefs(this).getInt("max_ref_images", 40));
    }

    
    static boolean lookContextLimit(String err) {
        if (err == null || err.isEmpty()) return false;
        String up = err.toUpperCase(java.util.Locale.ROOT);
        if (up.contains("CONTEXT_LIMIT") || up.contains("CONTENT_TOO_LONG") || up.contains("TOO_LONG") || up.contains("HTTP_413")) return true;
        if (err.contains("\u4e0a\u4e0b\u6587") && (err.contains("\u4e0a\u9650") || err.contains("\u8d85\u51fa") || err.contains("\u8fc7\u957f") || err.contains("\u8fbe\u5230"))) return true;
        if (err.contains("\u957f\u5ea6\u4e0a\u9650") || err.contains("\u8fbe\u5230\u6700\u5927\u957f\u5ea6") || err.contains("\u8f93\u5165\u8fc7\u957f")
                || err.contains("\u5185\u5bb9\u8fc7\u957f") || err.contains("\u6587\u672c\u8fc7\u957f") || err.contains("\u5b57\u6570\u4e0a\u9650")) return true;
        String low = err.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("too long") || low.contains("shorten") || low.contains("too large")) return true;
        if (low.contains("exceed") && (low.contains("context") || low.contains("length")
                || low.contains("limit") || low.contains("maximum") || low.contains("max"))) return true;
        return false;
    }

    
    static boolean lookTooManyRefFiles(String err) {
        if (err == null || err.isEmpty()) return false;
        if (err.contains("\u9644\u4ef6") && (err.contains("\u8fc7\u591a") || err.contains("\u4e0a\u9650") || err.contains("\u8d85\u51fa") || err.contains("\u8d85\u9650"))) return true;
        if (err.contains("\u5f15\u7528\u6587\u4ef6") || err.contains("\u6587\u4ef6\u6570\u91cf")) return true;
        String low = err.toLowerCase(java.util.Locale.ROOT);
        return low.contains("too many ref") || low.contains("ref file");
    }

    
    /**
     * Detects context-limit error messages embedded in the model's content text.
     * Gemini sometimes returns a short apology/refusal instead of an error field
     * when the context window is exceeded.
     *
     * FIX: removed the "thinking present → false" early-return (false-negative:
     * context-limit errors can co-occur with thinking text).
     * FIX: raised cap from 120 to 400 chars (false-negative: real Gemini
     * context-limit messages can exceed 120 chars).
     */
    static boolean lookContextLimitText(String content, String thinking) {
        if (content == null || content.isEmpty()) return false;
        String c = content.trim();
        if (c.length() > 400) return false;
        if (lookContextLimit(c)) return true;
        // CJK: please start a new conversation / please create a new conversation
        if (c.contains("\u8bf7\u5f00\u542f\u65b0\u5bf9\u8bdd") || c.contains("\u8bf7\u65b0\u5efa\u5bf9\u8bdd") || c.contains("\u5f00\u542f\u65b0\u5bf9\u8bdd\u540e")) return true;
        // CJK: context exceeded / input too long (additional patterns)
        if (c.contains("\u4e0a\u4e0b\u6587\u8d85\u51fa") || c.contains("\u4e0a\u4e0b\u6587\u957f\u5ea6")
                || c.contains("\u8f93\u5165\u8fc7\u957f") || c.contains("\u5185\u5bb9\u8fc7\u957f")) return true;
        return false;
    }

    
    private static long estTokens(String s) {
        if (s == null || s.isEmpty()) return 0;
        long cjk = 0, other = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                    || (c >= 0x3040 && c <= 0x30FF) || (c >= 0x3000 && c <= 0x303F)
                    || (c >= 0xFF00 && c <= 0xFFEF)) cjk++;
            else other++;
        }
        return Math.round(cjk * 1.35 + other / 4.0);
    }

    private static String fmtTokens(long t) {
        if (t >= 10000) return String.format(java.util.Locale.getDefault(), "%.1f rb", t / 10000.0);
        return String.valueOf(t);
    }

    private static String shortId(String sid) {
        if (sid == null || sid.isEmpty()) return "";
        return sid.length() <= 8 ? sid : sid.substring(0, 8);
    }

    
    private void afterReply(JSONObject r, String promptText) {
        try {
            long promptTok = estTokens(promptText);
            String sid = r == null ? "" : r.optString("sessionId", "");
            long replyTok = r == null ? 0 : (estTokens(r.optString("content", "")) + estTokens(r.optString("thinking", "")));
            long used, limit;
            int pct;
            boolean rotate = false;
            synchronized (ctxLock) {
                if (!sid.isEmpty() && !sid.equals(sTrackedSessionId)) { sTrackedSessionId = sid; sSessionTokens = 0; }
                sSessionTokens += promptTok + replyTok;
                used = sSessionTokens;
                limit = contextLimitTokens();
                pct = newChatThresholdPct();
                long threshold = limit * pct / 100;
                if (autoNewChat() && threshold > 0 && used >= threshold && inflight.get() <= 1) {
                    rotate = true;
                    sSessionTokens = 0;
                    sTrackedSessionId = "";
                }
                sContextInfo = fmtTokens(used) + " / " + fmtTokens(limit) + "(" + (limit > 0 ? used * 100 / limit : 0) + "%)";
            }
            Util.log("Konteks sesi ≈ " + used + " token / " + limit + " (ambang " + pct + "%)" + (rotate ? " → percakapan baru otomatis" : ""));
            if (rotate) rotateSession();
            updateNotification();
        } catch (Exception ignored) {}
    }

    
    private void rotateSession() {
        chatExec.submit(() -> {
            try {
                JSONObject n = GeminiController.get().newChat();
                Util.log("Percakapan baru otomatis: " + (n.optBoolean("ok") ? "berhasil" : "gagal(" + n.optString("error") + ")"));
            } catch (Exception e) {
                Util.log("Galat percakapan baru otomatis: " + e.getMessage());
            }
            updateNotification();
        });
    }

    

    private void route(HttpBridgeServer.Request req, HttpBridgeServer.Response res) throws Exception {
        String p = req.path;
        lastPingOk = System.currentTimeMillis();
        if ("/".equals(p) || "/health".equals(p) || "/v1".equals(p) || "/v1/".equals(p)) { health(res); return; }
        if ("/mcp".equals(p)) { handleMcp(req, res); return; }
        if ("/v1/models".equals(p) || "/models".equals(p)) {
            if (!auth(req, res)) return;
            res.sendJson(OpenAiAdapter.modelsList().toString());
            return;
        }
        if ("/v1/chat/completions".equals(p) || "/chat/completions".equals(p) || "/v1/completions".equals(p)) {
            if (!auth(req, res)) return;
            if (!"POST".equals(req.method)) { res.sendJson(405, errJson("Method not allowed", "invalid_request_error")); return; }
            handleChat(req, res);
            return;
        }
        res.sendJson(404, errJson("Not found: " + p, "invalid_request_error"));
    }

    private void health(HttpBridgeServer.Response res) throws Exception {
        JSONObject o = new JSONObject();
        o.put("status", "ok");
        o.put("service", "gemini-web-agent");
        try {
            String _k = apiKey();
            o.put("api_key_len", _k == null ? 0 : _k.length());
            o.put("api_key_md5", Util.md5(_k == null ? "" : _k).substring(0, 8));
        } catch (Throwable ignored) {}
        o.put("running", serviceRunning);
        o.put("page_ready", WebHost.isReady());
        o.put("bridge_attached", GeminiController.get().isAttached());
        o.put("logged_in", lastProbeLoggedIn);
        o.put("inflight", inflight.get());
        o.put("current_tool", currentTool == null ? "" : currentTool);
        o.put("total_calls", totalCalls.get());
        o.put("ok_calls", okCalls.get());
        if (mcpRegistry != null) {
            o.put("mcp_enabled", McpConfig.isEnabled(this));
            o.put("mcp_servers", McpConfig.enabledServers(this).size());
            o.put("mcp_tools", mcpRegistry.tools().size());
        }
        o.put("endpoint", "http://127.0.0.1:" + port() + "/v1");
        o.put("mcp_endpoint", "http://127.0.0.1:" + port() + "/mcp");
        res.sendJson(o.toString());
    }

    private boolean auth(HttpBridgeServer.Request req, HttpBridgeServer.Response res) throws Exception {
        String key = apiKey();
        if (key == null || key.isEmpty()) return true;
        String got = req.bearer();
        if (key.equals(got)) return true;
        String alt = req.header("x-api-key");
        if (alt != null && key.equals(alt.trim())) return true;
        res.sendJson(401, errJson("Incorrect API key provided.", "invalid_request_error"));
        return false;
    }

    private final McpServer mcpServer = new McpServer();

    /**
     * In-app MCP (Model Context Protocol) endpoint.
     * External MCP clients (Claude Desktop, VS Code, Termux, ...) can
     * discover and call the six geminiagent_* tools over plain JSON-RPC 2.0.
     *
     *   POST http://127.0.0.1:{port}/mcp
     *   { "jsonrpc":"2.0", "id":1, "method":"tools/list", "params":{} }
     */
    private void handleMcp(HttpBridgeServer.Request req, HttpBridgeServer.Response res) throws Exception {
        if (!auth(req, res)) return;
        if (!"POST".equals(req.method)) {
            res.sendJson(405, errJson("Method not allowed: use POST with JSON-RPC body", "invalid_request_error"));
            return;
        }
        String raw = req.body == null ? "" : req.body;
        String out = mcpServer.handle(raw);
        if (out == null) {
            // notification – no response body expected
            res.sendJson(200, "{}");
        } else {
            res.sendJson(200, out);
        }
    }

    

    private void handleChat(final HttpBridgeServer.Request req, final HttpBridgeServer.Response res) {
        JSONObject body;
        try { body = new JSONObject(req.body == null ? "{}" : req.body); }
        catch (Exception e) { try { res.sendJson(400, errJson("Invalid JSON body", "invalid_request_error")); } catch (Exception ignored) {} return; }

        if (!GeminiController.get().isAttached()) {
            try { res.sendJson(503, errJson("Jembatan web belum siap: biarkan App berjalan dan masuk ke situs Gemini di halaman Obrolan.", "server_error")); } catch (Exception ignored) {}
            return;
        }

        final String model = body.optString("model", "gemini");
        final boolean stream = body.optBoolean("stream", false);
        final boolean stateless = Util.prefs(this).getBoolean("stateless", true);

        final List<McpRegistry.ToolEntry> mcpTools = mergeMcpTools(body);

        final PromptBuilder.Result pb;
        try { pb = PromptBuilder.build(body, stateless, maxPromptChars(), maxRefImages()); }
        catch (Exception e) { try { res.sendJson(400, errJson("Bad request: " + e.getMessage(), "invalid_request_error")); } catch (Exception ignored) {} return; }


        if (pb.truncated) Util.log("Prompt terlalu panjang, dipotong di tengah: sekitar " + pb.omittedChars + " karakter dihilangkan (instruksi sistem dan percakapan terbaru dipertahankan)");
        if (pb.omittedImages > 0) Util.log("Lampiran gambar melebihi batas, melewati " + pb.omittedImages + " gambar paling awal (kali ini membawa " + pb.attachments.size() + " gambar)");

        if (!pb.toolNames.isEmpty()) sLastToolNames = new java.util.LinkedHashSet<>(pb.toolNames);
        final java.util.Set<String> toolNames = pb.toolNames.isEmpty() ? sLastToolNames : new java.util.LinkedHashSet<>(pb.toolNames);

        final JSONArray toolDefs = body.optJSONArray("tools");

        if (pb.text.trim().isEmpty() && pb.attachments.isEmpty()) {
            try { res.sendJson(400, errJson("messages kosong", "invalid_request_error")); } catch (Exception ignored) {}
            return;
        }


        String thinking = Util.prefs(this).getString("thinking_mode", "on");
        String search = Util.prefs(this).getString("search_mode", "off");
        String re = body.optString("reasoning_effort", "");
        if ("none".equalsIgnoreCase(re)) thinking = "off";
        else if (!re.isEmpty()) thinking = "on";
        else if (model.toLowerCase().contains("reasoner") || model.toLowerCase().contains("think")) thinking = "on";
        GeminiController.get().configure(thinking, search);

        inflight.incrementAndGet();
        totalCalls.incrementAndGet();
        final long t0 = System.currentTimeMillis();
        updateNotification();

        final java.util.concurrent.atomic.AtomicBoolean _done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.Future<?>[] _futRef = new java.util.concurrent.Future<?>[1];
        int hardSec = Math.max(120, Util.prefs(this).getInt("mcp_total_timeout", 1800) + 300);
        final java.util.concurrent.ScheduledFuture<?> _hard = pingExec.schedule(() -> {
            if (_done.compareAndSet(false, true)) {
                Util.log("Batas keras " + hardSec + "s tercapai → batalkan permintaan");
                try { GeminiController.get().abortAll("DEADLINE"); } catch (Throwable ignored) {}
                try { if (_futRef[0] != null) _futRef[0].cancel(true); } catch (Throwable ignored) {}
                inflight.decrementAndGet();
                updateNotification();
            }
        }, hardSec, java.util.concurrent.TimeUnit.SECONDS);

        _futRef[0] = chatExec.submit(() -> {
            try {

                for (PromptBuilder.Attachment a : pb.attachments) {
                    JSONObject r = GeminiController.get().attachFile(a.name, a.mime, a.base64, 150);
                    if (!r.optBoolean("ok")) Util.log("Gagal melampirkan berkas: " + a.name + " " + r.optString("error"));
                }
                PromptBuilder.Result curPb = pb;
                java.util.Set<String> curToolNames = toolNames;
                JSONArray curToolDefs = toolDefs;

                boolean mcpOn = mcpRegistry != null && McpConfig.isEnabled(ApiService.this);
                if (mcpOn && mcpRegistry.tools().isEmpty()) {
                    try { mcpRegistry.ensureTools(true); }
                    catch (Exception e) { Util.log("Refresh MCP paksa gagal: " + e.getMessage()); }
                }
                if (mcpOn) {
                    List<McpRegistry.ToolEntry> extra = mergeMcpTools(body);
                    JSONArray nowTools = body.optJSONArray("tools");
                    if ((extra != null && !extra.isEmpty()) || nowTools != toolDefs) {
                        curToolDefs = nowTools;
                        try {
                            curPb = PromptBuilder.build(body, stateless, maxPromptChars(), maxRefImages());
                        } catch (Exception e) {
                            Util.log("Rebuild prompt MCP gagal: " + e.getMessage());
                            curPb = pb;
                        }
                        if (!curPb.toolNames.isEmpty()) {
                            sLastToolNames = new java.util.LinkedHashSet<>(curPb.toolNames);
                        }
                        curToolNames = curPb.toolNames.isEmpty()
                                ? sLastToolNames
                                : new java.util.LinkedHashSet<>(curPb.toolNames);
                    }
                }

                boolean inApp = "inapp_mcp".equals(body.optString("client", ""));
                boolean clientSentTools = toolDefs != null && toolDefs.length() > 0;
                boolean hasActiveMcp = mcpOn && (!curPb.toolNames.isEmpty() || !mcpRegistry.tools().isEmpty());
                boolean autoExec = McpConfig.autoExecute(ApiService.this) || (inApp && hasActiveMcp);
                if (hasActiveMcp && autoExec) {
                    runMcp(model, curPb, body, stateless, stream, res, curToolNames, curToolDefs,
                            mcpRegistry.tools(), !clientSentTools);
                } else if (stream) {
                    runStream(model, curPb, res, curToolNames, curToolDefs);
                } else {
                    runBlocking(model, curPb, res, curToolNames, curToolDefs);
                }
                long cost = System.currentTimeMillis() - t0;
                okCalls.incrementAndGet();
                lastCallInfo = "Berhasil · " + (cost / 1000.0) + "s · " + (pb.attachments.size() > 0 ? pb.attachments.size() + " lampiran · " : "");
            } catch (Exception e) {
                Util.log("Galat pemrosesan chat: " + e.getMessage());
                lastCallInfo = "Galat: " + e.getMessage();
                try { res.sendJson(500, errJson(e.getMessage(), "server_error")); } catch (Exception ignored) {}
            } finally {
                if (!stream) { try { res.close(); } catch (Exception ignored) {} }
                try { _hard.cancel(false); } catch (Throwable ignored) {}
                if (_done.compareAndSet(false, true)) {
                    inflight.decrementAndGet();
                    updateNotification();
                }
            }
        });
    }

    /**
     * Menggabungkan alat dari server MCP ke daftar tools permintaan.
     * Nama alat MCP sudah diberi awalan {@code mcp_} sehingga tidak bentrok.
     */
    private List<McpRegistry.ToolEntry> mergeMcpTools(JSONObject body) {
        if (mcpRegistry == null || !McpConfig.isEnabled(this)) return Collections.emptyList();
        List<McpRegistry.ToolEntry> available;
        try {
            available = mcpRegistry.ensureTools(false);
        } catch (Exception e) {
            Util.log("MCP tidak tersedia: " + e.getMessage());
            return Collections.emptyList();
        }
        if (available.isEmpty()) return Collections.emptyList();

        JSONArray tools = body.optJSONArray("tools");
        if (tools == null) {
            tools = new JSONArray();
            try { body.put("tools", tools); } catch (Exception ignored) {}
        }

        Set<String> existing = new LinkedHashSet<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String n = (fn != null ? fn.optString("name", "") : t.optString("name", "")).trim();
            if (!n.isEmpty()) existing.add(n);
        }

        List<McpRegistry.ToolEntry> added = new ArrayList<>();
        for (McpRegistry.ToolEntry entry : available) {
            if (entry == null || entry.qualifiedName == null || existing.contains(entry.qualifiedName)) continue;
            try {
                JSONObject schema = entry.def.inputSchema;
                if (schema == null || schema.length() == 0) {
                    schema = new JSONObject();
                    schema.put("type", "object");
                    schema.put("properties", new JSONObject());
                }
                JSONObject fn = new JSONObject();
                fn.put("name", entry.qualifiedName);
                String desc = entry.def.description == null ? "" : entry.def.description.trim();
                if (desc.length() > 900) desc = desc.substring(0, 900) + "...";
                fn.put("description", desc.isEmpty()
                        ? "Alat MCP dari " + entry.server.displayName()
                        : desc + "\n(MCP: " + entry.server.displayName() + ")");
                fn.put("parameters", schema);
                JSONObject tool = new JSONObject();
                tool.put("type", "function");
                tool.put("function", fn);
                tools.put(tool);
                existing.add(entry.qualifiedName);
                added.add(entry);
            } catch (Exception e) {
                Util.log("Gagal menambahkan alat MCP " + entry.qualifiedName + ": " + e.getMessage());
            }
        }
        return added;
    }

    private static String stripMarkdownFence(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.startsWith("```") && t.endsWith("```")) {
            int firstNl = t.indexOf('\n');
            if (firstNl != -1) {
                String inner = t.substring(firstNl + 1, t.length() - 3).trim();
                if ((inner.startsWith("{") && inner.endsWith("}"))
                        || (inner.startsWith("[") && inner.endsWith("]"))) {
                    return inner;
                }
            }
        }
        return s;
    }

    private void runBlocking(String model, PromptBuilder.Result pb, HttpBridgeServer.Response res,
                             java.util.Set<String> toolNames, JSONArray toolDefs) throws Exception {
        int timeout = Util.prefs(this).getInt("timeout", 600);
        JSONObject r = GeminiController.get().sendPrompt(pb.text, null, timeout);
        String thinking = r.optString("thinking");
        String content = r.optString("content");


        String err0 = r.optString("error", "");
        boolean hitLimit = lookContextLimit(err0) || lookContextLimitText(content, thinking);
        boolean hitRef = lookTooManyRefFiles(err0);
        if (hitLimit || hitRef) {
            Util.log((hitRef ? "Batas jumlah lampiran tercapai" : "Batas konteks tercapai") + " → buat percakapan baru dan coba lagi (" + (err0.isEmpty() ? content : err0) + ")");
            JSONObject nc = GeminiController.get().newChat();
            if (nc.optBoolean("ok")) { try { Thread.sleep(500); } catch (InterruptedException ignored) {} }
            r = GeminiController.get().sendPrompt(pb.text, null, timeout);
            thinking = r.optString("thinking");
            content = r.optString("content");
        }

        content = stripMarkdownFence(content);

        if (content.isEmpty() && thinking.isEmpty()) {
            String err = r.optString("error", "EMPTY");
            res.sendJson(502, errJson("Gemini tidak mengembalikan konten: " + err, "server_error"));
            lastCallInfo = "Gagal: " + err;
            return;
        }
        OpenAiAdapter.ChatResult cr = OpenAiAdapter.process(thinking, content, toolNames, toolDefs);
        String id = OpenAiAdapter.newId();
        long created = System.currentTimeMillis() / 1000;
        JSONObject out = OpenAiAdapter.buildCompletion(id, model, created, cr.thinking, cr.content, cr.toolCalls,
                cr.finishReason, OpenAiAdapter.estTokens(pb.text), OpenAiAdapter.estTokens(cr.content + cr.thinking));
        res.sendJson(out.toString());
        lastCallInfo = "Berhasil · " + (cr.toolCalls != null ? "pemanggilan alat" : cr.content.length() + " karakter")
                + (r.optBoolean("recalled") ? " · anti-tarik" : "");
        afterReply(r, pb.text);
    }

    

    private static final int HOLD = 32;

    private void runStream(String model, PromptBuilder.Result pb, HttpBridgeServer.Response res, final java.util.Set<String> toolNames, final JSONArray toolDefs) {
        int timeout = Util.prefs(this).getInt("timeout", 600);
        final String id = OpenAiAdapter.newId();
        final long created = System.currentTimeMillis() / 1000;

        final Object lock = new Object();
        final int[] lastTh = {0};
        final int[] emitted = {0};
        final boolean[] toolMode = {false};
        final boolean[] finished = {false};

        try { res.startSse(); } catch (Exception e) { return; }

        writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, roleDelta(), null));

        final ScheduledFuture<?>[] ping = new ScheduledFuture<?>[1];
        ping[0] = pingExec.scheduleAtFixedRate(() -> {
            synchronized (lock) { try { res.sseComment("ping"); } catch (Exception ignored) {} }
        }, 15, 15, TimeUnit.SECONDS);

        GeminiController.get().sendPromptStream(pb.text, null, timeout, new GeminiController.StreamListener() {
            @Override public void onDelta(String th, String ct, boolean recalled) {
                synchronized (lock) {
                    if (finished[0]) return;
                    try {
                        if (th.length() > lastTh[0]) {
                            String piece = th.substring(lastTh[0]);
                            lastTh[0] = th.length();
                            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, delta("reasoning_content", piece), null));
                        }
                        if (toolMode[0]) { /* blok alat dibuffer diam-diam, dikirim saat selesai */ }
                        else {


                            int safe = ToolMarkup.safeEmitEnd(ct, HOLD);
                            if (safe > emitted[0]) {
                                writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, delta("content", ct.substring(emitted[0], safe)), null));
                                emitted[0] = safe;
                            }
                            if (ToolMarkup.earliestSignal(ct) >= 0) toolMode[0] = true;
                        }
                    } catch (Exception ignored) {}
                }
            }

            @Override public void onFinish(JSONObject r) {
                synchronized (lock) {
                    if (finished[0]) return;
                    finished[0] = true;
                    if (ping[0] != null) ping[0].cancel(false);
                    try {
                        String content = r.optString("content");
                        boolean ok = r.optBoolean("ok") || !content.isEmpty() || !r.optString("thinking").isEmpty();
                        if (!ok) {

                            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, delta("content", "\n[Galat] " + r.optString("error", "UNKNOWN")), null));
                            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "stop"));
                            finishSse(res, lock);
                            lastCallInfo = "Gagal: " + r.optString("error");
                            return;
                        }
                        OpenAiAdapter.ChatResult cr = OpenAiAdapter.process(r.optString("thinking"), content, toolNames, toolDefs);
                        if (cr.toolCalls != null && cr.toolCalls.length() > 0) {

                            String before = cr.content;
                            JSONArray tcs = OpenAiAdapter.toOpenAiToolCalls(cr.toolCalls);
                            for (int i = 0; i < tcs.length(); i++) {
                                JSONObject tc = tcs.optJSONObject(i);
                                JSONObject d = new JSONObject();
                                JSONArray arr = new JSONArray();
                                JSONObject item = new JSONObject();
                                try {
                                    item.put("index", i);
                                    item.put("id", tc.optString("id"));
                                    item.put("type", "function");
                                    item.put("function", tc.optJSONObject("function"));
                                } catch (Exception ignored) {}
                                arr.put(item);
                                d.put("tool_calls", arr);
                                writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, d, null));
                            }
                            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "tool_calls"));
                            lastCallInfo = "Berhasil · pemanggilan alat x" + tcs.length();
                        } else {


                            String tailText = content.length() > emitted[0] ? content.substring(emitted[0]) : "";
                            tailText = ToolMarkup.stripStray(tailText);
                            if (!tailText.isEmpty()) {
                                writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, delta("content", tailText), null));
                            }
                            if (toolMode[0]) Util.log("Marka terdeteksi tetapi bukan pemanggilan alat valid; dikeluarkan sebagai teks (serpihan dibuang)");
                            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "stop"));
                            lastCallInfo = "Berhasil · " + content.length() + " karakter" + (r.optBoolean("recalled") ? " · anti-tarik" : "");
                        }
                        afterReply(r, pb.text);
                        finishSse(res, lock);
                    } catch (Exception e) {
                        Util.log("Galat penutupan streaming: " + e.getMessage());
                        try { finishSse(res, lock); } catch (Exception ignored) {}
                    }
                }
            }
        });
    }

    /* ================= Agen MCP (eksekusi alat di sisi server) ================= */

    private void runMcp(String model, PromptBuilder.Result pb, JSONObject body, boolean stateless,
                        boolean stream, HttpBridgeServer.Response res, Set<String> toolNames,
                        JSONArray toolDefs, List<McpRegistry.ToolEntry> mcpTools,
                        boolean serverOnlyTools) throws Exception {
        int timeout = Util.prefs(this).getInt("timeout", 600);
        int maxRounds = McpConfig.maxRounds(this);
        final long mcpDeadline = System.currentTimeMillis()
                + Math.max(60, Util.prefs(this).getInt("mcp_total_timeout", 1800)) * 1000L;
        JSONArray messages = body.optJSONArray("messages");
        if (messages == null) {
            messages = new JSONArray();
            try { body.put("messages", messages); } catch (Exception ignored) {}
        }

        final String id = OpenAiAdapter.newId();
        final long created = System.currentTimeMillis() / 1000;
        final Object lock = new Object();
        final ScheduledFuture<?>[] ping = new ScheduledFuture<?>[1];
        final boolean[] forceStateless = {stateless};

        if (stream) {
            try { res.startSse(); } catch (Exception e) { return; }
            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, roleDelta(), null));
            ping[0] = pingExec.scheduleAtFixedRate(() -> {
                synchronized (lock) { try { res.sseComment("ping"); } catch (Exception ignored) {} }
            }, 10, 10, TimeUnit.SECONDS);
        }

        StringBuilder totalPrompt = new StringBuilder(pb.text == null ? "" : pb.text);
        JSONObject lastReply = null;
        OpenAiAdapter.ChatResult finalCr = null;
        int executed = 0;
        boolean autoContinued = false;

        try {
            for (int round = 0; round <= maxRounds; round++) {
                if (Thread.currentThread().isInterrupted()) {
                    Util.log("Permintaan dibatalkan (interrupt)");
                    finalCr = new OpenAiAdapter.ChatResult();
                    finalCr.content = "[Dibatalkan: batas waktu tercapai]";
                    break;
                }
                if (System.currentTimeMillis() > mcpDeadline) {
                    Util.log("Batas waktu total MCP tercapai");
                    finalCr = new OpenAiAdapter.ChatResult();
                    finalCr.content = "[Batas waktu total MCP tercapai. Tugas dihentikan.]";
                    break;
                }
                PromptBuilder.Result current;
                if (round == 0) {
                    current = pb;
                } else {
                    current = PromptBuilder.build(body, forceStateless[0], maxPromptChars(), maxRefImages());
                    if (current.text != null) totalPrompt.append('\n').append(current.text);
                }

                JSONObject r = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    int roundTimeout = roundTimeout(timeout, mcpDeadline);
                    r = sendPromptRecovering(current.text, body, roundTimeout, forceStateless);
                    String th0 = r.optString("thinking");
                    String ct0 = r.optString("content");
                    if (!ct0.isEmpty() || !th0.isEmpty()) break;
                    String err0 = r.optString("error", "EMPTY");
                    if (attempt == 0 && (err0.contains("TIMEOUT") || err0.contains("NETWORK")
                            || err0.contains("ABORT") || err0.contains("INTERRUPTED"))) {
                        Util.log("Round " + round + " gagal (" + err0 + ") → coba ulang sekali tanpa reset percakapan");
                        try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
                lastReply = r;
                String thinking = r == null ? "" : r.optString("thinking");
                String content = r == null ? "" : r.optString("content");
                if (content.isEmpty() && thinking.isEmpty()) {
                    finalCr = new OpenAiAdapter.ChatResult();
                    finalCr.content = "[Tugas terhenti sementara: "
                            + (r == null ? "EMPTY" : r.optString("error", "EMPTY"))
                            + ". Progres alat: " + executed
                            + " panggilan. Kirim 'lanjutkan' untuk meneruskan.]";
                    break;
                }

                OpenAiAdapter.ChatResult cr = OpenAiAdapter.process(thinking, content, toolNames, toolDefs);
                if (cr.toolCalls == null || cr.toolCalls.length() == 0) {
                    boolean contentEmpty = (cr.content == null || cr.content.trim().isEmpty());
                    if (contentEmpty && !autoContinued) {
                        autoContinued = true;
                        try {
                            JSONObject nudge = new JSONObject();
                            nudge.put("role", "user");
                            nudge.put("content", "Lanjutkan jawabanmu sampai tuntas tanpa meminta konfirmasi.");
                            messages.put(nudge);
                            Util.log("Konten kosong - auto-continue (lanjutkan)");
                        } catch (Throwable ignored) {}
                        continue;
                    }
                    if (contentEmpty && thinking != null && !thinking.trim().isEmpty()) {
                        cr.content = thinking.trim();
                        Util.log("Konten kosong - fallback ke reasoning/thinking");
                    }
                    finalCr = cr;
                    break;
                }

                boolean hasMcp = false;
                boolean hasClient = false;
                for (int i = 0; i < cr.toolCalls.length(); i++) {
                    JSONObject call = cr.toolCalls.optJSONObject(i);
                    String name = call == null ? "" : call.optString("name", "");
                    McpRegistry.ToolEntry entry = mcpRegistry == null ? null : mcpRegistry.find(name);
                    if (entry != null) {
                        hasMcp = true;
                        try { call.put("name", entry.qualifiedName); } catch (Exception ignored) {}
                    } else {
                        hasClient = true;
                    }
                }

                // Bila klien tidak mengirim tools (AI MCP Chat in-app), semua tool wajib dieksekusi server.
                // Tool tak dikenal dikembalikan sebagai error ke model agar ia mengoreksi, bukan dikembalikan ke klien.
                if (!serverOnlyTools && (!hasMcp || hasClient)) {
                    finalCr = cr;
                    break;
                }

                if (round >= maxRounds) {
                    Util.log("Batas putaran MCP tercapai (" + maxRounds + " putaran) → meminta Gemini menyintesis jawaban akhir");
                    try {
                        JSONObject synthMsg = new JSONObject();
                        synthMsg.put("role", "user");
                        synthMsg.put("content", "[Instruksi Sistem: Batas pemanggilan alat MCP telah tercapai (" + maxRounds + " putaran). "
                                + "JANGAN memanggil alat lagi. Tolong berikan analisis lengkap, rangkuman temuan, dan jawaban akhir sekarang kepada pengguna berdasarkan seluruh data yang sudah diperoleh.]");
                        messages.put(synthMsg);

                        JSONObject synthBody = new JSONObject(body.toString());
                        synthBody.remove("tools");
                        synthBody.remove("tool_choice");
                        PromptBuilder.Result synthPb = PromptBuilder.build(synthBody, forceStateless[0], maxPromptChars(), maxRefImages());
                        JSONObject finalReply = sendPromptRecovering(synthPb.text, synthBody,
                                roundTimeout(timeout, mcpDeadline), forceStateless);
                        lastReply = finalReply;
                        String fThinking = finalReply.optString("thinking");
                        String fContent = finalReply.optString("content");
                        finalCr = OpenAiAdapter.process(fThinking, fContent, Collections.emptySet(), null);
                        if (finalCr.content == null || finalCr.content.trim().isEmpty()) {
                            if (fThinking != null && !fThinking.trim().isEmpty()) {
                                finalCr.content = fThinking;
                            } else {
                                finalCr.content = "[Batas putaran pemanggilan alat tercapai. Analisis selesai.]";
                            }
                        }
                    } catch (Exception e) {
                        Util.log("Galat sintesis akhir MCP: " + e.getMessage());
                        finalCr = cr;
                    }
                    break;
                }

                JSONArray tcs = OpenAiAdapter.toOpenAiToolCalls(cr.toolCalls);
                appendAssistantToolMessage(messages, cr, tcs);
                for (int i = 0; i < cr.toolCalls.length(); i++) {
                    JSONObject call = cr.toolCalls.optJSONObject(i);
                    JSONObject tc = tcs.optJSONObject(i);
                    String name = call == null ? "" : call.optString("name", "");
                    McpRegistry.ToolEntry entry = mcpRegistry == null ? null : mcpRegistry.find(name);
                    String toolCallName = entry != null ? entry.qualifiedName : name;
                    JSONObject arguments = call == null ? null : call.optJSONObject("arguments");
                    McpClient.CallResult result;
                    try {
                        if (entry == null) {
                            result = new McpClient.CallResult();
                            result.isError = true;
                            result.text = "Alat tidak dikenal: " + name
                                    + ". Gunakan hanya nama alat MCP yang tersedia.";
                        } else {
                            result = mcpRegistry.call(entry, arguments);
                            Util.log("MCP " + entry.server.displayName()
                                    + " → " + toolCallName + (result.isError ? " (galat)" : " (ok)"));
                        }
                    } catch (Exception e) {
                        result = new McpClient.CallResult();
                        result.isError = true;
                        result.text = "Kesalahan MCP: " + e.getMessage();
                        Util.log("Alat MCP gagal (" + toolCallName + "): " + e.getMessage());
                    }
                    appendToolResultMessage(messages, tc, toolCallName, result);
                    executed++;
                }
            }
        } catch (Exception e) {
            if (ping[0] != null) ping[0].cancel(false);
            if (stream) {
                synchronized (lock) {
                    try {
                        writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created,
                                delta("content", "\n[Galat] " + safeError(e)), null));
                        writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "stop"));
                    } catch (Exception ignored) {}
                    finishSse(res, lock);
                }
                lastCallInfo = "Gagal: " + safeError(e);
                return;
            }
            throw e;
        }
        if (ping[0] != null) ping[0].cancel(false);

        if (finalCr == null) {
            finalCr = new OpenAiAdapter.ChatResult();
            finalCr.content = "[Tidak ada respons akhir dari Gemini]";
        } else if ((finalCr.content == null || finalCr.content.trim().isEmpty())
                && (finalCr.toolCalls == null || finalCr.toolCalls.length() == 0)
                && finalCr.thinking != null && !finalCr.thinking.trim().isEmpty()) {
            finalCr.content = finalCr.thinking;
        }

        if (stream) {
            synchronized (lock) {
                if (finalCr.thinking != null && !finalCr.thinking.isEmpty()) {
                    writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created,
                            delta("reasoning_content", finalCr.thinking), null));
                }
                if (finalCr.toolCalls != null && finalCr.toolCalls.length() > 0) {
                    emitToolCalls(res, lock, id, model, created, finalCr.toolCalls);
                    lastCallInfo = "Sukses · alat klien x" + finalCr.toolCalls.length()
                            + (executed > 0 ? " · MCP x" + executed : "");
                } else {
                    if (finalCr.content != null && !finalCr.content.isEmpty()) {
                        writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created,
                                delta("content", finalCr.content), null));
                    }
                    writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "stop"));
                    lastCallInfo = "Sukses · " + (finalCr.content == null ? 0 : finalCr.content.length()) + " karakter"
                            + (executed > 0 ? " · MCP x" + executed : "");
                }
                afterReply(lastReply, totalPrompt.toString());
                finishSse(res, lock);
            }
            return;
        }

        JSONObject out = OpenAiAdapter.buildCompletion(id, model, created, finalCr.thinking, finalCr.content,
                finalCr.toolCalls, finalCr.finishReason, OpenAiAdapter.estTokens(totalPrompt.toString()),
                OpenAiAdapter.estTokens((finalCr.content == null ? "" : finalCr.content)
                        + (finalCr.thinking == null ? "" : finalCr.thinking)));
        res.sendJson(out.toString());
        lastCallInfo = "Sukses · " + (finalCr.toolCalls != null && finalCr.toolCalls.length() > 0
                ? "alat klien x" + finalCr.toolCalls.length()
                : (finalCr.content == null ? 0 : finalCr.content.length()) + " karakter")
                + (executed > 0 ? " · MCP x" + executed : "");
        afterReply(lastReply, totalPrompt.toString());
    }

    private static int roundTimeout(int timeout, long deadline) {
        long rem = (deadline - System.currentTimeMillis()) / 1000L;
        if (rem <= 0) return 1;
        return (int) Math.min(Math.max(1, timeout), rem);
    }

    private JSONObject sendPromptRecovering(String text, JSONObject body, int timeout, boolean[] forceStateless) {
        JSONObject r = GeminiController.get().sendPrompt(text, null, timeout);
        String thinking = r.optString("thinking");
        String content = r.optString("content");
        String err0 = r.optString("error", "");
        boolean hitLimit = lookContextLimit(err0) || lookContextLimitText(content, thinking);
        boolean hitRef = lookTooManyRefFiles(err0);
        boolean hitEmpty = (content.isEmpty() && thinking.isEmpty() && ("EMPTY".equalsIgnoreCase(err0) || err0.contains("CONTENT_TOO_LONG")));

        if (hitLimit || hitRef || hitEmpty) {
            Util.log((hitRef ? "Batas jumlah lampiran tercapai" : (hitEmpty ? "Gemini EMPTY / konten terlalu panjang" : "Batas konteks tercapai"))
                    + " (" + err0 + ") → buat percakapan baru dan pangkas prompt");
            JSONObject nc = GeminiController.get().newChat();
            if (nc.optBoolean("ok")) {
                try { Thread.sleep(600); } catch (InterruptedException ignored) {}
            }
            forceStateless[0] = true;
            try {
                int budget = hitEmpty ? Math.min(20000, maxPromptChars()) : maxPromptChars();
                PromptBuilder.Result full = PromptBuilder.buildContinuationOnly(body, budget, maxRefImages());
                r = GeminiController.get().sendPrompt(full.text, null, timeout);
            } catch (Exception ignored) {
                r = GeminiController.get().sendPrompt(text, null, timeout);
            }
        }
        return r;
    }

    private void appendAssistantToolMessage(JSONArray messages, OpenAiAdapter.ChatResult cr, JSONArray tcs) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("role", "assistant");
            msg.put("content", cr.content == null || cr.content.isEmpty() ? JSONObject.NULL : cr.content);
            msg.put("tool_calls", tcs);
            messages.put(msg);
        } catch (Exception ignored) {}
    }

    private void appendToolResultMessage(JSONArray messages, JSONObject tc, String name,
                                         McpClient.CallResult result) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("role", "tool");
            msg.put("tool_call_id", tc == null ? "" : tc.optString("id", ""));
            msg.put("name", name);
            String text = result == null || result.text == null ? "" : result.text;
            final int MAX_TOOL_OUTPUT_CHARS = 4000;
            if (text.length() > MAX_TOOL_OUTPUT_CHARS) {
                text = text.substring(0, MAX_TOOL_OUTPUT_CHARS) + "\n\n[... Hasil alat " + name
                        + " dipotong (panjang asli " + text.length()
                        + " karakter) agar muat dalam batas konteks AI ...]";
            }
            msg.put("content", text);
            messages.put(msg);
        } catch (Exception ignored) {}
    }

    private void emitToolCalls(HttpBridgeServer.Response res, Object lock, String id, String model,
                               long created, JSONArray toolCalls) {
        JSONArray tcs = OpenAiAdapter.toOpenAiToolCalls(toolCalls);
        for (int i = 0; i < tcs.length(); i++) {
            JSONObject tc = tcs.optJSONObject(i);
            JSONObject d = new JSONObject();
            JSONArray arr = new JSONArray();
            JSONObject item = new JSONObject();
            try {
                item.put("index", i);
                item.put("id", tc.optString("id"));
                item.put("type", "function");
                item.put("function", tc.optJSONObject("function"));
            } catch (Exception ignored) {}
            arr.put(item);
            try { d.put("tool_calls", arr); } catch (Exception ignored) {}
            writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, d, null));
        }
        writeChunk(res, lock, OpenAiAdapter.chunk(id, model, created, emptyDelta(), "tool_calls"));
    }

    private static String safeError(Exception e) {
        String m = e == null ? "" : e.getMessage();
        if (m == null || m.trim().isEmpty()) m = e == null ? "kesalahan tak dikenal" : e.getClass().getSimpleName();
        return m;
    }

    private void finishSse(HttpBridgeServer.Response res, Object lock) {
        synchronized (lock) {
            try { res.sseData("[DONE]"); } catch (Exception ignored) {}
            try { res.endChunked(); } catch (Exception ignored) {}
            try { res.close(); } catch (Exception ignored) {}
        }
    }

    private void writeChunk(HttpBridgeServer.Response res, Object lock, String json) {
        synchronized (lock) {
            try { res.sseData(json); } catch (Exception ignored) {}
        }
    }

    private static JSONObject roleDelta() {
        JSONObject d = new JSONObject();
        try { d.put("role", "assistant"); d.put("content", ""); } catch (Exception ignored) {}
        return d;
    }
    private static JSONObject emptyDelta() { return new JSONObject(); }
    private static JSONObject delta(String key, String value) {
        JSONObject d = new JSONObject();
        try { d.put(key, value); } catch (Exception ignored) {}
        return d;
    }

    private static String errJson(String msg, String type) {
        JSONObject e = new JSONObject();
        try {
            JSONObject err = new JSONObject();
            err.put("message", msg);
            err.put("type", type);
            err.put("code", type);
            e.put("error", err);
        } catch (Exception ignored) {}
        return e.toString();
    }

    

    private int port() {
        SharedPreferences sp = Util.prefs(this);
        int p = sp.getInt("port_active", 0);
        if (p > 0) return p;
        return sp.getInt("port", 8787);
    }
    private String apiKey() { return Util.prefs(this).getString("api_key", "sk-geminiagent"); }

    

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Jembatan API Gemini", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    @android.annotation.SuppressLint("WrongConstant")
    private void startForegroundCompat() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            int types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    | android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            try {
                startForeground(NOTIF_ID, n, types);
            } catch (SecurityException e) {

                Util.log("Foreground specialUse gagal, fallback ke dataSync: " + e.getMessage());
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            }
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, 1);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) {}

        final FloatingBallView bv = ballView;
        if (bv != null) {
            final boolean busy = inflight.get() > 0;
            bv.post(new Runnable() { @Override public void run() { bv.setBusy(busy); } });
        }
    }

    

    private volatile FloatingBallView ballView;

    
    public static boolean canOverlay(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return android.provider.Settings.canDrawOverlays(ctx);
    }

    private void maybeShowFloatingBall() {
        if (ballView != null) return;
        if (!Util.prefs(this).getBoolean("floating_ball", false)) return;
        if (!canOverlay(this)) { Util.log("Bola mengambang: izin overlay tidak ada, dilewati"); return; }
        try {
            ballView = new FloatingBallView(this, new FloatingBallView.Listener() {
                @Override public void onTap() {
                    try {
                        Intent i = new Intent(ApiService.this, MainActivity.class);
                        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        startActivity(i);
                    } catch (Exception ignored) {}
                }
            });
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.addView(ballView, ballView.params());
            ballView.setBusy(inflight.get() > 0);
        } catch (Exception e) {
            Util.log("Gagal membuat bola mengambang: " + e.getMessage());
            ballView = null;
        }
    }

    
    public void showFloatingBall() { maybeShowFloatingBall(); }

    public void hideFloatingBall() {
        final FloatingBallView bv = ballView;
        ballView = null;
        if (bv == null) return;
        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(bv); } catch (Exception ignored) {}
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent contentPi = PendingIntent.getActivity(this, 1, open, piFlags);

        Intent stop = new Intent(this, ApiService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop, piFlags);

        String stateText;
        if (!WebHost.isReady()) stateText = "Halaman memuat…";
        else if (lastProbeLoggedIn) stateText = "Siap";
        else stateText = "Menunggu login Gemini";

        String text = "Port " + port() + " · " + stateText + " · panggilan " + totalCalls.get()
                + (inflight.get() > 0 ? " (berjalan " + inflight.get() + ")" : "")
                + "\nKonteks: " + sContextInfo
                + "\nTerakhir: " + lastCallInfo;

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setContentTitle("Gemini Agent berjalan")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setOngoing(true)
                .setContentIntent(contentPi)
                .addAction(0, "Hentikan", stopPi);
        return b.build();
    }
}
