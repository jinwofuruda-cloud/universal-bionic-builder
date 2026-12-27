package com.hiweny.geminiagent;

import android.content.Context;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Kumpulan server MCP yang aktif beserta alat (tool) hasil penemuan.
 *
 * <p>Kelas ini menyimpan koneksi per server, memberi nama unik pada setiap alat
 * agar tidak bentrok dengan alat lain atau alat dari klien, dan menyediakan
 * mekanisme penyegaran daftar alat secara berkala.
 */
public final class McpRegistry implements AutoCloseable {

    private static final long REFRESH_MS = 5 * 60 * 1000L;
    private static final int MAX_NAME = 64;

    public static class ToolEntry {
        public final McpConfig.Server server;
        public final McpClient client;
        public final McpClient.ToolDef def;
        public final String qualifiedName;
        public final String originalName;

        ToolEntry(McpConfig.Server server, McpClient client, McpClient.ToolDef def,
                  String qualifiedName, String originalName) {
            this.server = server;
            this.client = client;
            this.def = def;
            this.qualifiedName = qualifiedName;
            this.originalName = originalName;
        }
    }

    private final Context context;
    private final Map<String, McpClient> clients = new LinkedHashMap<>();
    private volatile List<ToolEntry> tools = Collections.emptyList();
    private volatile Map<String, ToolEntry> byName = Collections.emptyMap();
    private String fingerprint = "";
    private long lastRefresh = 0L;
    private final Object refreshLock = new Object();
    private volatile boolean refreshing = false;
    private final Map<String, Long> serverFailUntil = new LinkedHashMap<>();
    private static final long FAIL_BACKOFF_MS = 2 * 60 * 1000L;

    public McpRegistry(Context context) {
        this.context = context != null ? context.getApplicationContext() : null;
    }

    public List<ToolEntry> tools() {
        return tools;
    }

    public ToolEntry find(String name) {
        if (name == null) return null;
        String clean = name.trim();
        if (clean.isEmpty()) return null;

        ToolEntry direct = byName.get(clean);
        if (direct != null) return direct;

        for (Map.Entry<String, ToolEntry> e : byName.entrySet()) {
            if (e.getKey().equalsIgnoreCase(clean)) return e.getValue();
        }

        for (ToolEntry entry : tools) {
            if (entry.originalName.equalsIgnoreCase(clean)) return entry;
        }

        String cleanNorm = clean.replace('-', '_');
        String cleanLow = cleanNorm.toLowerCase(Locale.ROOT);
        String cleanNoMcp = cleanLow.startsWith("mcp_") ? cleanLow.substring(4) : cleanLow;

        for (ToolEntry entry : tools) {
            String qNorm = entry.qualifiedName.replace('-', '_').toLowerCase(Locale.ROOT);
            String qNoMcp = qNorm.startsWith("mcp_") ? qNorm.substring(4) : qNorm;
            String origNorm = entry.originalName.replace('-', '_').toLowerCase(Locale.ROOT);

            if (qNorm.endsWith("_" + cleanLow) || qNoMcp.equals(cleanNoMcp) || qNoMcp.endsWith("_" + cleanNoMcp)
                    || cleanLow.endsWith("_" + origNorm) || origNorm.equals(cleanNoMcp)) {
                return entry;
            }
        }

        // Aliases for workspace & container tools
        if ("proot".equalsIgnoreCase(clean) || "proot_exec".equalsIgnoreCase(clean)
                || "shell".equalsIgnoreCase(clean) || "bash".equalsIgnoreCase(clean)
                || "exec".equalsIgnoreCase(clean) || "terminal".equalsIgnoreCase(clean)
                || "linux_exec".equalsIgnoreCase(clean)) {
            ToolEntry de = byName.get("run_command");
            if (de == null) de = byName.get("debian_exec");
            if (de != null) return de;
        }
        if ("read_file".equalsIgnoreCase(clean) || "cat".equalsIgnoreCase(clean)) {
            ToolEntry vf = byName.get("view_file");
            if (vf != null) return vf;
        }
        if ("ls".equalsIgnoreCase(clean) || "dir".equalsIgnoreCase(clean)) {
            ToolEntry ld = byName.get("list_dir");
            if (ld != null) return ld;
        }
        if ("write_file".equalsIgnoreCase(clean) || "create_file".equalsIgnoreCase(clean)) {
            ToolEntry wf = byName.get("write_to_file");
            if (wf != null) return wf;
        }
        if ("rm".equalsIgnoreCase(clean) || "remove_file".equalsIgnoreCase(clean)) {
            ToolEntry df = byName.get("delete_file");
            if (df != null) return df;
        }
        if ("edit_file".equalsIgnoreCase(clean) || "patch_file".equalsIgnoreCase(clean)) {
            ToolEntry rf = byName.get("replace_file_content");
            if (rf != null) return rf;
        }
        if ("multi_replace".equalsIgnoreCase(clean) || "multi_edit".equalsIgnoreCase(clean)) {
            ToolEntry mrf = byName.get("multi_replace_file_content");
            if (mrf != null) return mrf;
        }
        if ("compile".equalsIgnoreCase(clean) || "build".equalsIgnoreCase(clean)
                || "build_applet".equalsIgnoreCase(clean)) {
            ToolEntry ca = byName.get("compile_applet");
            if (ca != null) return ca;
        }
        if ("lint".equalsIgnoreCase(clean) || "check_syntax".equalsIgnoreCase(clean)) {
            ToolEntry la = byName.get("lint_applet");
            if (la != null) return la;
        }
        if ("debian".equalsIgnoreCase(clean) || "debian_check".equalsIgnoreCase(clean)
                || "proot_status".equalsIgnoreCase(clean) || "container_status".equalsIgnoreCase(clean)) {
            ToolEntry ds = byName.get("debian_status");
            if (ds != null) return ds;
        }
        return null;
    }

