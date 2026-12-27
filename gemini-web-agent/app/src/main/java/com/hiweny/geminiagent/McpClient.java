package com.hiweny.geminiagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Klien MCP (Model Context Protocol) minimalis tanpa dependensi pihak ketiga.
 *
 * <p>Mendukung:
 * <ul>
 *   <li><b>Streamable HTTP</b> (spesifikasi MCP modern, JSON-RPC lewat POST,
 *       respons JSON maupun SSE);</li>
 *   <li><b>HTTP + SSE lama</b> (GET event-stream mendapat endpoint, lalu POST pesan).</li>
 * </ul>
 *
 * <p>Semua panggilan bersifat blocking dan harus dijalankan dari thread latar.
 */
public final class McpClient {

    private static final String CLIENT_NAME = "Gemini Agent Android";
    private static final String CLIENT_VERSION = "2.0.0";
    private static final String DEFAULT_PROTOCOL = "2025-06-18";
    private static final String FALLBACK_PROTOCOL = "2024-11-05";
    private static final int MAX_BODY = 24 * 1024 * 1024;
    private static final int MAX_TOOL_TEXT = 240000;

    public static class McpException extends Exception {
        private static final long serialVersionUID = 1L;
        public final int httpCode;
        public final int rpcCode;

        public McpException(String message) { this(0, 0, message); }

        public McpException(int httpCode, int rpcCode, String message) {
            super(message);
            this.httpCode = httpCode;
            this.rpcCode = rpcCode;
        }

        public boolean retryableSessionError() {
            if (httpCode == 404 || httpCode == 400) return true;
            String m = getMessage();
            if (m == null) return false;
            String low = m.toLowerCase(java.util.Locale.ROOT);
            return low.contains("session") && (low.contains("expired") || low.contains("not found")
                    || low.contains("invalid") || low.contains("unknown"));
        }
    }

    public static class ToolDef {
        public String name = "";
        public String description = "";
        public JSONObject inputSchema = new JSONObject();
    }

    public static class CallResult {
        public boolean isError = false;
        public String text = "";
        public JSONObject raw = new JSONObject();
    }

    private static class Waiter {
        final CountDownLatch latch = new CountDownLatch(1);
        JSONObject message;
        McpException error;

        boolean await(int timeoutSec) {
            try {
                return latch.await(Math.max(1, timeoutSec), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        void complete(JSONObject msg) {
            message = msg;
            latch.countDown();
        }

        void fail(McpException e) {
            error = e;
            latch.countDown();
        }
    }

    private static class HttpReply {
        String body = "";
        JSONObject message;
    }

    private final McpConfig.Server server;
    private final AtomicInteger ids = new AtomicInteger(1);
    private final Object initLock = new Object();
    private final Map<Integer, Waiter> sseWaiters = new ConcurrentHashMap<>();

    private volatile boolean initialized = false;
    private volatile String sessionId = "";
    private volatile String protocolVersion = DEFAULT_PROTOCOL;

    private volatile String sseEndpoint = "";
    private volatile HttpURLConnection sseConnection;
    private volatile Thread sseThread;
    private volatile CountDownLatch sseEndpointLatch;
    private volatile boolean sseOpen = false;

    public McpClient(McpConfig.Server server) {
        this.server = server;
    }

    public McpConfig.Server config() { return server; }

    /* ================= API publik ================= */

    public List<ToolDef> listTools() throws Exception {
        ensureInitialized();
        List<ToolDef> out = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            JSONObject params = new JSONObject();
            if (cursor != null && !cursor.isEmpty()) params.put("cursor", cursor);
            JSONObject reply = request("tools/list", params, false, discoveryTimeout());
            JSONObject result = reply.optJSONObject("result");
            JSONArray arr = result == null ? null : result.optJSONArray("tools");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject t = arr.optJSONObject(i);
                    if (t == null) continue;
                    ToolDef d = new ToolDef();
                    d.name = t.optString("name", "");
                    d.description = t.optString("description", "");
                    JSONObject schema = t.optJSONObject("inputSchema");
                    if (schema == null) {
                        Object raw = t.opt("inputSchema");
                        if (raw instanceof String) {
                            Object parsed = LooseJson.parse((String) raw);
                            if (parsed instanceof JSONObject) schema = (JSONObject) parsed;
                        }
                    }
                    d.inputSchema = schema == null ? new JSONObject() : schema;
                    if (!d.name.isEmpty()) out.add(d);
                }
            }
            String next = result == null ? "" : result.optString("nextCursor", "");
            if (next == null || next.isEmpty()) break;
            cursor = next;
        }
        return out;
    }

