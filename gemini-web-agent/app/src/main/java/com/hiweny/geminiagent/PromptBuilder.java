package com.hiweny.geminiagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;


public final class PromptBuilder {

    public static final String TOOL_START = "<tool_call>";
    public static final String TOOL_END = "</tool_call>";
    public static final String TOOL_OUT_B = "<tool_response>\n";
    public static final String TOOL_OUT_E = "\n</tool_response>";
    public static final String SYS_SEPARATOR = "\n\n[Konteks Percakapan]\n\n";

    public static class Attachment {
        public final String name, mime, base64;
        public Attachment(String name, String mime, String base64) { this.name = name; this.mime = mime; this.base64 = base64; }
    }

    public static class Result {
        public String text = "";
        public final List<Attachment> attachments = new ArrayList<>();
        public boolean hasTools = false;
        
        public final List<String> toolNames = new ArrayList<>();
        
        public boolean truncated = false;
        
        public long omittedChars = 0;
        
        public int omittedImages = 0;
    }

    private PromptBuilder() {}

    public static Result build(JSONObject req, boolean stateless) { return build(req, stateless, 0, 0); }

    
    public static Result build(JSONObject req, boolean stateless, int maxChars, int maxRefImages) {
        Result r = buildCore(req, stateless);
        fit(r, maxChars, maxRefImages);
        return r;
    }