    /**
     * Menyegarkan daftar alat bila perlu. Tidak pernah melempar exception:
     * server yang gagal hanya dilewati dan dicatat di log.
     */
    public List<ToolEntry> ensureTools(boolean force) {
        if (context != null && !McpConfig.isEnabled(context)) {
            synchronized (refreshLock) {
                closeAll();
                tools = Collections.emptyList();
                byName = Collections.emptyMap();
                fingerprint = "";
                lastRefresh = System.currentTimeMillis();
            }
            return tools;
        }

        List<McpConfig.Server> servers = context != null ? McpConfig.enabledServers(context) : Collections.emptyList();
        String fp = McpConfig.fingerprint(servers);
        long now = System.currentTimeMillis();
        boolean stale = force || now - lastRefresh > REFRESH_MS || !fp.equals(fingerprint);
        if (!stale) return tools;

        if (!force) {
            triggerRefresh(servers, fp);
            return tools;
        }

        synchronized (refreshLock) {
            long now2 = System.currentTimeMillis();
            if (!force && now2 - lastRefresh <= REFRESH_MS && fp.equals(fingerprint)) return tools;
            return refreshNow(servers, fp);
        }
    }

    private void triggerRefresh(final List<McpConfig.Server> servers, final String fp) {
        if (refreshing) return;
        refreshing = true;
        new Thread(() -> {
            try {
                refreshNow(servers, fp);
            } catch (Throwable t) {
                Util.log("Refresh MCP gagal: " + t.getMessage());
            } finally {
                refreshing = false;
            }
        }, "mcp-refresh").start();
    }

    private List<ToolEntry> refreshNow(List<McpConfig.Server> servers, String fp) {
        synchronized (refreshLock) {
            long now = System.currentTimeMillis();


        if (!fp.equals(fingerprint)) {
            closeAll();
            fingerprint = fp;
        }

        Map<String, McpClient> nextClients = new LinkedHashMap<>();
        for (McpConfig.Server server : servers) {
            McpClient client = clients.get(server.id);
            if (client == null) client = new McpClient(server);
            nextClients.put(server.id, client);
        }
        for (Map.Entry<String, McpClient> e : clients.entrySet()) {
            if (!nextClients.containsKey(e.getKey())) {
                try { e.getValue().shutdown(); } catch (Exception ignored) {}
            }
        }
        clients.clear();
        clients.putAll(nextClients);

        List<ToolEntry> found = new ArrayList<>();
        Map<String, ToolEntry> index = new LinkedHashMap<>();
        Map<String, Integer> prefixUses = new LinkedHashMap<>();

        // 1. IN-APP SYSTEM & DEBIAN CONTAINER TOOLS (HIGHEST PRIORITY)
        McpConfig.Server inAppConfig = new McpConfig.Server();
        inAppConfig.id = "builtin_geminiagent";
        inAppConfig.name = "GEMINIAGENT Internal";
        inAppConfig.prefix = "geminiagent";
        inAppConfig.enabled = true;

        try {
            String listJson = inAppServer.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
            JSONObject respObj = new JSONObject(listJson);
            JSONObject res = respObj.optJSONObject("result");
            org.json.JSONArray list = res != null ? res.optJSONArray("tools") : null;
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject t = list.optJSONObject(i);
                    if (t == null) continue;
                    McpClient.ToolDef def = new McpClient.ToolDef();
                    def.name = t.optString("name");
                    def.description = t.optString("description");
                    def.inputSchema = t.optJSONObject("inputSchema");

                    String qName = def.name; // Keep canonical name (debian_exec, debian_status, etc.)
                    ToolEntry entry = new ToolEntry(inAppConfig, null, def, qName, def.name);
                    found.add(entry);
                    index.put(qName, entry);
                    index.put("mcp_" + def.name, entry);
                    index.put("mcp_geminiagent_" + def.name, entry);
                }
            }
        } catch (Exception e) {
            Util.log("Gagal memuat alat in-app MCP: " + e.getMessage());
        }

        int okServers = 0;