    public CallResult callTool(String name, JSONObject arguments) throws Exception {
        ensureInitialized();
        JSONObject params = new JSONObject();
        params.put("name", name);
        params.put("arguments", arguments == null ? new JSONObject() : arguments);
        JSONObject reply = request("tools/call", params, false);
        JSONObject result = reply.optJSONObject("result");
        return toCallResult(result);
    }

    public void shutdown() {
        synchronized (initLock) {
            initialized = false;
            sessionId = "";
            closeSse();
        }
    }

    /* ================= Inisialisasi ================= */

    private void ensureInitialized() throws Exception {
        synchronized (initLock) {
            if (initialized) return;
            Exception last = null;
            String[] versions = new String[]{DEFAULT_PROTOCOL, FALLBACK_PROTOCOL};
            for (String ver : versions) {
                sessionId = "";
                protocolVersion = ver;
                try {
                    JSONObject params = new JSONObject();
                    params.put("protocolVersion", ver);
                    params.put("capabilities", new JSONObject());
                    JSONObject info = new JSONObject();
                    info.put("name", CLIENT_NAME);
                    info.put("version", CLIENT_VERSION);
                    params.put("clientInfo", info);

                    JSONObject reply = rpc("initialize", params, false, discoveryTimeout());
                    JSONObject result = reply.optJSONObject("result");
                    if (result == null) throw new McpException(0, 0, "Respons initialize MCP tidak valid");

                    String negotiated = result.optString("protocolVersion", ver);
                    if (negotiated != null && !negotiated.isEmpty()) protocolVersion = negotiated;
                    initialized = true;

                    JSONObject note = new JSONObject();
                    note.put("jsonrpc", "2.0");
                    note.put("method", "notifications/initialized");
                    try {
                        rpcRaw(note.toString(), -1, true);
                    } catch (Exception ignored) {
                        // Beberapa server lama tidak menerima notifikasi; tidak fatal.
                    }
                    Util.log("MCP terhubung: " + server.displayName() + " (" + protocolVersion + ")");
                    return;
                } catch (Exception e) {
                    last = e;
                    initialized = false;
                    closeSse();
                    if (e instanceof McpException) {
                        McpException me = (McpException) e;
                        if (me.httpCode == 401 || me.httpCode == 403) throw e;
                    }
                }
            }
            throw last == null ? new McpException("Gagal initialize MCP") : last;
        }
    }

    private JSONObject request(String method, JSONObject params, boolean notification) throws Exception {
        return request(method, params, notification, timeout());
    }

    private JSONObject request(String method, JSONObject params, boolean notification, int timeoutSec) throws Exception {
        ensureInitialized();
        try {
            return rpc(method, params, notification, timeoutSec);
        } catch (McpException e) {
            if (!notification && e.retryableSessionError()) {
                Util.log("Sesi MCP kedaluwarsa, mencoba inisialisasi ulang: " + server.displayName());
                synchronized (initLock) {
                    initialized = false;
                    sessionId = "";
                    closeSse();
                }
                ensureInitialized();
                return rpc(method, params, notification, timeoutSec);
            }
            throw e;
        }
    }

    private JSONObject rpc(String method, JSONObject params, boolean notification, int timeoutSec) throws Exception {
        int id = notification ? -1 : ids.getAndIncrement();
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        if (!notification) req.put("id", id);
        req.put("method", method);
        if (params != null) req.put("params", params);
        return rpcRaw(req.toString(), id, notification, timeoutSec);
    }

    private JSONObject rpcRaw(String json, int id, boolean notification) throws Exception {
        return rpcRaw(json, id, notification, timeout());
    }