    private static Result buildCore(JSONObject req, boolean stateless) {
        Result r = new Result();
        JSONArray messages = req.optJSONArray("messages");
        if (messages == null || messages.length() == 0) { r.text = ""; return r; }

        JSONArray tools = req.optJSONArray("tools");
        r.hasTools = tools != null && tools.length() > 0;
        collectToolNames(tools, r.toolNames);

        String toolBlock = r.hasTools ? buildToolBlock(tools, req) : "";
        String formatBlock = responseFormatBlock(req.optJSONObject("response_format"));

        if (stateless) {
            r.text = buildStateless(messages, toolBlock, formatBlock, r);
            return r;
        }


        int deltaStart = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "assistant".equals(m.optString("role"))) { deltaStart = i + 1; break; }
        }

        StringBuilder sb = new StringBuilder();
        StringBuilder sysBuf = new StringBuilder();
        StringBuilder body = new StringBuilder();

        for (int i = deltaStart; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role");
            if ("system".equals(role)) {
                String t = contentToText(m.opt("content"), r, false);
                if (!t.isEmpty()) { if (sysBuf.length() > 0) sysBuf.append("\n\n"); sysBuf.append(t); }
            } else if ("user".equals(role)) {
                String t = contentToText(m.opt("content"), r, true);
                if (!t.isEmpty()) { if (body.length() > 0) body.append("\n\n"); body.append(t); }
            } else if ("assistant".equals(role)) {
                appendAssistant(m, body, r);
            } else if ("tool".equals(role) || "function".equals(role)) {
                String t = contentToText(m.opt("content"), r, false);
                if (body.length() > 0) body.append("\n\n");
                body.append(TOOL_OUT_B).append(t).append(TOOL_OUT_E);
            }
        }

        boolean hasSysContent = sysBuf.length() > 0;
        boolean continuation = deltaStart > 0 || hasContinuation(messages);
        if (continuation) {
            String note = "Catatan: ini adalah lanjutan percakapan yang sudah berjalan. Jangan mengulang jawaban atau memulai dari awal; lanjutkan dari konteks terakhir.";
            if (sysBuf.length() > 0) sysBuf.append("\n\n").append(note); else sysBuf.append(note);
        }
        if (hasSysContent || !toolBlock.isEmpty() || !formatBlock.isEmpty()) {
            sb.append("[Instruksi Sistem]\n");
            if (hasSysContent) sb.append(sysBuf);
            if (!toolBlock.isEmpty()) { if (hasSysContent) sb.append("\n\n"); sb.append(toolBlock); }
            if (!formatBlock.isEmpty()) { sb.append("\n\n").append(formatBlock); }
            sb.append(SYS_SEPARATOR);
        }
        sb.append(body);
        r.text = sb.toString().trim();
        return r;
    }

    
    private static void fit(Result r, int maxChars, int maxRefImages) {

        if (maxRefImages > 0 && r.attachments.size() > maxRefImages) {
            r.omittedImages = r.attachments.size() - maxRefImages;
            for (int i = 0; i < r.omittedImages; i++) r.attachments.remove(0);
        }

        if (maxChars > 0) fitChars(r, maxChars);
    }

    private static void fitChars(Result r, int maxChars) {
        String text = r.text == null ? "" : r.text;
        if (text.length() <= maxChars) return;
        final int RESERVE = 160;
        long budget = Math.max(512, maxChars - RESERVE - 200);

        String head = "";
        String body = text;
        int sepIdx = text.indexOf(SYS_SEPARATOR);
        if (sepIdx >= 0) {
            head = text.substring(0, sepIdx);
            body = text.substring(sepIdx + SYS_SEPARATOR.length());
        } else if (text.startsWith("[Instruksi Sistem]")) {
            int cut = text.indexOf("\n\n", 6);
            if (cut > 0) { head = text.substring(0, cut); body = text.substring(cut + 2); }
        }

        long headBudget = Math.min(head.length(), (long) Math.floor(budget * 0.55));
        long bodyBudget = budget - headBudget;
        if (bodyBudget < 0) bodyBudget = 0;

        String headOut = head.length() > headBudget ? head.substring(0, (int) headBudget) : head;

        String restBody = body;
        long restBudget = Math.max(0, bodyBudget - 100);
        String bodyOut = restBody;
        if (bodyOut.length() > restBudget) {
            int keep = (int) restBudget;
            int start = bodyOut.length() - keep;
            int nl = bodyOut.indexOf("\n\n", start);
            if (nl >= 0 && nl - start <= 800) start = nl + 2;
            else { int nl2 = bodyOut.indexOf('\n', start); if (nl2 >= 0 && nl2 - start <= 240) start = nl2 + 1; }
            if (start < 0) start = 0;
            if (start >= bodyOut.length()) start = bodyOut.length() - 1;
            bodyOut = bodyOut.substring(start);
        }

        long omitted = (head.length() - headOut.length()) + (body.length() - bodyOut.length());
        if (omitted < 0) omitted = 0;

        StringBuilder sb = new StringBuilder();
        if (headOut.length() > 0) sb.append(headOut).append(SYS_SEPARATOR);
        if (omitted > 0) {
            sb.append("[Konteks awal dipangkas: sekitar ").append(omitted)
              .append(" karakter dihilangkan; fokus pada percakapan dan hasil alat terbaru di bawah]\n\n");
        }
        sb.append(bodyOut);
        String out = sb.toString().trim();
        if (out.length() > maxChars) out = out.substring(0, maxChars);
        r.text = out;
        r.truncated = true;
        r.omittedChars = omitted;
    }

    public static Result buildContinuationOnly(JSONObject req, int maxChars, int maxRefImages) {
        JSONObject clone;
        try { clone = new JSONObject(req.toString()); } catch (Exception e) { clone = req; }
        JSONArray msgs = clone.optJSONArray("messages");
        if (msgs != null && msgs.length() > 0) {
            JSONArray kept = new JSONArray();
            String firstUser = "";
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role");
                if ("system".equals(role)) kept.put(m);
                else if ("user".equals(role) && firstUser.isEmpty()) {
                    String t = m.optString("content", "");
                    if (t.length() > 1200) t = t.substring(0, 1200) + "…";
                    firstUser = t;
                }
            }
            if (!firstUser.isEmpty()) {
                JSONObject ref = new JSONObject();
                try {
                    ref.put("role", "system");
                    ref.put("content", "Tugas awal (referensi, sudah berjalan): " + firstUser);
                } catch (Exception ignored) {}
                kept.put(ref);
            }
            int start = Math.max(0, msgs.length() - 8);
            for (int i = start; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m != null && !"system".equals(m.optString("role"))) kept.put(m);
            }
            try { clone.put("messages", kept); } catch (Exception ignored) {}
        }
        Result r = buildCore(clone, true);
        fit(r, maxChars, maxRefImages);
        return r;
    }

    private static boolean hasContinuation(JSONArray messages) {
        int users = 0;
        boolean assistantOrTool = false;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role");
            if ("user".equals(role)) users++;
            else if ("assistant".equals(role) || "tool".equals(role) || "function".equals(role)) assistantOrTool = true;
        }
        return users > 1 || assistantOrTool;
    }

    private static String buildStateless(JSONArray messages, String toolBlock, String formatBlock, Result r) {
        StringBuilder sb = new StringBuilder();
        StringBuilder sys = new StringBuilder();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            if ("system".equals(m.optString("role"))) {
                String t = contentToText(m.opt("content"), r, false);
                if (!t.isEmpty()) { if (sys.length() > 0) sys.append("\n\n"); sys.append(t); }
            }
        }
        String sysAll = sys.toString().trim();
        if (hasContinuation(messages)) {
            String note = "Catatan: ini adalah lanjutan percakapan yang sudah berjalan. Jangan mengulang jawaban atau memulai dari awal; lanjutkan dari konteks terakhir.";
            if (sysAll.isEmpty()) sysAll = note; else sysAll = sysAll + "\n\n" + note;
        }
        StringBuilder body = new StringBuilder();
        boolean hasSys = !sysAll.isEmpty() || !toolBlock.isEmpty() || !formatBlock.isEmpty();
        if (hasSys) {
            body.append("[Instruksi Sistem]\n");
            if (!sysAll.isEmpty()) body.append(sysAll);
            if (!toolBlock.isEmpty()) { if (!sysAll.isEmpty()) body.append("\n\n"); body.append(toolBlock); }
            if (!formatBlock.isEmpty()) { body.append("\n\n").append(formatBlock); }
            body.append(SYS_SEPARATOR);
        }

        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role");
            if ("system".equals(role)) continue;
            if ("assistant".equals(role)) appendAssistant(m, body, r);
            else if ("tool".equals(role) || "function".equals(role)) {
                String t = contentToText(m.opt("content"), r, false);
                if (body.length() > 0) body.append("\n\n");
                body.append(TOOL_OUT_B).append(t).append(TOOL_OUT_E);
            } else {
                String t = contentToText(m.opt("content"), r, true);
                if (!t.isEmpty()) { if (body.length() > 0) body.append("\n\n"); body.append(t); }
            }
        }
        return body.toString().trim();
    }

    private static void appendAssistant(JSONObject m, StringBuilder body, Result r) {
        String t = contentToText(m.opt("content"), r, false);
        JSONArray calls = m.optJSONArray("tool_calls");
        StringBuilder s = new StringBuilder();
        if (!t.isEmpty()) s.append(t);
        if (calls != null && calls.length() > 0) {
            StringBuilder arr = new StringBuilder();
            for (int i = 0; i < calls.length(); i++) {
                JSONObject tc = calls.optJSONObject(i);
                JSONObject fn = tc == null ? null : tc.optJSONObject("function");
                if (fn == null) continue;
                if (arr.length() > 0) arr.append(", ");
                arr.append("{\"name\": ").append(JSONObject.quote(fn.optString("name"))).append(", \"arguments\": ")
                   .append(safeArgs(fn.optString("arguments"))).append("}");
            }
            if (arr.length() > 0) s.append(TOOL_START).append("[").append(arr).append("]").append(TOOL_END);
        }
        if (s.length() > 0) {
            if (body.length() > 0) body.append("\n\n");
            body.append(s);
        }
    }

    private static String safeArgs(String args) {
        String a = args == null ? "" : args.trim();
        if (a.isEmpty()) return "{}";
        try { new JSONObject(a); return a; } catch (Exception e) { return JSONObject.quote(a); }
    }

    
    private static String contentToText(Object content, Result r, boolean collectImages) {
        if (content == null) return "";
        if (content instanceof String) return ((String) content).trim();
        if (!(content instanceof JSONArray)) return "";
        JSONArray parts = (JSONArray) content;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.optJSONObject(i);
            if (p == null) { continue; }
            String type = p.optString("type");
            if ("text".equals(type) || "input_text".equals(type)) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(p.optString("text"));
            } else if ("image_url".equals(type)) {
                JSONObject iu = p.optJSONObject("image_url");
                String url = iu != null ? iu.optString("url") : p.optString("image_url");
                Attachment a = toAttachment(url, "image");
                if (a != null) { r.attachments.add(a); if (collectImages) sb.append("[Gambar dilampirkan: ").append(a.name).append("]"); }
            } else if ("input_image".equals(type)) {
                String url = p.optString("image_url");
                Attachment a = toAttachment(url, "image");
                if (a != null) { r.attachments.add(a); if (collectImages) sb.append("[Gambar dilampirkan: ").append(a.name).append("]"); }
            } else if ("file".equals(type) || "input_file".equals(type)) {
                JSONObject f = p.optJSONObject("file");
                if (f == null) f = p;
                String name = f.optString("filename", f.optString("name", "file"));
                String data = f.optString("file_data", f.optString("data", ""));
                if (data.startsWith("data:")) {
                    DataUrl du = DataUrl.parse(data);
                    if (du != null) { r.attachments.add(new Attachment(name, du.mime, du.b64)); sb.append("[Berkas dilampirkan: ").append(name).append("]"); }
                } else if (data.startsWith("http")) {
                    Attachment a = Downloader.fetch(data, name);
                    if (a != null) { r.attachments.add(a); sb.append("[Berkas dilampirkan: ").append(name).append("]"); }
                }
            }
        }
        return sb.toString().trim();
    }

    private static Attachment toAttachment(String url, String kind) {
        if (url == null || url.isEmpty()) return null;
        if (url.startsWith("data:")) {
            DataUrl du = DataUrl.parse(url);
            if (du == null) return null;
            String ext = du.mime.contains("png") ? ".png" : du.mime.contains("jpeg") || du.mime.contains("jpg") ? ".jpg"
                    : du.mime.contains("gif") ? ".gif" : du.mime.contains("webp") ? ".webp" : "";
            return new Attachment(kind + "-" + System.currentTimeMillis() + ext, du.mime, du.b64);
        }
        if (url.startsWith("http")) {
            return Downloader.fetch(url, kind + "-" + System.currentTimeMillis());
        }
        return null;
    }

    private static String responseFormatBlock(JSONObject rf) {
        if (rf == null) return "";
        String type = rf.optString("type", "");
        if ("json_object".equals(type)) return "Keluarkan objek JSON yang valid tanpa penanda blok kode markdown atau teks penjelasan.";
        if ("json_schema".equals(type)) {
            JSONObject js = rf.optJSONObject("json_schema");
            return "Keluarkan dalam format JSON dan patuhi JSON Schema berikut:\n" + (js == null ? "{}" : js.toString());
        }
        return "";
    }

    
    private static void collectToolNames(JSONArray tools, List<String> out) {
        if (tools == null) return;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String n = (fn != null ? fn.optString("name", "") : t.optString("name", "")).trim();
            if (!n.isEmpty() && !out.contains(n)) out.add(n);
        }
    }

    
    private static String[] describeParams(String prmsJson) {
        StringBuilder sb = new StringBuilder();
        JSONObject ex = new JSONObject();
        JSONObject schema = null;
        if (prmsJson != null && !prmsJson.trim().isEmpty()) {
            try { schema = new JSONObject(prmsJson); } catch (Exception ignored) { }
            if (schema == null) {
                Object v = LooseJson.parse(prmsJson);
                if (v instanceof JSONObject) schema = (JSONObject) v;
            }
        }
        JSONObject props = schema == null ? null : schema.optJSONObject("properties");
        Set<String> required = new HashSet<>();
        JSONArray reqArr = schema == null ? null : schema.optJSONArray("required");
        if (reqArr != null) {
            for (int i = 0; i < reqArr.length(); i++) {
                String s = reqArr.optString(i, "");
                if (!s.isEmpty()) required.add(s);
            }
        }
        if (props != null) {
            for (Iterator<String> it = props.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject p = props.optJSONObject(k);
                Set<String> types = new HashSet<>();
                collectSchemaTypes(p, types);
                String d = p == null ? "" : p.optString("description", "").replace("\n", " ").trim();
                if (d.length() > 120) d = d.substring(0, 120) + "…";
                sb.append("    - `").append(k).append("` (").append(types.isEmpty() ? "any" : joinTypes(types)).append(")")
                  .append(required.contains(k) ? " [wajib]" : "");
                if (!d.isEmpty()) sb.append(" — ").append(d);
                sb.append("\n");
                try { ex.put(k, sampleValue(types, p)); } catch (Exception ignored) { }
            }
        }
        return new String[]{sb.toString(), ex.length() > 0 ? ex.toString() : "{}"};
    }

    private static String joinTypes(Set<String> types) {
        StringBuilder b = new StringBuilder();
        for (String t : types) {
            if (b.length() > 0) b.append("|");
            b.append(t);
        }
        return b.toString();
    }

    private static void collectSchemaTypes(JSONObject node, Set<String> out) {
        if (node == null) return;
        Object tp = node.opt("type");
        if (tp instanceof String) {
            String s = ((String) tp).trim();
            if (!s.isEmpty()) out.add(s.toLowerCase(Locale.ROOT));
        } else if (tp instanceof JSONArray) {
            JSONArray ta = (JSONArray) tp;
            for (int i = 0; i < ta.length(); i++) {
                Object x = ta.opt(i);
                if (x instanceof String) out.add(((String) x).trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String key : new String[]{"anyOf", "oneOf", "allOf"}) {
            JSONArray arr = node.optJSONArray(key);
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) collectSchemaTypes(arr.optJSONObject(i), out);
        }
    }

    private static Object sampleValue(Set<String> types, JSONObject node) {
        JSONArray en = node == null ? null : node.optJSONArray("enum");
        if (en != null && en.length() > 0) return en.opt(0);
        if (types.contains("boolean")) return Boolean.TRUE;
        if (types.contains("integer") || types.contains("number")) return 0;
        if (types.contains("array")) return new JSONArray();
        if (types.contains("object")) return new JSONObject();
        return "teks";
    }

    private static String compactParamSignature(String prmsJson) {
        if (prmsJson == null || prmsJson.trim().isEmpty()) return "()";
        JSONObject schema = null;
        try { schema = new JSONObject(prmsJson); } catch (Exception ignored) { }
        if (schema == null) {
            Object v = LooseJson.parse(prmsJson);
            if (v instanceof JSONObject) schema = (JSONObject) v;
        }
        if (schema == null) return "()";
        JSONObject props = schema.optJSONObject("properties");
        if (props == null || props.length() == 0) return "()";
        Set<String> required = new HashSet<>();
        JSONArray reqArr = schema.optJSONArray("required");
        if (reqArr != null) {
            for (int i = 0; i < reqArr.length(); i++) {
                String s = reqArr.optString(i, "");
                if (!s.isEmpty()) required.add(s);
            }
        }
        StringBuilder sb = new StringBuilder("(");
        boolean first = true;
        for (Iterator<String> it = props.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject p = props.optJSONObject(k);
            Set<String> types = new HashSet<>();
            collectSchemaTypes(p, types);
            String typeStr = types.isEmpty() ? "any" : shortType(types);
            if (!first) sb.append(", ");
            first = false;
            sb.append(k).append(required.contains(k) ? "*: " : ": ").append(typeStr);
        }
        sb.append(")");
        return sb.toString();
    }

    private static String shortType(Set<String> types) {
        if (types.contains("string")) return "str";
        if (types.contains("integer")) return "int";
        if (types.contains("number")) return "num";
        if (types.contains("boolean")) return "bool";
        if (types.contains("array")) return "list";
        if (types.contains("object")) return "obj";
        return joinTypes(types);
    }

    private static boolean isPriorityTool(String name) {
        return name.contains("debian") || name.startsWith("geminiagent_") || name.contains("proot")
                || name.equals("view_file") || name.equals("list_dir") || name.equals("write_to_file")
                || name.equals("delete_file") || name.equals("replace_file_content")
                || name.equals("multi_replace_file_content") || name.equals("run_command")
                || name.equals("compile_applet") || name.equals("lint_applet");
    }

    private static String buildToolBlock(JSONArray tools, JSONObject req) {
        StringBuilder sb = new StringBuilder();
        sb.append("**PROTOKOL TEKS JEMBATAN HOST LOKAL:**\n");
        sb.append("Kamu sedang terhubung melalui **parser teks aplikasi Android lokal** milik pengguna. ");
        sb.append("JANGAN mencari atau mencoba memanggil *native function / tool declaration* di sisi cloud. ");
        sb.append("Untuk menjalankan perintah atau mengakses file/container di perangkat pengguna, **kamu cukup MENULIS TEKS BIASA** berformat JSON di dalam tag `").append(TOOL_START).append("...").append(TOOL_END).append("`.\n");
        sb.append("Aplikasi Android pengguna akan otomatis membaca teks `").append(TOOL_START).append("...").append(TOOL_END).append("` tersebut, mengeksekusi aksinya secara nyata di perangkat pengguna, lalu mengirimkan output aslinya kepadamu di pesan berikutnya dalam `<tool_response>...</tool_response>`.\n");
        sb.append("Penting: kamu **tidak** mengeksekusinya di cloud—kamu hanya **menulis teks tag perintah** untuk dieksekusi oleh aplikasi host lokal. Oleh karena itu, jangan menolak dan jangan menyuruh pengguna menjalankan perintah sendiri jika aksi tersebut ada di daftar di bawah.\n\n");

        sb.append("**Panduan Lingkungan (Android Bionic arm64):**\n");
        sb.append("- Workspace & file: `view_file`, `list_dir`, `write_to_file`, `delete_file`, `replace_file_content`, `multi_replace_file_content`.\n");
        sb.append("- Kode, shell & build: `run_command` (atau `debian_exec`), `compile_applet`, `lint_applet`, `debian_status`.\n");
        sb.append("- Package manager: gunakan `pkg update` dan `pkg install <nama>` (tanpa flag `-y`).\n");
        sb.append("- Shared storage (`/storage/emulated/0`, `/sdcard`): mounted `noexec`; jalankan skrip via interpreter (`bash script.sh`, `python3 script.py`) dan beri tanda kutip pada path berspasi.\n");
        sb.append("- Git di shared storage: jika muncul `dubious ownership`, jalankan `GIT_CONFIG_NOSYSTEM=1 git config --global --add safe.directory \"<path>\"`.\n\n");

        sb.append("Daftar aksi yang didukung host lokal:\n");
        List<String> names = new ArrayList<>();
        boolean compact = tools.length() > 6;
        final int MAX_TOOL_BLOCK_CHARS = 18000;

        // Prioritize core workspace, build, Bionic, and GEMINIAGENT tools
        List<JSONObject> priorityTools = new ArrayList<>();
        List<JSONObject> otherTools = new ArrayList<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String name = (fn != null ? fn.optString("name", "") : t.optString("name", "")).toLowerCase(Locale.ROOT);
            if (isPriorityTool(name)) {
                priorityTools.add(t);
            } else {
                otherTools.add(t);
            }
        }
        List<JSONObject> orderedTools = new ArrayList<>(priorityTools);
        orderedTools.addAll(otherTools);

        for (int i = 0; i < orderedTools.size(); i++) {
            JSONObject t = orderedTools.get(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            if (fn == null) continue;
            String name = fn.optString("name");
            if (name.isEmpty()) continue;
            names.add(name);
            Object prmsObj = fn.opt("parameters");
            String params = prmsObj instanceof JSONObject ? prmsObj.toString()
                    : (prmsObj instanceof String ? (String) prmsObj : fn.optString("parameters", "{}"));
            String desc = fn.optString("description", "").trim().replace("\n", " ").replace("```", "[kode]");

            if (compact) {
                if (desc.length() > 80) desc = desc.substring(0, 80) + "…";
                String sig = compactParamSignature(params);
                sb.append("- `").append(name).append(sig).append("`");
                if (!desc.isEmpty()) sb.append(" — ").append(desc);
                sb.append("\n");
            } else {
                sb.append("- **").append(name).append("** (function):\n");
                if (!desc.isEmpty()) {
                    sb.append("  - Deskripsi: ").append(desc).append("\n");
                }
                String[] dp = describeParams(params);
                sb.append("  - Parameter (**nilai harus sesuai tipe yang dideklarasikan**):\n");
                sb.append(dp[0].isEmpty() ? "    - Tidak ada\n" : dp[0]);
            }

            if (sb.length() > MAX_TOOL_BLOCK_CHARS && i < orderedTools.size() - 1) {
                int rem = orderedTools.size() - 1 - i;
                sb.append("... (dan ").append(rem).append(" alat MCP lainnya tersedia)\n");
                break;
            }
        }

        sb.append("\n**Format pemanggilan alat — patuhi dengan ketat:**\n\n");
        sb.append("Bungkus array JSON di dalam penanda pemanggilan alat:\n\n");
        sb.append(TOOL_START).append("[{\"name\": \"nama_alat\", \"arguments\": {JSON_argumen}}]").append(TOOL_END).append("\n\n");
        sb.append("**Aturan:**\n\n");
        sb.append("1. Saat memutuskan memanggil alat, respons **hanya boleh** berisi teks pemanggilan alat itu sendiri; dilarang penjelasan, awalan, ringkasan, atau sapaan.\n");
        sb.append("2. Array JSON harus diawali `").append(TOOL_START).append("` dan diakhiri `").append(TOOL_END).append("`, membungkus seluruh isi.\n");
        sb.append("3. Semua pemanggilan alat diletakkan dalam **satu** array JSON; beberapa dipisahkan koma.\n");
        sb.append("4. Setelah menulis `").append(TOOL_END).append("`, segera berhenti; jangan menambah teks lain.\n");
        sb.append("5. Jangan membungkus pemanggilan alat dengan blok kode markdown.\n");
        sb.append("6. Nilai parameter string memakai **tanda kutip ganda** (JSON standar).\n");
        sb.append("7. Jangan menaruh pemanggilan alat atau jawaban akhir di dalam konten pemikiran.\n");
        sb.append("8. `arguments` harus berupa **objek JSON**; jangan menulisnya sebagai string (dilarang `\"arguments\": \"{...}\"`).\n");
        sb.append("9. Jika suatu nilai parameter memang teks JSON, tanda kutip di dalamnya cukup di-escape **satu lapis**; ikuti contoh di bawah dengan tepat.\n");
        sb.append("10. **Tulis nilai sesuai tipe parameter (sangat penting)**: parameter bertipe `string` wajib berisi **string**—"
                + "jika isinya JSON, serialisasi seluruhnya menjadi teks (escape kutip ganda dalam satu lapis), "
                + "contoh `\"params\": \"{\\\"function\\\":\\\"() => 1\\\"}\"`; "
                + "parameter `object` / `array` baru boleh berisi objek / array. "
                + "Dilarang menulis parameter `string` sebagai objek (host akan mengurainya lagi dan gagal), "
                + "dan dilarang menulis parameter `object` sebagai string.\n");
        sb.append("11. **Jangan gunakan pencarian web bawaan situs**: ambil informasi eksternal hanya melalui alat di atas. "
                + "Hasil pencarian web dapat tercampur dengan pemanggilan alat; selalu minta alat lewat penanda pemanggilan.\n");
        sb.append("12. Dilarang menulis penanda pemanggilan alat itu sendiri di teks, pemikiran, blok kode, atau contoh. "
                + "Jika perlu menjelaskan format, gunakan deskripsi seperti \"penanda awal / penanda akhir pemanggilan alat\"; "
                + "penanda asli di teks akan dianggap pemanggilan alat dan memotong konten Anda.\n");
        if (!names.isEmpty()) {
            String a = names.get(0);
            sb.append("\n**Contoh** (memanggil satu alat):\n");
            sb.append(TOOL_START).append("[{\"name\": \"").append(a).append("\", \"arguments\": {}}]").append(TOOL_END);
            if (names.size() >= 2) {
                sb.append("\n\n**Contoh** (memanggil dua alat secara paralel):\n");
                sb.append(TOOL_START).append("[{\"name\": \"").append(names.get(0)).append("\", \"arguments\": {}}, {\"name\": \"")
                  .append(names.get(1)).append("\", \"arguments\": {}}]").append(TOOL_END);
            }
        }
        sb.append("\n**Contoh** (nilai parameter berisi string JSON; escape hanya satu lapis):\n");
        sb.append(TOOL_START)
          .append("[{\"name\": \"example\", \"arguments\": {\"params\": {\"files\": \"[{\\\"field_name\\\": \\\"a.txt\\\"}]\"}}}]")
          .append(TOOL_END);
        String tc = req.optString("tool_choice", "");
        if ("required".equals(tc)) sb.append("\n\n**Catatan: Anda wajib memanggil satu atau lebih alat.**");
        return sb.toString();
    }

    /** data:image/png;base64,xxxx */
    public static class DataUrl {
        public String mime, b64;
        static DataUrl parse(String s) {
            try {
                int comma = s.indexOf(',');
                if (comma < 0) return null;
                String head = s.substring(5, comma); // after "data:"
                String b64 = s.substring(comma + 1);
                String mime = head;
                int semi = head.indexOf(';');
                if (semi >= 0) mime = head.substring(0, semi);
                if (mime.isEmpty()) mime = "application/octet-stream";
                DataUrl d = new DataUrl();
                d.mime = mime;
                d.b64 = b64.trim();
                return d;
            } catch (Exception e) { return null; }
        }
    }
}