        // 2. EXTERNAL MCP SERVERS (MT Manager, TT, etc.)
        for (McpConfig.Server server : servers) {
            McpClient client = clients.get(server.id);
            if (client == null) continue;

            Long failUntil = serverFailUntil.get(server.id);
            if (failUntil != null && failUntil > System.currentTimeMillis()) {
                Util.log("Lewati MCP " + server.displayName() + " (backoff)");
                continue;
            }

            List<McpClient.ToolDef> defs;
            try {
                defs = client.listTools();
                okServers++;
                serverFailUntil.remove(server.id);
            } catch (Exception e) {
                serverFailUntil.put(server.id, System.currentTimeMillis() + FAIL_BACKOFF_MS);
                Util.log("Gagal memuat alat MCP " + server.displayName() + ": " + e.getMessage());
                continue;
            }
            String base = basePrefix(server);
            int count = 0;
            while (prefixUses.containsKey(base + "#" + count)) count++;
            prefixUses.put(base + "#" + count, 1);
            if (count > 0) {
                String suffix = sanitize(server.id.length() >= 4 ? server.id.substring(0, 4) : server.id);
                if (suffix.isEmpty()) suffix = "n" + count;
                base = sanitize(base + "_" + suffix);
                if (base.isEmpty()) base = "server" + count;
            }
            for (McpClient.ToolDef def : defs) {
                String original = def.name == null ? "" : def.name.trim();
                if (original.isEmpty()) continue;
                String name = qualified(base, original);
                int dup = 2;
                while (index.containsKey(name)) {
                    name = qualified(base, original + "_" + dup);
                    dup++;
                }
                ToolEntry entry = new ToolEntry(server, client, def, name, original);
                found.add(entry);
                index.put(name, entry);
            }
        }

        tools = Collections.unmodifiableList(found);
        byName = Collections.unmodifiableMap(index);
        lastRefresh = now;
        if (!found.isEmpty()) {
            Util.log("MCP siap: " + found.size() + " alat dari " + okServers + " server eksternal");
        }
        return tools;
        }
    }

    private final McpServer inAppServer = new McpServer();

    public McpClient.CallResult call(ToolEntry entry, JSONObject arguments) throws Exception {
        if (entry == null) throw new McpClient.McpException("Alat MCP tidak dikenal");
        if (entry.client == null || "builtin_geminiagent".equals(entry.server.id)) {
            return callInAppServer(entry.originalName, arguments);
        }
        return entry.client.callTool(entry.originalName, arguments);
    }

    private McpClient.CallResult callInAppServer(String toolName, JSONObject arguments) throws Exception {
        JSONObject rpc = new JSONObject();
        rpc.put("jsonrpc", "2.0");
        rpc.put("id", 1);
        rpc.put("method", "tools/call");
        JSONObject params = new JSONObject();
        params.put("name", toolName);
        params.put("arguments", arguments == null ? new JSONObject() : arguments);
        rpc.put("params", params);
        String resp = inAppServer.handle(rpc.toString());

        JSONObject r = new JSONObject(resp);
        JSONObject res = r.optJSONObject("result");
        McpClient.CallResult cr = new McpClient.CallResult();
        cr.raw = r;
        if (res != null) {
            cr.isError = res.optBoolean("isError", false);
            org.json.JSONArray content = res.optJSONArray("content");
            if (content != null && content.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject item = content.optJSONObject(i);
                    if (item != null && "text".equals(item.optString("type"))) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(item.optString("text"));
                    }
                }
                cr.text = sb.toString();
            }
        } else if (r.has("error")) {
            cr.isError = true;
            JSONObject err = r.optJSONObject("error");
            cr.text = err != null ? err.optString("message", "Galat internal MCP") : "Galat MCP";
        }
        return cr;
    }

    public synchronized void closeAll() {
        for (McpClient c : clients.values()) {
            try { c.shutdown(); } catch (Exception ignored) {}
        }
        clients.clear();
    }

    @Override
    public void close() {
        closeAll();
    }

    /* ================= Penamaan ================= */

    private String basePrefix(McpConfig.Server server) {
        String p = server.prefix == null ? "" : server.prefix.trim();
        if (p.isEmpty()) p = server.displayName();
        p = sanitize(p.toLowerCase(Locale.ROOT));
        if (p.isEmpty()) p = "server";
        if (p.length() > 24) p = p.substring(0, 24);
        return p;
    }

    private static String qualified(String prefix, String tool) {
        String t = sanitize(tool);
        if (t.isEmpty()) t = "tool";
        String full = "mcp_" + prefix + "_" + t;
        if (full.length() > MAX_NAME) {
            int keep = MAX_NAME - ("mcp_" + prefix + "_").length();
            if (keep < 1) keep = 1;
            full = "mcp_" + prefix + "_" + t.substring(0, Math.min(t.length(), keep));
            if (full.length() > MAX_NAME) full = full.substring(0, MAX_NAME);
        }
        return full;
    }

    private static String sanitize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else if (c == ' ' || c == '.' || c == '/' || c == ':') {
                sb.append('_');
            }
        }
        String s = sb.toString();
        while (s.contains("__")) s = s.replace("__", "_");
        if (s.startsWith("_")) s = s.substring(1);
        if (s.endsWith("_") && s.length() > 1) s = s.substring(0, s.length() - 1);
        return s;
    }
}