    private JSONObject rpcRaw(String json, int id, boolean notification, int timeoutSec) throws Exception {
        if (McpConfig.TRANSPORT_SSE.equals(server.transport)) {
            ensureSseOpen(timeoutSec);
            if (notification) {
                ssePost(json, timeoutSec);
                return new JSONObject();
            }
            Waiter waiter = new Waiter();
            sseWaiters.put(id, waiter);
            try {
                ssePost(json, timeoutSec);
                if (!waiter.await(timeoutSec)) {
                    throw new McpException("Waktu tunggu MCP habis (SSE): " + server.displayName());
                }
                if (waiter.error != null) throw waiter.error;
                if (waiter.message == null) throw new McpException("Respons MCP SSE kosong");
                return checkReply(waiter.message);
            } finally {
                sseWaiters.remove(id);
            }
        }

        HttpReply reply = httpPost(json, notification ? -1 : id, notification, timeoutSec);
        if (notification) return new JSONObject();
        JSONObject msg = reply.message != null ? reply.message : extractReply(reply.body, id);
        if (msg == null) throw new McpException("Respons JSON-RPC MCP tidak ditemukan");
        return checkReply(msg);
    }

    private JSONObject checkReply(JSONObject msg) throws McpException {
        JSONObject error = msg.optJSONObject("error");
        if (error != null) {
            int code = error.optInt("code", 0);
            String message = error.optString("message", "Kesalahan MCP");
            throw new McpException(0, code, message);
        }
        return msg;
    }

    private int timeout() {
        return McpConfig.clampTimeout(server.timeoutSec);
    }

    private int discoveryTimeout() {
        return Math.min(timeout(), 8);
    }

    /* ================= Transport HTTP ================= */

    private HttpReply httpPost(String json, int expectedId, boolean notification, int timeoutSec) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = openPost(server.url);
            conn.setConnectTimeout(timeoutSec * 1000);
            conn.setReadTimeout(timeoutSec * 1000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json, text/event-stream");
            conn.setRequestProperty("User-Agent", CLIENT_NAME + "/" + CLIENT_VERSION);
            applyUserHeaders(conn);
            if (!sessionId.isEmpty()) conn.setRequestProperty("Mcp-Session-Id", sessionId);
            if (initialized) conn.setRequestProperty("MCP-Protocol-Version", protocolVersion);

            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
                os.flush();
            }

            int code = conn.getResponseCode();
            String sid = conn.getHeaderField("Mcp-Session-Id");
            if (sid != null && !sid.trim().isEmpty()) sessionId = sid.trim();
            String ct = conn.getContentType();
            boolean sse = ct != null && ct.toLowerCase(java.util.Locale.ROOT).contains("text/event-stream");

            if (code < 200 || code >= 300) {
                String body = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                throw new McpException(code, 0, "HTTP " + code + ": " + brief(body));
            }

