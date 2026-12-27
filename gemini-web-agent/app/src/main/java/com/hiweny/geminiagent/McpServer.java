package com.hiweny.geminiagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-app built-in MCP server (Model Context Protocol, JSON-RPC 2.0 over HTTP).
 *
 * The dsmcp-framework blueprint provides the *standalone* stdio variant
 * (mcp-service/com/geminiagent/mcp). This class is the same protocol + tool
 * dispatch, but the engine is NOT an HTTP loopback: it drives the app's
 * own WebView bridge (GeminiController) directly, so external MCP
 * clients (Claude Desktop, VS Code, Termux, ...) can talk to the app
 * through a single route:
 *
 *     POST http://127.0.0.1:{port}/mcp        (JSON-RPC, application/json)
 *
 * Supported methods: initialize, notifications/initialized, ping,
 * tools/list, tools/call.
 *
 * Tools mirror the geminiagent_* set of the standalone service:
 *   geminiagent_status / geminiagent_new_session / geminiagent_chat /
 *   geminiagent_history / geminiagent_delete_session / geminiagent_agent
 */
public final class McpServer {

    public static final String PROTOCOL_VERSION = "2025-06-18";
    public static final String SERVER_NAME = "geminiagent-mcp-inapp";
    public static final String SERVER_VERSION = "1.0.0";

    private static final int MAX_STEPS_CAP = 20;
    private static final int RESULT_CLIP = 1500;
    private static final int MAX_SESSION_MSGS = 40;
    private static final int CHAT_TIMEOUT_SEC = 300;

    /** sessionId -> conversation messages (OpenAI message format, kept for context). */
    private final Map<String, JSONArray> sessions = new ConcurrentHashMap<>();

    /** Handle one decoded JSON-RPC message. Returns response JSON string, or null for notifications. */
    public String handle(String rawJson) {
        try {
            JSONObject m;
            try { m = new JSONObject(rawJson); } catch (Exception e) {
                return rpc(0, null, errObj(-32700, "Parse error: " + e.getMessage())).toString();
            }
            String method = m.optString("method", "");
            int id = m.optInt("id", 0);
            JSONObject params = m.optJSONObject("params");
            if (params == null) params = new JSONObject();

            switch (method) {
                case "initialize":
                    return rpc(id, new JSONObject()
                            .put("protocolVersion", PROTOCOL_VERSION)
                            .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                            .put("serverInfo", new JSONObject().put("name", SERVER_NAME).put("version", SERVER_VERSION))).toString();
                case "ping":
                    return rpc(id, new JSONObject()).toString();
                case "notifications/initialized":
                    return null;
                case "tools/list":
                    return rpc(id, new JSONObject().put("tools", toolList())).toString();
                case "tools/call":
                    return handleToolCall(id, params);
                default:
                    if (m.has("id")) {
                        return rpc(id, null, errObj(-32601, "Method not found: " + method)).toString();
                    }
                    return null;
            }
        } catch (Exception e) {
            return safeErrorString(e);
        }
    }

