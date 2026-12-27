package com.hiweny.geminiagent;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;


public class GeminiController {
    private static volatile GeminiController sInstance;
    private volatile WebView webView;
    private volatile String bridgeJs = "";
    private volatile StatusListener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, StreamListener> streams = new ConcurrentHashMap<>();

    public interface StatusListener { void onStatus(String json); }

    
    public interface StreamListener {
        void onDelta(String thinking, String content, boolean recalled);
        void onFinish(JSONObject result);
    }

    private static class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile JSONObject result;
    }

    private GeminiController() {}

    public static GeminiController get() {
        if (sInstance == null) {
            synchronized (GeminiController.class) {
                if (sInstance == null) sInstance = new GeminiController();
            }
        }
        return sInstance;
    }

    public void attach(WebView view, String bridgeJs, StatusListener listener) {
        this.webView = view;
        this.bridgeJs = bridgeJs;
        this.listener = listener;
    }

    public void detach(WebView view) {
        if (this.webView == view) this.webView = null;
        failAll("WEBVIEW_DETACHED");
    }

    public boolean isAttached() { return webView != null; }
    public boolean isBusy() { return !pending.isEmpty() || !streams.isEmpty(); }

    public void abortAll(String err) { failAll(err); }

    private void failAll(String err) {
        for (Pending p : pending.values()) {
            p.result = err(err);
            p.latch.countDown();
        }
        pending.clear();
        for (Map.Entry<String, StreamListener> e : streams.entrySet()) {
            try { e.getValue().onFinish(err(err)); } catch (Exception ignored) {}
        }
        streams.clear();
    }

    public void injectBridge() { eval(bridgeJs); }

    private void eval(final String js) {
        if (js == null || js.isEmpty()) return;
        final WebView view = webView;
        if (view == null) return;
        main.post(() -> {
            try { view.evaluateJavascript(js, null); }
            catch (Exception e) { Util.log("eval gagal: " + e.getMessage()); }
        });
    }

    public void probe() { eval("window.GMKB && GMKB.probe();"); }

    public void configure(String thinking, String search) {
        JSONObject o = new JSONObject();
        try { o.put("thinking", thinking); o.put("search", search); } catch (Exception ignored) {}
        eval("window.GMKB && GMKB.configure(" + o + ");");
    }

    public void setTheme(boolean dark) { eval("window.GMKB && GMKB.setTheme(" + dark + ");"); }

    public void onJsEvent(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String type = o.optString("type");
            String reqId = o.optString("reqId", "");

            if ("delta".equals(type)) {
                StreamListener sl = reqId.isEmpty() ? null : streams.get(reqId);
                if (sl != null) {
                    try { sl.onDelta(o.optString("thinking"), o.optString("content"), o.optBoolean("recalled")); } catch (Exception ignored) {}
                }
                return;
            }


            Pending p = reqId.isEmpty() ? null : pending.remove(reqId);
            StreamListener sl = reqId.isEmpty() ? null : streams.remove(reqId);
            if (p != null) { p.result = o; p.latch.countDown(); }
            if (sl != null && ("reply".equals(type))) { try { sl.onFinish(o); } catch (Exception ignored) {} }

            if ("reply".equals(type)) {
                Util.log("Balasan via=" + o.optString("via", "dom") + " ok=" + o.optBoolean("ok")
                        + (o.optBoolean("recalled") ? " [penarikan dicegah]" : "")
                        + " teks=" + o.optString("content").length() + " karakter, pemikiran=" + o.optString("thinking").length() + " karakter"
                        + (o.optString("error").isEmpty() ? "" : " err=" + o.optString("error")));
                return;
            }
            if ("attach".equals(type)) {
                Util.log("Lampiran " + (o.optBoolean("ok") ? "berhasil" : "gagal") + " " + o.optString("name", "")
                        + (o.optBoolean("ok") ? "" : " err=" + o.optString("error")));
                return;
            }
            if ("newChat".equals(type)) { Util.log("Percakapan baru: " + (o.optBoolean("ok") ? "berhasil" : "gagal")); return; }
            if ("pageReply".equals(type)) {
                Util.log("Balasan manual halaman, teks=" + o.optString("content").length() + " karakter"
                        + (o.optBoolean("recalled") ? " [penarikan dicegah]" : ""));
                return;
            }
            if (p == null) forward(o);
        } catch (Exception e) {
            Util.log("Gagal mengurai onJsEvent: " + e.getMessage());
        }
    }

    private void forward(final JSONObject o) {
        final StatusListener l = listener;
        if (l != null) main.post(() -> l.onStatus(o.toString()));
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("error", msg); } catch (Exception ignored) {}
        return o;
    }

    private String newReqId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    
    private JSONObject callJs(String method, JSONObject arg, int timeoutSec) {
        if (webView == null) return err("APP_NOT_RUNNING:Pastikan App berjalan dan sudah masuk ke situs Gemini");
        try {
            String reqId = newReqId();
            arg.put("reqId", reqId);
            Pending p = new Pending();
            pending.put(reqId, p);
            eval("window.GMKB ? GMKB." + method + "(" + arg + ") : (function(){try{GMB.onEvent(JSON.stringify({type:'"
                    + method + "',reqId:'" + reqId + "',ok:false,error:'NO_BRIDGE'}))}catch(e){}})();");
            if (p.latch.await(timeoutSec, TimeUnit.SECONDS)) {
                return p.result == null ? err("NULL") : p.result;
            }
            pending.remove(reqId);
            eval("window.GMKB && GMKB.cancel && GMKB.cancel('" + reqId + "');");
            return err("TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return err("INTERRUPTED");
        } catch (Exception e) {
            return err(e.getMessage());
        }
    }

    
    public JSONObject sendPrompt(String prompt, String sessionId, int timeoutSec) {
        JSONObject arg = new JSONObject();
        try {
            arg.put("prompt", prompt);
            if (sessionId != null && !sessionId.isEmpty()) arg.put("sessionId", sessionId);
        } catch (Exception ignored) {}
        return callJs("send", arg, timeoutSec);
    }

    
    public String sendPromptStream(String prompt, String sessionId, final int timeoutSec, final StreamListener l) {
        if (webView == null) {
            JSONObject e = err("APP_NOT_RUNNING:Pastikan App berjalan dan sudah masuk ke situs Gemini");
            if (l != null) l.onFinish(e);
            return null;
        }
        final String reqId = newReqId();
        streams.put(reqId, new StreamListener() {
            @Override public void onDelta(String t, String c, boolean r) {
                if (l != null) l.onDelta(t, c, r);
            }
            @Override public void onFinish(JSONObject result) {
                main.removeCallbacksAndMessages(reqId);
                if (l != null) l.onFinish(result);
            }
        });
        JSONObject arg = new JSONObject();
        try {
            arg.put("prompt", prompt);
            arg.put("reqId", reqId);
            if (sessionId != null && !sessionId.isEmpty()) arg.put("sessionId", sessionId);
        } catch (Exception ignored) {}
        eval("window.GMKB ? GMKB.send(" + arg + ") : (function(){try{GMB.onEvent(JSON.stringify({type:'reply',reqId:'"
                + reqId + "',ok:false,error:'NO_BRIDGE'}))}catch(e){}})();");

        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (streams.remove(reqId) != null) {
                    eval("window.GMKB && GMKB.cancel && GMKB.cancel('" + reqId + "');");
                    JSONObject e = err("TIMEOUT");
                    if (l != null) l.onFinish(e);
                }
            }
        }, (timeoutSec + 5) * 1000L);
        return reqId;
    }

    
    public JSONObject attachFile(String name, String mime, String base64, int timeoutSec) {
        JSONObject arg = new JSONObject();
        try { arg.put("name", name); arg.put("mime", mime); arg.put("b64", base64); } catch (Exception ignored) {}
        return callJs("attachFile", arg, timeoutSec);
    }

    public JSONObject newChat() { return callJs("newChat", new JSONObject(), 20); }
}