            HttpReply reply = new HttpReply();
            if (notification) {
                drain(conn.getInputStream());
                return reply;
            }
            if (sse) {
                reply.message = readSseReply(conn.getInputStream(), expectedId);
            } else {
                reply.body = readAll(conn.getInputStream());
            }
            return reply;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection openPost(String url) throws IOException {
        URL u = new URL(url);
        String protocol = u.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            throw new IOException("URL MCP harus http atau https");
        }
        return (HttpURLConnection) u.openConnection();
    }

    private JSONObject readSseReply(InputStream in, int expectedId) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) {
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    JSONObject msg = parseSseMessage(data.toString(), expectedId);
                    data.setLength(0);
                    if (msg != null) return msg;
                }
                continue;
            }
            if (line.startsWith(":")) continue;
            if (line.startsWith("data:")) {
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(5).trim());
            }
        }
        if (data.length() > 0) {
            JSONObject msg = parseSseMessage(data.toString(), expectedId);
            if (msg != null) return msg;
        }
        throw new McpException("Aliran SSE MCP berakhir tanpa respons");
    }

    private JSONObject parseSseMessage(String data, int expectedId) {
        try {
            String t = data.trim();
            if (t.isEmpty()) return null;
            if (t.startsWith("[")) {
                JSONArray arr = new JSONArray(t);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && matchesId(o, expectedId)) return o;
                }
                return null;
            }
            JSONObject o = new JSONObject(t);
            if (matchesId(o, expectedId)) return o;
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean matchesId(JSONObject o, int id) {
        if (!o.has("id")) return false;
        return String.valueOf(id).equals(String.valueOf(o.opt("id")));
    }

    private static JSONObject extractReply(String body, int id) {
        if (body == null) return null;
        String t = body.trim();
        if (t.isEmpty()) return null;
        try {
            if (t.startsWith("[")) {
                JSONArray arr = new JSONArray(t);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && matchesId(o, id)) return o;
                }
                return null;
            }
            JSONObject o = new JSONObject(t);
            if (matchesId(o, id) || (!o.has("id") && o.has("result"))) return o;
            return o;
        } catch (Exception ignored) {
            return null;
        }
    }

    /* ================= Transport SSE lama ================= */

    private synchronized void ensureSseOpen(int timeoutSec) throws Exception {
        if (sseOpen && sseEndpoint != null && !sseEndpoint.isEmpty() && sseThread != null && sseThread.isAlive()) {
            return;
        }
        closeSse();
        sseEndpointLatch = new CountDownLatch(1);
        HttpURLConnection conn = (HttpURLConnection) new URL(server.url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(timeoutSec * 1000);
        conn.setReadTimeout(Math.max(30, timeoutSec) * 1000);
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setRequestProperty("Cache-Control", "no-cache");
        conn.setRequestProperty("User-Agent", CLIENT_NAME + "/" + CLIENT_VERSION);
        applyUserHeaders(conn);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new McpException(code, 0, "HTTP " + code + " saat membuka SSE MCP");
        }
        sseConnection = conn;
        sseOpen = true;
        final InputStream in = conn.getInputStream();
        final CountDownLatch latch = sseEndpointLatch;
        sseThread = new Thread(() -> sseLoop(in, latch), "mcp-sse-" + server.id);
        sseThread.setDaemon(true);
        sseThread.start();

        boolean got = latch.await(Math.max(5, timeoutSec), TimeUnit.SECONDS);
        if (!got || sseEndpoint == null || sseEndpoint.isEmpty()) {
            closeSse();
            throw new McpException("Server MCP tidak mengirim endpoint SSE");
        }
    }

    private void sseLoop(InputStream in, CountDownLatch endpointLatch) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String event = "";
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) {
                    dispatchSse(event, data.toString(), endpointLatch);
                    event = "";
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith(":")) continue;
                if (line.startsWith("event:")) event = line.substring(6).trim();
                else if (line.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    data.append(line.substring(5).trim());
                }
            }
            dispatchSse(event, data.toString(), endpointLatch);
        } catch (Exception ignored) {
            // koneksi ditutup / gagal, ditangani di akhir
        } finally {
            sseOpen = false;
            sseEndpoint = "";
            if (endpointLatch.getCount() > 0) endpointLatch.countDown();
            McpException error = new McpException("Koneksi SSE MCP terputus");
            for (Waiter w : sseWaiters.values()) w.fail(error);
            sseWaiters.clear();
            try { if (br != null) br.close(); } catch (Exception ignored) {}
        }
    }

    private void dispatchSse(String event, String data, CountDownLatch endpointLatch) {
        if (data == null || data.trim().isEmpty()) return;
        if ("endpoint".equalsIgnoreCase(event)) {
            try {
                URL base = new URL(server.url);
                URL endpoint = new URL(base, data.trim());
                sseEndpoint = endpoint.toString();
                if (endpointLatch != null) endpointLatch.countDown();
            } catch (Exception ignored) {}
            return;
        }
        try {
            String t = data.trim();
            if (t.startsWith("[")) {
                JSONArray arr = new JSONArray(t);
                for (int i = 0; i < arr.length(); i++) dispatchSseObject(arr.optJSONObject(i));
            } else {
                dispatchSseObject(new JSONObject(t));
            }
        } catch (Exception ignored) {}
    }

    private void dispatchSseObject(JSONObject o) {
        if (o == null) return;
        if (!o.has("id")) return;
        int id;
        try {
            id = Integer.parseInt(String.valueOf(o.opt("id")));
        } catch (Exception e) {
            return;
        }
        Waiter w = sseWaiters.get(id);
        if (w != null) w.complete(o);
    }

    private void ssePost(String json, int timeoutSec) throws Exception {
        if (sseEndpoint == null || sseEndpoint.isEmpty()) {
            throw new McpException("Endpoint SSE MCP belum siap");
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(sseEndpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutSec * 1000);
            conn.setReadTimeout(timeoutSec * 1000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", CLIENT_NAME + "/" + CLIENT_VERSION);
            applyUserHeaders(conn);
            if (!sessionId.isEmpty()) conn.setRequestProperty("Mcp-Session-Id", sessionId);
            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
                os.flush();
            }
            int code = conn.getResponseCode();
            String sid = conn.getHeaderField("Mcp-Session-Id");
            if (sid != null && !sid.trim().isEmpty()) sessionId = sid.trim();
            if (code < 200 || code >= 300) {
                String body = readAll(conn.getErrorStream());
                throw new McpException(code, 0, "HTTP " + code + " saat POST SSE MCP: " + brief(body));
            }
            drain(conn.getInputStream());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private synchronized void closeSse() {
        sseOpen = false;
        sseEndpoint = "";
        HttpURLConnection conn = sseConnection;
        sseConnection = null;
        if (conn != null) {
            try { conn.disconnect(); } catch (Exception ignored) {}
        }
        Thread t = sseThread;
        sseThread = null;
        if (t != null) t.interrupt();
        McpException error = new McpException("Koneksi SSE MCP ditutup");
        for (Waiter w : sseWaiters.values()) w.fail(error);
        sseWaiters.clear();
    }

    /* ================= Util ================= */

    private void applyUserHeaders(HttpURLConnection conn) {
        JSONObject h = server.headers;
        if (h == null) return;
        Iterator<String> it = h.keys();
        while (it.hasNext()) {
            String k = it.next();
            String v = h.optString(k, "");
            if (k == null || k.trim().isEmpty() || v.isEmpty()) continue;
            try { conn.setRequestProperty(k.trim(), v); } catch (Exception ignored) {}
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try (InputStream input = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = input.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY) break;
                bos.write(buf, 0, n);
            }
            return bos.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static void drain(InputStream in) {
        if (in == null) return;
        try (InputStream input = in) {
            byte[] buf = new byte[4096];
            int total = 0;
            while (input.read(buf) > 0) {
                total += buf.length;
                if (total > 256 * 1024) break;
            }
        } catch (Exception ignored) {}
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }

    private CallResult toCallResult(JSONObject result) {
        CallResult cr = new CallResult();
        if (result == null) {
            cr.isError = true;
            cr.text = "Server MCP tidak mengembalikan hasil.";
            return cr;
        }
        cr.raw = result;
        cr.isError = result.optBoolean("isError", false);
        StringBuilder sb = new StringBuilder();
        JSONArray content = result.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject item = content.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "");
                if ("text".equals(type)) {
                    appendLine(sb, item.optString("text", ""));
                } else if ("resource".equals(type)) {
                    JSONObject res = item.optJSONObject("resource");
                    if (res != null) {
                        if (res.has("text")) appendLine(sb, res.optString("text", ""));
                        else appendLine(sb, "[sumber: " + res.optString("uri", "") + "]");
                    }
                } else if ("resource_link".equals(type)) {
                    appendLine(sb, "[tautan sumber: " + item.optString("uri", "") + "]");
                } else if ("image".equals(type) || "audio".equals(type)) {
                    appendLine(sb, "[media " + item.optString("mimeType", type) + "]");
                } else {
                    appendLine(sb, item.toString());
                }
                if (sb.length() >= MAX_TOOL_TEXT) break;
            }
        }
        if (sb.length() == 0) {
            JSONObject structured = result.optJSONObject("structuredContent");
            if (structured != null) sb.append(structured.toString());
            else if (result.has("content")) sb.append(result.opt("content"));
            else sb.append(result.toString());
        }
        String text = sb.toString();
        if (text.length() > MAX_TOOL_TEXT) {
            text = text.substring(0, MAX_TOOL_TEXT) + "\n...[hasil alat dipotong karena terlalu panjang]";
        }
        cr.text = text;
        return cr;
    }

    private static void appendLine(StringBuilder sb, String s) {
        if (s == null || s.isEmpty()) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append(s);
    }
}