    private static String safeErrorString(Exception e) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            o.put("id", 0);
            JSONObject err = new JSONObject();
            err.put("code", -32603);
            err.put("message", String.valueOf(e.getMessage()));
            o.put("error", err);
            return o.toString();
        } catch (Exception ignored) {
            return "{\"jsonrpc\":\"2.0\",\"id\":0,\"error\":{\"code\":-32603,\"message\":\"internal error\"}}";
        }
    }

    private String handleToolCall(int id, JSONObject params) throws Exception {
        String name = params.optString("name", "");
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) args = new JSONObject();
        JSONObject payload;
        boolean known = true;
        switch (name) {
            case "geminiagent_status":         payload = toolStatus(); break;
            case "geminiagent_new_session":    payload = toolNewSession(); break;
            case "geminiagent_chat":           payload = toolChat(args); break;
            case "geminiagent_history":        payload = toolHistory(args); break;
            case "geminiagent_delete_session": payload = toolDeleteSession(args); break;
            case "geminiagent_agent":          payload = toolAgent(args); break;
            case "debian_exec":           payload = toolDebianExec(args); break;
            case "debian_status":         payload = toolDebianStatus(); break;
            case "debian_install":        payload = toolDebianInstall(args); break;
            case "debian_write_file":          payload = toolDebianWriteFile(args); break;
            case "debian_read_file":           payload = toolDebianReadFile(args); break;
            // Workspace & file AI agent tools
            case "view_file":                  payload = toolViewFile(args); break;
            case "list_dir":                   payload = toolListDir(args); break;
            case "write_to_file":              payload = toolWriteToFile(args); break;
            case "delete_file":                payload = toolDeleteFile(args); break;
            case "replace_file_content":       payload = toolReplaceFileContent(args); break;
            case "multi_replace_file_content": payload = toolMultiReplaceFileContent(args); break;
            // Code & build AI agent tools
            case "run_command":                payload = toolDebianExec(args); break;
            case "compile_applet":             payload = toolCompileApplet(args); break;
            case "lint_applet":                payload = toolLintApplet(args); break;
            // Universal Bionic repo & self-healing tools
            case "pkg_install":                payload = toolPkgInstall(args); break;
            case "bionic_mount_repo":          payload = toolBionicMountRepo(args); break;
            case "bionic_repair":              payload = toolBionicRepair(); break;
            default:
                known = false;
                payload = new JSONObject();
                try {
                    payload.put("status", "error").put("message", "Unknown tool: " + name);
                } catch (Exception ignored) {}
                break;
        }
        if (!known) {
            return rpc(id, textResult(payload.toString(), true)).toString();
        }
        boolean isError = "error".equals(payload.optString("status")) || payload.optBoolean("isError", false);
        return rpc(id, textResult(payload.toString(), isError)).toString();
    }

    /* ---------------- tool implementations (engine = WebView bridge) ---------------- */

    private JSONObject toolStatus() throws Exception {
        JSONObject o = new JSONObject();
        o.put("status", "ok");
        o.put("bridge_attached", GeminiController.get().isAttached());
        o.put("page_ready", WebHost.isReady());
        if (!GeminiController.get().isAttached()) {
            o.put("status", "error");
            o.put("message", "Jembatan web belum siap: biarkan App berjalan dan masuk ke situs Gemini di halaman Obrolan.");
        }
        return o;
    }

    private JSONObject toolNewSession() throws Exception {
        String sid = "s-" + Long.toHexString(System.nanoTime());
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system")
                .put("content", "You are a helpful assistant reached through the geminiagent MCP bridge."));
        sessions.put(sid, msgs);
        return new JSONObject().put("ok", true).put("session_id", sid);
    }

    private JSONObject toolChat(JSONObject args) throws Exception {
        String sid = args.optString("session_id", "");
        String prompt = args.optString("prompt", "");
        if (prompt.isEmpty()) {
            return new JSONObject().put("ok", false).put("error", "empty prompt").put("status", "error");
        }
        if (!GeminiController.get().isAttached()) {
            return new JSONObject().put("ok", false)
                    .put("error", "Engine not attached: start the app and log into Gemini chat first.")
                    .put("status", "error");
        }

        JSONArray msgs = sessions.get(sid);
        boolean isNew = (msgs == null);
        if (isNew) {
            msgs = new JSONArray();
            JSONObject nc = GeminiController.get().newChat();
            if (nc.optBoolean("ok")) {
                try { Thread.sleep(600); } catch (InterruptedException ignored) {}
            }
        }
        msgs.put(new JSONObject().put("role", "user").put("content", prompt));

        String effectivePrompt = "[Instruksi Sistem] Jawab langsung sebagai asisten chat. Jangan memanggil alat apa pun dan jangan mengeluarkan markup tool call.\n\n" + prompt;
        JSONObject r = GeminiController.get().sendPrompt(effectivePrompt, null, CHAT_TIMEOUT_SEC);
        String rawContent = r.optString("content", "");
        String thinking0 = r.optString("thinking", "");
        if (!r.optBoolean("ok", false)) {
            String errMsg = r.optString("error", "engine error");
            return new JSONObject().put("ok", false).put("error", errMsg).put("status", "error");
        }
        OpenAiAdapter.ChatResult cr = OpenAiAdapter.process(thinking0, rawContent);
        String content = cr.content == null ? "" : cr.content.trim();
        if (content.isEmpty() && cr.toolCalls != null && cr.toolCalls.length() > 0) {
            return new JSONObject().put("ok", false)
                    .put("error", "Model returned tool calls instead of text")
                    .put("status", "error");
        }
        if (content.isEmpty()) {
            return new JSONObject().put("ok", false).put("error", "empty reply").put("status", "error");
        }
        msgs.put(new JSONObject().put("role", "assistant").put("content", content));
        // context discipline: trim oldest non-system messages
        while (msgs.length() > MAX_SESSION_MSGS) {
            Object first = msgs.opt(0);
            if (first instanceof JSONObject && "system".equals(((JSONObject) first).optString("role"))) break;
            msgs.remove(0);
        }
        if (!sid.isEmpty()) sessions.put(sid, msgs);

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("session_id", sid);
        out.put("content", content);
        out.put("thinking", r.optString("thinking", ""));
        out.put("recalled", r.optBoolean("recalled", false));
        return out;
    }

    private JSONObject toolHistory(JSONObject args) throws Exception {
        String sid = args.optString("session_id", "");
        JSONArray msgs = sessions.get(sid);
        if (msgs == null) {
            return new JSONObject().put("ok", false).put("error", "Unknown session: " + sid);
        }
        return new JSONObject().put("ok", true).put("session_id", sid).put("messages", msgs);
    }

    private JSONObject toolDeleteSession(JSONObject args) throws Exception {
        String sid = args.optString("session_id", "");
        if (sessions.remove(sid) != null) {
            return new JSONObject().put("ok", true).put("session_id", sid);
        }
        return new JSONObject().put("ok", false).put("error", "Unknown session: " + sid);
    }

    /* ---------------- agent (ported from dsmcp agent.py: plan -> execute -> synthesize) ---------------- */

    private JSONObject toolAgent(JSONObject args) throws Exception {
        String task = args.optString("task", "");
        int stepsMax = Math.max(1, Math.min(args.optInt("max_steps", 8), MAX_STEPS_CAP));
        boolean thinking = args.optBoolean("thinking", false);

        JSONObject trace = new JSONObject();
        if (task.trim().isEmpty()) {
            trace.put("status", "failed").put("error", "Agent: empty task").put("isError", true);
            return trace;
        }
        if (!GeminiController.get().isAttached()) {
            trace.put("status", "failed")
                    .put("error", "Engine not attached: start the app and log into Gemini chat first.");
            trace.put("isError", true);
            return trace;
        }
        String sid = toolNewSession().optString("session_id");
        trace.put("task", task).put("session_id", sid);

        // 1. PLAN
        JSONObject planRes = toolChat(new JSONObject()
                .put("session_id", sid)
                .put("prompt", "Break the TASK into a minimal ordered list of concrete steps (at most " + stepsMax + ").\n"
                        + "TASK: " + task + "\n"
                        + "Respond with ONLY a JSON array of short step strings."));
        JSONArray steps = extractJsonArray(planRes.optString("content", ""));
        boolean planFallback = false;
        if (steps == null || steps.length() == 0) {
            steps = new JSONArray().put(task);
            planFallback = true;
        }
        trace.put("plan", steps);
        trace.put("plan_fallback", planFallback);

        // 2. EXECUTE
        JSONArray results = new JSONArray();
        JSONArray stepsArr = new JSONArray();
        int ok = 0, failed = 0;
        for (int i = 0; i < steps.length(); i++) {
            String step = steps.optString(i, "");
            String sofar = results.length() == 0 ? "(none yet)" : results.toString();
            JSONObject r = toolChat(new JSONObject()
                    .put("session_id", sid)
                    .put("prompt", "Execute ONLY step " + (i + 1) + " of the plan.\n"
                            + "STEP: " + step + "\nRESULTS SO FAR:\n" + sofar + "\n"
                            + "Return ONLY the useful result/output of this step (concise).")
                    .put("thinking", thinking));
            String out = r.optString("content", "");
            JSONObject s = new JSONObject().put("n", i + 1).put("step", step);
            if (out.isEmpty()) {
                failed++;
                s.put("ok", false).put("output", "empty output");
                results.put("[" + (i + 1) + "] FAILED: empty output");
            } else {
                ok++;
                String clip = out.length() > RESULT_CLIP ? out.substring(0, RESULT_CLIP) : out;
                s.put("ok", true).put("output", clip);
                results.put("[" + (i + 1) + "] OK: " + clip);
            }
            stepsArr.put(s);
        }
        trace.put("steps", stepsArr).put("steps_ok", ok).put("steps_failed", failed);

        // 3. SYNTHESIZE
        if (ok == 0) {
            trace.put("status", "failed");
            trace.put("answer", "all steps failed; last error: " + (results.length() == 0 ? "unknown" : results.toString()));
        } else {
            String res = results.toString();
            JSONObject s = toolChat(new JSONObject()
                    .put("session_id", sid)
                    .put("prompt", "Combine the step results into the final, complete answer to the task.\n"
                            + "TASK: " + task + "\nSTEP RESULTS:\n" + res)
                    .put("thinking", thinking));
            String answer = s.optString("content", "");
            trace.put("answer", answer.isEmpty() ? res : answer);
            trace.put("status", failed == 0 ? "ok" : "partial");
        }
        return trace;
    }

    /* ---------------- Bionic Env & AI Agent Tools ---------------- */

    private BionicEnvContainer env() {
        BionicEnvContainer c = BionicEnvContainer.get();
        if (c == null) {
            throw new IllegalStateException("BionicEnvContainer belum diinisialisasi.");
        }
        return c;
    }

    private JSONObject toolDebianExec(JSONObject args) throws Exception {
        String cmd = args.optString("command", "");
        String workdir = args.optString("workdir", args.optString("cwd", "/root"));
        int timeout = args.optInt("timeout_sec", 300);
        timeout = Math.max(1, Math.min(900, timeout));
        if (cmd.trim().isEmpty()) {
            return new JSONObject().put("ok", false).put("status", "error").put("error", "command kosong");
        }
        return env().exec(cmd, workdir, timeout);
    }

    private JSONObject toolDebianStatus() throws Exception {
        return env().status();
    }

    private JSONObject toolDebianInstall(JSONObject args) throws Exception {
        String url = args.optString("archive_url", "");
        return env().install(url);
    }

    private JSONObject toolPkgInstall(JSONObject args) throws Exception {
        String pkg = args.optString("package", args.optString("package_name", ""));
        int timeout = Math.max(30, Math.min(900, args.optInt("timeout_sec", 300)));
        return env().installPackage(pkg, timeout);
    }

    private JSONObject toolBionicMountRepo(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("repo_dir", ""));
        return env().mountExternalRepo(new java.io.File(path));
    }

    private JSONObject toolBionicRepair() throws Exception {
        env().repairPermissionsAndLinks();
        return env().status().put("repaired", true);
    }

    private JSONObject toolDebianWriteFile(JSONObject args) throws Exception {
        String path = args.optString("path", "");
        String content = args.optString("content", "");
        return env().writeFile(path, content);
    }

    private JSONObject toolDebianReadFile(JSONObject args) throws Exception {
        String path = args.optString("path", "");
        int maxChars = args.optInt("max_chars", 200000);
        return env().readFile(path, maxChars);
    }

    private JSONObject toolViewFile(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("absolute_path", ""));
        int startLine = args.optInt("start_line", 0);
        int endLine = args.optInt("end_line", 0);
        boolean sliceLines = startLine > 0 || endLine > 0;
        int maxChars = args.optInt("max_chars", sliceLines ? 2_000_000 : 200_000);
        JSONObject res = env().readFile(path, maxChars);
        if (!res.optBoolean("ok", false) || !sliceLines) {
            return res;
        }
        String full = res.optString("content", "");
        String[] lines = full.split("\n", -1);
        int s = startLine > 0 ? Math.max(1, startLine) : 1;
        int e = endLine > 0 ? Math.min(lines.length, endLine) : lines.length;
        StringBuilder sb = new StringBuilder();
        for (int i = s; i <= e && i <= lines.length; i++) {
            sb.append(i).append(": ").append(lines[i - 1]);
            if (i < e) sb.append('\n');
        }
        res.put("content", sb.toString());
        res.put("start_line", s);
        res.put("end_line", e);
        res.put("total_lines", lines.length);
        return res;
    }

    private JSONObject toolListDir(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("directory_path", "/root"));
        return env().listDir(path);
    }

    private JSONObject toolWriteToFile(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("target_file", ""));
        String content = args.optString("content", args.optString("code_content", ""));
        if (path.trim().isEmpty()) {
            return new JSONObject().put("ok", false).put("status", "error").put("error", "path kosong");
        }
        return env().writeFile(path, content);
    }

    private JSONObject toolDeleteFile(JSONObject args) throws Exception {
        String path = args.optString("path", "");
        boolean recursive = args.optBoolean("recursive", false);
        if (path.trim().isEmpty()) {
            return new JSONObject().put("ok", false).put("status", "error").put("error", "path kosong");
        }
        return env().deleteFile(path, recursive);
    }

    private JSONObject toolReplaceFileContent(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("target_file", ""));
        String target = args.optString("target_content", args.optString("target", ""));
        String repl = args.optString("replacement_content", args.optString("replacement", ""));
        boolean allowMulti = args.optBoolean("allow_multiple", false);
        return env().replaceInFile(path, target, repl, allowMulti);
    }

    private JSONObject toolMultiReplaceFileContent(JSONObject args) throws Exception {
        String path = args.optString("path", args.optString("target_file", ""));
        JSONArray chunks = args.optJSONArray("replacement_chunks");
        if (chunks == null) chunks = args.optJSONArray("chunks");
        return env().multiReplaceInFile(path, chunks);
    }

    private JSONObject toolCompileApplet(JSONObject args) throws Exception {
        String dir = args.optString("project_dir", args.optString("path", "/root"));
        String customCmd = args.optString("command", "");
        int timeout = Math.max(10, Math.min(1800, args.optInt("timeout_sec", 600)));
        String cmd;
        if (!customCmd.trim().isEmpty()) {
            cmd = customCmd;
        } else {
            cmd = "if [ -f build_release.sh ]; then bash build_release.sh; "
                + "elif [ -f gradlew ]; then bash gradlew assembleDebug --no-watch-fs; "
                + "elif [ -f package.json ]; then npm run build; "
                + "elif [ -f Makefile ]; then make; "
                + "elif ls *.py >/dev/null 2>&1; then python3 -m compileall -q .; "
                + "else echo 'Tidak ada sistem build otomatis terdeteksi di ' \"$(pwd)\"; exit 1; fi";
        }
        return env().exec(cmd, dir, timeout);
    }

    private JSONObject toolLintApplet(JSONObject args) throws Exception {
        String target = args.optString("path", args.optString("project_dir", "/root"));
        String resolvedTarget = env().resolvePath(target).getAbsolutePath();
        int timeout = Math.max(10, Math.min(900, args.optInt("timeout_sec", 300)));
        String cmd = "TARGET=" + shellQuote(resolvedTarget) + "; "
            + "if [ -f \"$TARGET\" ]; then "
            + "  case \"$TARGET\" in "
            + "    *.py) python3 -m py_compile \"$TARGET\" && echo 'OK: Python syntax valid' ;; "
            + "    *.sh) bash -n \"$TARGET\" && echo 'OK: Shell syntax valid' ;; "
            + "    *.js|*.mjs|*.cjs) node --check \"$TARGET\" && echo 'OK: JS syntax valid' ;; "
            + "    *.json) python3 -m json.tool \"$TARGET\" >/dev/null && echo 'OK: JSON valid' ;; "
            + "    *) echo 'Tidak ada linter spesifik untuk file ini' ;; "
            + "  esac; "
            + "elif [ -d \"$TARGET\" ]; then "
            + "  cd \"$TARGET\" && "
            + "  if [ -f gradlew ]; then bash gradlew lintDebug --no-watch-fs; "
            + "  elif [ -f package.json ]; then npm run lint 2>&1 || true; "
            + "  elif ls *.py >/dev/null 2>&1; then python3 -m compileall -q . && echo 'OK: Python syntax valid'; "
            + "  else echo 'Lint selesai (tidak ada config lint standar terdeteksi)'; fi; "
            + "else echo 'Path tidak ditemukan: ' \"$TARGET\"; exit 1; fi";
        return env().exec(cmd, "/root", timeout);
    }

    private static String shellQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\"'\"'")) + "'";
    }

    /* ---------------- helpers ---------------- */

    private static JSONArray extractJsonArray(String text) {
        if (text == null) return null;
        int a = text.indexOf('['), b = text.lastIndexOf(']');
        if (a < 0 || b <= a) return null;
        try {
            JSONArray arr = new JSONArray(text.substring(a, b + 1));
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) out.put(s);
            }
            return out.length() == 0 ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray toolList() throws Exception {
        try {
        JSONObject empty = new JSONObject().put("type", "object")
                .put("properties", new JSONObject()).put("required", new JSONArray());
        JSONArray tools = new JSONArray();
        tools.put(new JSONObject().put("name", "geminiagent_status").put("description",
                "Health/login state of the gemini-web-agent engine (Android app service).")
                .put("inputSchema", empty));
        tools.put(new JSONObject().put("name", "geminiagent_new_session").put("description",
                "Start a fresh chat session. Returns a session_id to use with geminiagent_chat.")
                .put("inputSchema", empty));
        tools.put(new JSONObject().put("name", "geminiagent_chat").put("description",
                "Send a prompt to Gemini through the engine and return the full reply (content + thinking).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("session_id", prop("string"))
                                .put("prompt", prop("string"))
                                .put("model", prop("string"))
                                .put("thinking", prop("boolean")))
                        .put("required", new JSONArray().put("prompt"))));
        tools.put(new JSONObject().put("name", "geminiagent_history").put("description",
                "Fetch the stored conversation of a session.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject().put("session_id", prop("string")))
                        .put("required", new JSONArray().put("session_id"))));
        tools.put(new JSONObject().put("name", "geminiagent_delete_session").put("description",
                "Drop a session from the local bookkeeping.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject().put("session_id", prop("string")))
                        .put("required", new JSONArray().put("session_id"))));
        tools.put(new JSONObject().put("name", "geminiagent_agent").put("description",
                "Autonomous plan / execute / synthesize agent over the engine.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("task", prop("string"))
                                .put("max_steps", prop("integer"))
                                .put("thinking", prop("boolean")))
                        .put("required", new JSONArray().put("task"))));

        // Debian 13 (Trixie) Container Tools
        tools.put(new JSONObject().put("name", "debian_status").put("description",
                "Periksa status Android Bionic userland environment (bootstrap.tar.gz + overlay + pkg, tanpa PRoot).")
                .put("inputSchema", empty));

        tools.put(new JSONObject().put("name", "debian_install").put("description",
                "Bootstrap ulang Android Bionic userland environment dari aset internal APK (tanpa PRoot). Hanya dipanggil jika perbaikan diperlukan.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject().put("archive_url", prop("string")))));

        tools.put(new JSONObject().put("name", "debian_exec").put("description",
                "Eksekusi perintah terminal di Android Bionic userland (bash/pkg/python/patch/diff/git). Gunakan pkg install, bukan apt/dpkg. Direktori /sdcard dan /storage/emulated/0 dapat diakses langsung.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("command", prop("string"))
                                .put("workdir", prop("string"))
                                .put("timeout_sec", prop("integer")))
                        .put("required", new JSONArray().put("command"))));

        tools.put(new JSONObject().put("name", "debian_write_file").put("description",
                "Tulis file, skrip, atau patch langsung ke dalam workspace Bionic env atau path absolut Android.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("content", prop("string")))
                        .put("required", new JSONArray().put("path").put("content"))));

        tools.put(new JSONObject().put("name", "debian_read_file").put("description",
                "Baca isi file teks atau hasil patch dari workspace Bionic env atau path absolut Android.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("max_chars", prop("integer")))
                        .put("required", new JSONArray().put("path"))));

        // Workspace & file AI agent tools
        tools.put(new JSONObject().put("name", "view_file").put("description",
                "Membaca isi file teks atau media (opsional rentang start_line/end_line).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("start_line", prop("integer"))
                                .put("end_line", prop("integer"))
                                .put("max_chars", prop("integer")))
                        .put("required", new JSONArray().put("path"))));

        tools.put(new JSONObject().put("name", "list_dir").put("description",
                "Menampilkan isi direktori (nama, apakah direktori, dan ukuran file).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject().put("path", prop("string")))
                        .put("required", new JSONArray().put("path"))));

        tools.put(new JSONObject().put("name", "write_to_file").put("description",
                "Membuat atau menimpa file baru dengan konten UTF-8.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("content", prop("string")))
                        .put("required", new JSONArray().put("path").put("content"))));

        tools.put(new JSONObject().put("name", "delete_file").put("description",
                "Menghapus file atau direktori (gunakan recursive=true untuk direktori non-kosong).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("recursive", prop("boolean")))
                        .put("required", new JSONArray().put("path"))));

        tools.put(new JSONObject().put("name", "replace_file_content").put("description",
                "Mengubah satu blok kode atau teks spesifik di dalam file.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("target_content", prop("string"))
                                .put("replacement_content", prop("string"))
                                .put("allow_multiple", prop("boolean")))
                        .put("required", new JSONArray().put("path").put("target_content").put("replacement_content"))));

        tools.put(new JSONObject().put("name", "multi_replace_file_content").put("description",
                "Mengubah beberapa blok non-bersebelahan sekaligus di dalam satu file.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("replacement_chunks", prop("array")))
                        .put("required", new JSONArray().put("path").put("replacement_chunks"))));

        // Code & build AI agent tools
        tools.put(new JSONObject().put("name", "run_command").put("description",
                "Menjalankan perintah shell di Android Bionic userland (pencarian, git, pkg, Gradle, skrip).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("command", prop("string"))
                                .put("workdir", prop("string"))
                                .put("timeout_sec", prop("integer")))
                        .put("required", new JSONArray().put("command"))));

        tools.put(new JSONObject().put("name", "compile_applet").put("description",
                "Memverifikasi dan membangun proyek aplikasi (auto-detect build_release.sh, Gradle, npm, Makefile, Python).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("project_dir", prop("string"))
                                .put("command", prop("string"))
                                .put("timeout_sec", prop("integer")))));

        tools.put(new JSONObject().put("name", "lint_applet").put("description",
                "Memeriksa kesalahan sintaks atau lint pada file atau proyek (Python, Shell, JS, JSON, Gradle, npm).")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("path", prop("string"))
                                .put("timeout_sec", prop("integer")))
                        .put("required", new JSONArray().put("path"))));

        tools.put(new JSONObject().put("name", "pkg_install").put("description",
                "Install paket (offline local-repo / SDCard repo / upstream) ke dalam Universal Bionic container.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject()
                                .put("package", prop("string"))
                                .put("timeout_sec", prop("integer")))
                        .put("required", new JSONArray().put("package"))));

        tools.put(new JSONObject().put("name", "bionic_mount_repo").put("description",
                "Mount direktori repositori APT lokal/SDCard eksternal ke dalam sources.list.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties",
                        new JSONObject().put("path", prop("string")))
                        .put("required", new JSONArray().put("path"))));

        tools.put(new JSONObject().put("name", "bionic_repair").put("description",
                "Perbaiki izin POSIX 0755, symlink nativeLibraryDir/lib*.so, dan lock dpkg container.")
                .put("inputSchema", empty));

        return tools;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static JSONObject prop(String type) throws Exception {
        return new JSONObject().put("type", type);
    }

    private static JSONObject textResult(String text, boolean isError) throws Exception {
        JSONObject content = new JSONObject().put("type", "text").put("text", text);
        JSONObject r = new JSONObject().put("content", new JSONArray().put(content));
        if (isError) r.put("isError", true);
        return r;
    }

    private static JSONObject rpc(int id, JSONObject result, JSONObject error) throws Exception {
        JSONObject o = new JSONObject().put("jsonrpc", "2.0").put("id", id);
        if (error != null) o.put("error", error);
        else o.put("result", result == null ? new JSONObject() : result);
        return o;
    }

    private static JSONObject rpc(int id, JSONObject result) throws Exception {
        return rpc(id, result, null);
    }

    private static JSONObject errObj(int code, String message) throws Exception {
        return new JSONObject().put("code", code).put("message", message);
    }
}
