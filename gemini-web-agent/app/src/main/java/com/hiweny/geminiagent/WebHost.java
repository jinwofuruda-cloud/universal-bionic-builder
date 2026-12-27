package com.hiweny.geminiagent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;


public final class WebHost {
    public static final String DS_URL = "https://gemini.google.com/app";
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36";

    private static volatile WebView sWebView;
    private static volatile String sBridgeJs = "";
    private static volatile boolean sDark = false;
    private static volatile boolean sPageLoaded = false;
    private static volatile Activity sActivity;
    private static volatile FileChooserHandler sFileChooser;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private WebHost() {}

    public interface FileChooserHandler {
        boolean onShow(ValueCallback<Uri[]> cb, WebChromeClient.FileChooserParams params);
    }

    public static WebView get() { return sWebView; }
    public static boolean isReady() { return sWebView != null && sPageLoaded; }
    public static void setActivity(Activity a) { sActivity = a; }
    public static void setFileChooser(FileChooserHandler h) { sFileChooser = h; }

    public static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else MAIN.post(r);
    }

    
    public static void ensure(final Context appCtx, final String bridgeJs) {
        if (bridgeJs != null && !bridgeJs.isEmpty()) sBridgeJs = bridgeJs;
        if (sWebView != null) return;
        runOnMain(() -> {
            if (sWebView != null) return;
            try {
                WebView wv = new WebView(sActivity != null ? sActivity : appCtx);
                configure(wv);
                sWebView = wv;
                GeminiController.get().attach(wv, sBridgeJs, ApiService::onBridgeStatus);
                wv.loadUrl(DS_URL);
                Util.log("WebView dibuat dan memuat " + DS_URL);
            } catch (Throwable t) {
                Util.log("Gagal membuat WebView: " + t.getMessage());
            }
        });
    }

    public static void setDark(boolean dark) {
        sDark = dark;
        final WebView wv = sWebView;
        if (wv == null) return;
        runOnMain(() -> {
            applyDark(wv);
            GeminiController.get().setTheme(dark);
        });
    }

    
    public static void attachTo(ViewGroup parent) {
        final WebView wv = sWebView;
        if (wv == null || parent == null) return;
        runOnMain(() -> {
            try {
                ViewGroup old = (ViewGroup) wv.getParent();
                if (old != null && old != parent) old.removeView(wv);
                if (wv.getParent() == null) parent.addView(wv, new ViewGroup.LayoutParams(-1, -1));
            } catch (Throwable t) { Util.log("Gagal memasang WebView: " + t.getMessage()); }
        });
    }

    
    public static void detachFromParent() {
        final WebView wv = sWebView;
        if (wv == null) return;
        runOnMain(() -> {
            try {
                ViewGroup p = (ViewGroup) wv.getParent();
                if (p != null) p.removeView(wv);
            } catch (Throwable ignored) {}
        });
    }

    public static void reload() {
        final WebView wv = sWebView;
        if (wv != null) runOnMain(() -> { try { wv.reload(); } catch (Throwable ignored) {} });
    }

    public static void injectBridge() { GeminiController.get().injectBridge(); }

    
    public static void destroy() {
        final WebView wv = sWebView;
        sWebView = null;
        sPageLoaded = false;
        if (wv == null) return;
        runOnMain(() -> {
            try {
                ViewGroup p = (ViewGroup) wv.getParent();
                if (p != null) p.removeView(wv);
                wv.stopLoading();
                wv.destroy();
                Util.log("WebView dihancurkan");
            } catch (Throwable ignored) {}
        });
    }

    

    private static void configure(WebView wv) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
            }
        } catch (Throwable ignored) {}
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUserAgentString(MOBILE_UA);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(true);
        wv.setFocusable(true);
        wv.setFocusableInTouchMode(true);
        wv.setClickable(true);
        wv.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        wv.setHorizontalScrollBarEnabled(false);
        wv.setVerticalScrollBarEnabled(true);
        applyDark(wv);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(wv, true);
        wv.setBackgroundColor(0xFF0A0A0B);
        wv.addJavascriptInterface(new JsBridge(), "GMB");
        wv.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                Util.log("Halaman selesai dimuat: " + url);
                sPageLoaded = true;
                GeminiController.get().injectBridge();
                MAIN.postDelayed(() -> GeminiController.get().probe(), 1000L);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                String u = req.getUrl().toString();
                return !(u.startsWith("http://") || u.startsWith("https://"));
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> cb, FileChooserParams params) {
                FileChooserHandler h = sFileChooser;
                if (h != null) { try { return h.onShow(cb, params); } catch (Throwable ignored) {} }
                try { cb.onReceiveValue(null); } catch (Throwable ignored) {}
                return false;
            }
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                if (m != null && m.message() != null && m.message().contains("GMWB")) Util.log("JS: " + m.message());
                return true;
            }
        });
    }

    private static void applyDark(WebView wv) {
        try {
            // Gemini web already provides its own native dark theme; disable WebView
            // algorithmic force-dark so translucent headers and overlays do not invert
            // or become transparent over scrolled chat messages.
            WebSettings s = wv.getSettings();
            if (Build.VERSION.SDK_INT >= 33) s.setAlgorithmicDarkeningAllowed(false);
            else if (Build.VERSION.SDK_INT >= 29) s.setForceDark(WebSettings.FORCE_DARK_OFF);
        } catch (Throwable ignored) {}
    }

    public static String loadBridgeJs(Context ctx) {
        try (InputStream in = ctx.getAssets().open("bridge.js");
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } catch (Exception e) {
            Util.log("Gagal memuat bridge.js: " + e.getMessage());
            return "";
        }
    }

    private static class JsBridge {
        @android.webkit.JavascriptInterface
        public void onEvent(String json) { GeminiController.get().onJsEvent(json); }
    }
}
