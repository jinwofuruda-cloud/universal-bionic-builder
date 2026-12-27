package com.hiweny.geminiagent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Konfigurasi server MCP (Model Context Protocol) yang dipilih pengguna.
 *
 * <p>Data disimpan sebagai JSON di SharedPreferences agar mudah diedit dari UI.
 * Mendukung transport Streamable HTTP (default) dan SSE lama.
 */
public final class McpConfig {

    private McpConfig() {}

    public static final String KEY_SERVERS = "mcp_servers";
    public static final String KEY_ENABLED = "mcp_enabled";
    public static final String KEY_AUTO = "mcp_auto";
    public static final String KEY_MAX_ROUNDS = "mcp_max_rounds";

    public static final String TRANSPORT_HTTP = "http";
    public static final String TRANSPORT_SSE = "sse";

    public static class Server {
        public String id = "";
        public String name = "";
        public String url = "";
        public String transport = TRANSPORT_HTTP;
        public JSONObject headers = new JSONObject();
        public boolean enabled = true;
        public int timeoutSec = 30;
        public String prefix = "";

        public Server() {
            id = newId();
        }

        public static Server fromJson(JSONObject o) {
            Server s = new Server();
            if (o == null) return s;
            s.id = o.optString("id", s.id);
            s.name = o.optString("name", "MCP");
            s.url = o.optString("url", "");
            s.transport = o.optString("transport", TRANSPORT_HTTP);
            if (!TRANSPORT_SSE.equalsIgnoreCase(s.transport)) s.transport = TRANSPORT_HTTP;
            s.enabled = o.optBoolean("enabled", true);
            s.timeoutSec = clampTimeout(o.optInt("timeoutSec", 30));
            s.prefix = o.optString("prefix", "");
            JSONObject h = o.optJSONObject("headers");
            s.headers = h == null ? new JSONObject() : h;
            return s;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("url", url);
                o.put("transport", transport);
                o.put("headers", headers == null ? new JSONObject() : headers);
                o.put("enabled", enabled);
                o.put("timeoutSec", timeoutSec);
                o.put("prefix", prefix);
            } catch (Exception ignored) {}
            return o;
        }

        public String displayName() {
            String n = name == null ? "" : name.trim();
            if (n.isEmpty()) n = url == null ? "MCP" : url;
            return n;
        }

        public String fingerprint() {
            return id + "|" + url + "|" + transport + "|" + enabled + "|"
                    + timeoutSec + "|" + prefix + "|" + (headers == null ? "" : headers.toString());
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static SharedPreferences prefs(Context ctx) {
        return Util.prefs(ctx);
    }

    public static List<Server> load(Context ctx) {
        List<Server> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_SERVERS, "[]");
        try {
            JSONArray arr = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) out.add(Server.fromJson(o));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static void save(Context ctx, List<Server> servers) {
        JSONArray arr = new JSONArray();
        if (servers != null) {
            for (Server s : servers) {
                if (s != null) arr.put(s.toJson());
            }
        }
        prefs(ctx).edit().putString(KEY_SERVERS, arr.toString()).apply();
    }

    public static List<Server> enabledServers(Context ctx) {
        List<Server> out = new ArrayList<>();
        for (Server s : load(ctx)) {
            if (s.enabled && s.url != null && !s.url.trim().isEmpty()) out.add(s);
        }
        return out;
    }

    public static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, true);
    }

    public static boolean autoExecute(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO, true);
    }

    public static int maxRounds(Context ctx) {
        int v = prefs(ctx).getInt(KEY_MAX_ROUNDS, 25);
        return Math.max(1, Math.min(100, v));
    }

    public static int clampTimeout(int sec) {
        return Math.max(5, Math.min(180, sec));
    }

    public static String fingerprint(List<Server> servers) {
        StringBuilder sb = new StringBuilder();
        if (servers != null) {
            for (Server s : servers) {
                if (s != null) sb.append(s.fingerprint()).append('\n');
            }
        }
        return sb.toString();
    }
}
