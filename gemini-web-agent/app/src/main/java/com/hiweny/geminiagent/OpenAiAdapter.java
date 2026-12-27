package com.hiweny.geminiagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public final class OpenAiAdapter {

    private OpenAiAdapter() {}

    public static final String START = "<tool_call>";
    public static final String END = "</tool_call>";
    private static final String START_NORM = "<tool_call>";
    private static final String END_NORM = "</tool_call>";

    private static final Pattern DSML_INVOKE_BLOCK = Pattern.compile(
            "<\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*invoke\\b([^>]*)>(.*?)<\\s*/\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*invoke\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern DSML_PARAM_BLOCK = Pattern.compile(
            "<\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*parameter\\b([^>]*)>(.*?)<\\s*/\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*parameter\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern DSML_ATTR = Pattern.compile(
            "(?i)\\b([A-Za-z_][A-Za-z0-9_-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    public static class ChatResult {
        public String content = "";
        public String thinking = "";
        public JSONArray toolCalls = null;
        public String finishReason = "stop";
        
        public String toolError = "";
        
        public List<int[]> droppedSpans = null;
    }

    
    public static String normTag(String s) {
        if (s == null) return "";
        return s.replace('\uFF5C', '|').replace('\u2581', '_');
    }

    public static ChatResult process(String thinkingText, String contentText) {
        return process(thinkingText, contentText, null);
    }

    public static ChatResult process(String thinkingText, String contentText, java.util.Set<String> allowedNames) {
        return process(thinkingText, contentText, allowedNames, null);
    }

    
    public static ChatResult process(String thinkingText, String contentText, java.util.Set<String> allowedNames,
                                     JSONArray tools) {
        ChatResult r = new ChatResult();
        r.thinking = thinkingText == null ? "" : thinkingText;
        String content = contentText == null ? "" : contentText;
        if (content.isEmpty()) {
            if (!r.thinking.isEmpty() && (ToolMarkup.BEGIN.matcher(r.thinking).find() || ToolMarkup.earliestSignal(r.thinking) >= 0)) {
                content = r.thinking;
            } else {
                return r;
            }
        }

        boolean hasList = allowedNames != null && !allowedNames.isEmpty();


        List<int[]> blocks = new ArrayList<int[]>();
        List<String> inners = new ArrayList<String>();
        int pos = 0;
        while (pos < content.length()) {
            Matcher mb = ToolMarkup.BEGIN.matcher(content);
            if (!mb.find(pos)) break;
            int start = mb.start();
            int afterBegin = mb.end();
            Matcher me = ToolMarkup.END.matcher(content);
            int endEx;
            String inner;
            if (me.find(afterBegin)) { endEx = me.end(); inner = content.substring(afterBegin, me.start()); }
            else { endEx = content.length(); inner = content.substring(afterBegin); }
            blocks.add(new int[]{start, endEx});
            inners.add(inner);
            pos = endEx;
        }


        if (blocks.isEmpty()) {
            Matcher db = ToolMarkup.DSML_BLOCK.matcher(content);
            while (db.find()) {
                blocks.add(new int[]{db.start(), db.end()});
                inners.add(content.substring(db.start(), db.end()));
            }
            if (blocks.isEmpty()) {
                Matcher di = ToolMarkup.DSML_INVOKE.matcher(content);
                if (di.find()) {
                    int start = di.start();
                    int end = content.length();
                    blocks.add(new int[]{start, end});
                    inners.add(content.substring(start, end));
                }
            }
        }

        if (hasList && blocks.isEmpty()) {
            for (int[] sp : findBareJsonSpans(content)) {
                blocks.add(sp);
                inners.add(content.substring(sp[0], sp[1]));
            }
        }

        JSONArray calls = new JSONArray();
        List<int[]> drop = new ArrayList<int[]>();
        boolean badCall = false;
        for (int i = 0; i < blocks.size(); i++) {
            String inner = inners.get(i);
            boolean inFence = inCodeFence(content, blocks.get(i)[0]);
            boolean looksCall = ToolMarkup.looksLikeToolCallJson(inner);
            JSONArray raw = parseToolCalls(inner);
            JSONArray parsed = filterCalls(raw, allowedNames);

            boolean accepted = parsed != null && parsed.length() > 0 && !(!hasList && inFence);
            if (accepted) {
                for (int k = 0; k < parsed.length(); k++) calls.put(parsed.opt(k));
                drop.add(blocks.get(i));
            } else if (looksCall) {
                boolean parseFailed = raw == null || raw.length() == 0;
                boolean realNameNotAllowed = !parseFailed && hasList && hasRealLookingName(raw);
                if (parseFailed || realNameNotAllowed) {

                    drop.add(blocks.get(i));
                    badCall = true;
                    Util.log("Blok pemanggilan alat tidak valid, dibuang agar tidak bocor: " + brief(inner));
                }

            }
        }

        if (calls.length() == 0) {
            r.content = ToolMarkup.stripStray(ToolMarkup.removeSpans(content, drop));
            r.droppedSpans = drop;
            if (badCall) {
                r.toolError = "TOOL_PARSE_FAILED";
                if (r.content.trim().isEmpty()) r.content = "[Format pemanggilan alat salah, dibuang agar tidak bocor ke teks; silakan coba lagi]";
            } else if (!blocks.isEmpty() || ToolMarkup.earliestSignal(content) >= 0) {
                r.toolError = "NOT_A_TOOL_CALL";
            }
            return r;
        }


        r.content = ToolMarkup.stripStray(ToolMarkup.removeSpans(content, blocks)).trim();
        r.droppedSpans = blocks;
        ToolArgsFixer.fix(calls, tools);
        r.toolCalls = calls;
        r.finishReason = "tool_calls";
        return r;
    }

    
    private static boolean hasRealLookingName(JSONArray raw) {
        if (raw == null) return false;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject o = raw.optJSONObject(i);
            if (o != null && looksLikeToolName(o.optString("name", "").trim())) return true;
        }
        return false;
    }

    private static String brief(String s) {
        if (s == null) return "";
        s = s.replace("\r", " ").replace("\n", " ");
        return s.length() <= 160 ? s : s.substring(0, 160) + "...";
    }

    
    private static List<int[]> findBareJsonSpans(String content) {
        List<int[]> out = new ArrayList<int[]>();
        Matcher m = ToolMarkup.BARE_JSON_SIG.matcher(content);
        while (m.find()) {
            int start = m.start();
            if (!out.isEmpty() && start < out.get(out.size() - 1)[1]) continue;
            int end = JsonRepair.balancedEnd(content, start);
            if (end < 0) end = content.length();
            out.add(new int[]{start, end});
            if (out.size() >= 4) break;
        }
        return out;
    }

    
    public static String cutSpans(String tail, int offset, List<int[]> spans) {
        if (tail == null || tail.isEmpty() || spans == null || spans.isEmpty()) return tail;
        List<int[]> rel = new ArrayList<int[]>();
        for (int[] sp : spans) {
            int s0 = Math.max(sp[0], offset) - offset;
            int e0 = Math.min(sp[1], offset + tail.length()) - offset;
            if (e0 > s0) rel.add(new int[]{s0, e0});
        }
        return ToolMarkup.removeSpans(tail, rel);
    }

    
    private static String removeRanges(String text, List<int[]> ranges) {
        if (ranges.isEmpty()) return text;
        StringBuilder sb = new StringBuilder();
        int cur = 0;
        for (int[] rg : ranges) {
            int s0 = rg[0], e0 = rg[1];
            if (s0 > cur) sb.append(text, cur, s0);
            if (e0 > cur) cur = e0;
        }
        if (cur < text.length()) sb.append(text, cur, text.length());
        return sb.toString();
    }

    
    private static boolean inCodeFence(String content, int idx) {
        int count = 0, i = -1;
        while (true) {
            i = content.indexOf("```", i + 1);
            if (i < 0 || i >= idx) break;
            count++;
        }
        return (count % 2) == 1;
    }

    
    private static final java.util.regex.Pattern DS_NATIVE_BLOCK = java.util.regex.Pattern.compile(
            "(?:<\\s*[|\\uFF5C]?\\s*tool[\\s_\\u2581]*call[\\s_\\u2581]*begin[\\s_\\u2581]*[|\\uFF5C]?>)?"
                    + "(?:function\\s*)?<\\s*[|\\uFF5C]?\\s*tool[\\s_\\u2581]*sep[\\s_\\u2581]*[|\\uFF5C]?>\\s*"
                    + "([A-Za-z0-9_.-]+)\\s*"
                    + "(?:```(?:json)?\\s*)?(\\{.*?\\}|\\[.*?\\])(?:\\s*```)?"
                    + "(?:<\\s*/?[|\\uFF5C]?\\s*tool[\\s_\\u2581]*call[\\s_\\u2581]*end[\\s_\\u2581]*[|\\uFF5C]?>)?",
            java.util.regex.Pattern.DOTALL | java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern XML_TOOL_CALL = java.util.regex.Pattern.compile(
            "(?:<\\s*tool_call\\s*>)?\\s*<name>\\s*([A-Za-z0-9_.-]+)\\s*</name>\\s*<arguments>\\s*(.*?)\\s*</arguments>(?:\\s*<\\s*/\\s*tool_call\\s*>)?"
                    + "|<\\s*tool_call\\s*>\\s*(?:```(?:json)?\\s*)?(\\{.*?\\})(?:\\s*```)?\\s*<\\s*/\\s*tool_call\\s*>",
            java.util.regex.Pattern.DOTALL | java.util.regex.Pattern.CASE_INSENSITIVE);

    public static String matchAllowedName(String name, java.util.Set<String> allowedNames) {
        if (name == null || allowedNames == null || allowedNames.isEmpty()) return null;
        String clean = name.trim();
        for (String n : allowedNames) {
            if (n != null && n.trim().equalsIgnoreCase(clean)) return n.trim();
        }
        String cleanNorm = clean.replace('-', '_');
        for (String n : allowedNames) {
            if (n != null && n.trim().replace('-', '_').equalsIgnoreCase(cleanNorm)) return n.trim();
        }
        String cleanLow = cleanNorm.toLowerCase(java.util.Locale.ROOT);
        String cleanNoMcp = cleanLow.startsWith("mcp_") ? cleanLow.substring(4) : cleanLow;
        for (String n : allowedNames) {
            if (n == null) continue;
            String nLow = n.trim().replace('-', '_').toLowerCase(java.util.Locale.ROOT);
            String nNoMcp = nLow.startsWith("mcp_") ? nLow.substring(4) : nLow;
            if (nLow.endsWith("_" + cleanLow) || nNoMcp.equals(cleanNoMcp) || nNoMcp.endsWith("_" + cleanNoMcp)
                    || cleanLow.endsWith("_" + nLow)) {
                return n.trim();
            }
        }
        return null;
    }

    private static JSONArray filterCalls(JSONArray calls, java.util.Set<String> allowedNames) {
        if (calls == null) return null;
        boolean hasList = allowedNames != null && !allowedNames.isEmpty();
        JSONArray out = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.optJSONObject(i);
            if (c == null) continue;
            String name = c.optString("name", "").trim();
            if (name.isEmpty()) continue;
            if (hasList) {
                String matched = matchAllowedName(name, allowedNames);
                if (matched == null) continue;
                try { c.put("name", matched); } catch (Exception ignored) {}
            } else if (!looksLikeToolName(name)) {
                continue;
            }
            out.put(c);
        }
        return out;
    }

    
    static boolean looksLikeToolName(String n) {
        if (n == null || n.isEmpty() || n.length() > 128) return false;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isWhitespace(c)) return false;
            if ((c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFF00 && c <= 0xFFEF) || (c >= 0x3000 && c <= 0x303F)) return false;
        }
        return true;
    }

    private static JSONArray parseNativeGeminiCalls(String s) {
        if (s == null || s.isEmpty()) return null;
        JSONArray out = new JSONArray();
        java.util.regex.Matcher m = DS_NATIVE_BLOCK.matcher(s);
        while (m.find()) {
            String name = m.group(1);
            String argsStr = m.group(2);
            if (name != null && !name.trim().isEmpty()) {
                JSONObject call = new JSONObject();
                try {
                    call.put("name", name.trim());
                    putArgs(call, argsStr);
                    out.put(call);
                } catch (Exception ignored) {}
            }
        }
        if (out.length() > 0) return out;

        java.util.regex.Matcher xm = XML_TOOL_CALL.matcher(s);
        while (xm.find()) {
            String name = xm.group(1);
            String argsStr = xm.group(2);
            String jsonDirect = xm.group(3);
            if (name != null && !name.trim().isEmpty()) {
                JSONObject call = new JSONObject();
                try {
                    call.put("name", name.trim());
                    putArgs(call, argsStr);
                    out.put(call);
                } catch (Exception ignored) {}
            } else if (jsonDirect != null) {
                JSONObject o = tryObject(jsonDirect);
                if (o != null) {
                    JSONArray wrapped = wrapCalls(o);
                    if (wrapped != null && wrapped.length() > 0) {
                        for (int k = 0; k < wrapped.length(); k++) out.put(wrapped.opt(k));
                    }
                }
            }
        }
        if (out.length() > 0) return out;

        return null;
    }

    
    public static JSONArray parseDsmlCalls(String s) {
        if (s == null || s.isEmpty()) return null;
        JSONArray out = new JSONArray();
        Matcher m = DSML_INVOKE_BLOCK.matcher(s);
        while (m.find()) {
            String attrs = m.group(1);
            String body = m.group(2);
            String name = attrValue(attrs, "name");
            if (name == null || name.trim().isEmpty()) continue;
            JSONObject args = new JSONObject();
            boolean any = false;
            Matcher pm = DSML_PARAM_BLOCK.matcher(body);
            while (pm.find()) {
                any = true;
                String pattrs = pm.group(1);
                String pname = attrValue(pattrs, "name");
                String sflag = attrValue(pattrs, "string");
                String raw = decodeXml(pm.group(2).trim());
                if (pname == null) pname = "";
                Object val = parseDsmlValue(raw, "true".equalsIgnoreCase(sflag));
                if (pname.equalsIgnoreCase("arguments") || pname.equalsIgnoreCase("args")) {
                    JSONObject jo = null;
                    if (val instanceof JSONObject) jo = (JSONObject) val;
                    else if (val instanceof String) jo = tryObject((String) val);
                    if (jo != null) {
                        Iterator<String> it = jo.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            try { args.put(k, jo.get(k)); } catch (Exception ignored) {}
                        }
                    } else {
                        try { args.put(pname, val); } catch (Exception ignored) {}
                    }
                } else {
                    try { args.put(pname, val); } catch (Exception ignored) {}
                }
            }
            if (!any) {
                JSONObject jo = tryObject(body);
                if (jo != null) {
                    Iterator<String> it = jo.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        try { args.put(k, jo.get(k)); } catch (Exception ignored) {}
                    }
                }
            }
            JSONObject call = new JSONObject();
            try {
                call.put("name", name.trim());
                call.put("arguments", args);
                out.put(call);
            } catch (Exception ignored) {}
        }
        return out.length() > 0 ? out : null;
    }

    private static String attrValue(String attrs, String key) {
        if (attrs == null) return null;
        Matcher m = DSML_ATTR.matcher(attrs);
        while (m.find()) {
            if (key.equalsIgnoreCase(m.group(1))) {
                String v = m.group(2) != null ? m.group(2)
                        : (m.group(3) != null ? m.group(3) : m.group(4));
                return v == null ? null : decodeXml(v);
            }
        }
        return null;
    }

    private static String decodeXml(String s) {
        if (s == null) return "";
        return s.replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    private static Object parseDsmlValue(String raw, boolean asString) {
        String v = decodeXml(raw == null ? "" : raw.trim());
        if (asString) return v;
        String t = v.trim();
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                if (t.startsWith("{")) return new JSONObject(t);
                return new JSONArray(t);
            } catch (Throwable ignored) {}
        }
        if ("true".equalsIgnoreCase(t)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(t)) return Boolean.FALSE;
        if ("null".equalsIgnoreCase(t)) return JSONObject.NULL;
        try { return Integer.valueOf(t); } catch (Throwable ignored) {}
        try { return Long.valueOf(t); } catch (Throwable ignored) {}
        try { return Double.valueOf(t); } catch (Throwable ignored) {}
        return v;
    }

    public static JSONArray parseToolCalls(String inner) {
        if (inner == null) return null;
        String s = inner.trim();
        if (s.isEmpty()) return null;

        JSONArray dsmlCalls = parseDsmlCalls(s);
        if (dsmlCalls != null && dsmlCalls.length() > 0 && namesSane(dsmlCalls)) {
            return dsmlCalls;
        }

        JSONArray nativeCalls = parseNativeGeminiCalls(s);
        if (nativeCalls != null && nativeCalls.length() > 0 && namesSane(nativeCalls)) {
            return nativeCalls;
        }

        s = s.replaceAll("^(?s)```[a-zA-Z0-9]*\\s*", "").replaceAll("(?s)```\\s*$", "").trim();
        if (s.isEmpty()) return null;

        List<String> cands = new ArrayList<String>();
        cands.add(s);
        String rb = JsonRepair.tryRebuild(s);
        if (rb != null && !rb.equals(s)) cands.add(rb);
        String fw = JsonRepair.normalizeFullWidth(s);
        if (!fw.equals(s)) {
            cands.add(fw);
            String rb2 = JsonRepair.tryRebuild(fw);
            if (rb2 != null && !rb2.equals(fw)) cands.add(rb2);
        }
        for (String cand : cands) {
            JSONArray res = parseCore(cand);
            if (res != null && res.length() > 0 && namesSane(res)) return res;

            JSONArray nc = parseNativeGeminiCalls(cand);
            if (nc != null && nc.length() > 0 && namesSane(nc)) return nc;
        }
        return null;
    }

    
    private static boolean namesSane(JSONArray calls) {
        if (calls == null) return false;
        for (int i = 0; i < calls.length(); i++) {
            JSONObject o = calls.optJSONObject(i);
            if (o == null) return false;
            String n = o.optString("name", "").trim();
            if (n.isEmpty() || n.length() > 128) return false;
            for (int j = 0; j < n.length(); j++) {
                char c = n.charAt(j);
                if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '\\' || c == '{' || c == '}'
                        || c == '[' || c == ']' || c == ',' || c == '\uFF1A' || c == '\uFF0C') return false;
            }
        }
        return true;
    }

    
    private static JSONArray parseCore(String s) {

        int lb = s.indexOf('['), rb = s.lastIndexOf(']');
        if (lb >= 0 && rb > lb) {
            JSONArray a = tryArray(s.substring(lb, rb + 1));
            if (a != null) { JSONArray nn = normalizeCalls(a); if (nn.length() > 0) return nn; }
        }

        JSONArray a2 = tryArray(s);
        if (a2 != null) { JSONArray nn = normalizeCalls(a2); if (nn.length() > 0) return nn; }
        JSONObject o2 = tryObject(s);
        if (o2 != null) { JSONArray nn = wrapCalls(o2); if (nn.length() > 0) return nn; }


        JSONArray loose = normalizeLoose(LooseJson.parse(s));
        if (loose != null && loose.length() > 0) return loose;


        for (String ch : extractObjects(s)) {
            JSONObject o = tryObject(ch);
            if (o != null) { JSONArray nn = wrapCalls(o); if (nn.length() > 0) return nn; }
            JSONArray n2 = normalizeLoose(LooseJson.parse(ch));
            if (n2 != null && n2.length() > 0) return n2;
        }
        return null;
    }

    private static JSONArray wrapCalls(JSONObject o) {

        String[] keys = {"tool_calls", "tool_call", "function_calls", "calls"};
        for (String k : keys) {
            JSONArray arr = o.optJSONArray(k);
            if (arr != null) {
                JSONArray nn0 = normalizeCalls(arr);
                if (nn0.length() > 0) return nn0;
            }
        }
        JSONArray a = new JSONArray();
        a.put(o);
        return normalizeCalls(a);
    }

    private static JSONArray normalizeLoose(Object v) {
        if (v instanceof JSONArray) return normalizeCalls((JSONArray) v);
        if (v instanceof JSONObject) return wrapCalls((JSONObject) v);
        return null;
    }

    private static JSONArray tryArray(String s) {
        try { return new JSONArray(s); } catch (Exception e) { return null; }
    }
    private static JSONObject tryObject(String s) {
        try { return new JSONObject(s); } catch (Exception e) { return null; }
    }

    
    private static JSONArray normalizeCalls(JSONArray a) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject item = a.optJSONObject(i);
            if (item == null) continue;
            String name = firstString(item, "name", "tool_name", "tool");
            if (name.isEmpty()) {
                JSONObject fn = item.optJSONObject("function");
                if (fn != null) name = firstString(fn, "name", "tool_name", "tool");
            }
            if (name.isEmpty()) continue;
            Object args = item.opt("arguments");
            if (args == null) args = item.opt("parameters");
            if (args == null) args = item.opt("args");
            if (args == null) args = item.opt("input");
            if (args == null) {
                JSONObject fn = item.optJSONObject("function");
                if (fn != null) args = fn.opt("arguments");
            }
            JSONObject call = new JSONObject();
            try {
                call.put("name", name);
                putArgs(call, args);
            } catch (Exception ignored) {}
            out.put(call);
        }
        return out;
    }

    private static String firstString(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "").trim();
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    
    private static void putArgs(JSONObject call, Object args) throws Exception {

        if (args instanceof JSONArray) {
            JSONArray arr = (JSONArray) args;
            if (arr.length() == 1 && arr.opt(0) instanceof JSONObject) args = arr.opt(0);
        }
        if (args instanceof JSONObject || args instanceof JSONArray) {
            call.put("arguments", LooseJson.normalizeJsonStrings(args));
            return;
        }
        String as = args == null ? "" : String.valueOf(args).trim();
        if (as.isEmpty() || "{}".equals(as)) { call.put("arguments", new JSONObject()); return; }
        JSONObject ao = tryObject(as);
        if (ao != null) { call.put("arguments", LooseJson.normalizeJsonStrings(ao)); return; }
        Object lo = LooseJson.parse(as);
        if (lo instanceof JSONObject || lo instanceof JSONArray) { call.put("arguments", LooseJson.normalizeJsonStrings(lo)); return; }
        call.put("arguments", new JSONObject());
        call.put("_raw_args", as);
    }

    
    private static List<String> extractObjects(String s) {
        List<String> out = new ArrayList<String>();
        int depth = 0, start = -1;
        boolean inStr = false;
        char q = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; continue; }
                if (c == q) inStr = false;
                continue;
            }
            if (c == '"' || c == '\'') { inStr = true; q = c; continue; }
            if (c == '{') { if (depth == 0) start = i; depth++; }
            else if (c == '}') { depth--; if (depth == 0 && start >= 0) { out.add(s.substring(start, i + 1)); start = -1; } }
        }
        return out;
    }

    

    public static String newId() { return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24); }

    /**
     * Rough token estimate.
     * - CJK characters: ~1 token each (Gemini tokenizer is CJK-aware).
     * - Other characters: ~4 chars per token (typical BPE ratio).
     */
    public static int estTokens(String s) {
        if (s == null || s.isEmpty()) return 0;
        long cjk = 0, other = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                    || (c >= 0x3040 && c <= 0x30FF) || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            } else {
                other++;
            }
        }
        return Math.max(1, (int) Math.ceil(cjk + other / 4.0));
    }

    public static JSONObject buildMessage(String thinking, String content, JSONArray toolCalls) {
        JSONObject msg = new JSONObject();
        try {
            msg.put("role", "assistant");
            if (toolCalls != null && toolCalls.length() > 0) {
                msg.put("content", content == null || content.isEmpty() ? JSONObject.NULL : content);
                msg.put("tool_calls", toOpenAiToolCalls(toolCalls));
            } else {
                msg.put("content", content == null ? "" : content);
            }
            if (thinking != null && !thinking.isEmpty()) msg.put("reasoning_content", thinking);
        } catch (Exception ignored) {}
        return msg;
    }

    public static JSONArray toOpenAiToolCalls(JSONArray calls) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.optJSONObject(i);
            if (c == null) continue;
            String name = c.optString("name");
            String argStr = argStringOf(c);
            JSONObject tc = new JSONObject();
            JSONObject fn = new JSONObject();
            try {
                fn.put("name", name);
                fn.put("arguments", argStr);
                tc.put("id", "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 22));
                tc.put("type", "function");
                tc.put("function", fn);
            } catch (Exception ignored) {}
            out.put(tc);
        }
        return out;
    }

    
    private static String argStringOf(JSONObject c) {
        Object args = c.opt("arguments");
        String raw = c.optString("_raw_args", "");
        String text;
        if (args instanceof JSONObject && ((JSONObject) args).length() == 0 && !raw.isEmpty()) text = raw;
        else if (args == null) text = raw;
        else if (args instanceof String) text = (String) args;
        else text = args.toString();
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "{}";

        try { return new JSONObject(t).toString(); } catch (Exception ignored) { }
        try { return new JSONArray(t).toString(); } catch (Exception ignored) { }
        Object parsed = LooseJson.parse(t);
        if (parsed instanceof JSONObject) return ((JSONObject) parsed).toString();
        if (parsed instanceof JSONArray) return ((JSONArray) parsed).toString();
        return t;
    }

    public static JSONObject buildCompletion(String id, String model, long created,
                                             String thinking, String content, JSONArray toolCalls, String finishReason,
                                             int promptTokens, int completionTokens) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("object", "chat.completion");
            o.put("created", created);
            o.put("model", model);
            JSONArray choices = new JSONArray();
            JSONObject ch = new JSONObject();
            ch.put("index", 0);
            ch.put("message", buildMessage(thinking, content, toolCalls));
            ch.put("finish_reason", finishReason);
            choices.put(ch);
            o.put("choices", choices);
            JSONObject usage = new JSONObject();
            usage.put("prompt_tokens", promptTokens);
            usage.put("completion_tokens", completionTokens);
            usage.put("total_tokens", promptTokens + completionTokens);
            o.put("usage", usage);
        } catch (Exception ignored) {}
        return o;
    }

    
    public static String chunk(String id, String model, long created, JSONObject delta, String finishReason) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("object", "chat.completion.chunk");
            o.put("created", created);
            o.put("model", model);
            JSONArray choices = new JSONArray();
            JSONObject ch = new JSONObject();
            ch.put("index", 0);
            ch.put("delta", delta);
            ch.put("finish_reason", finishReason == null ? JSONObject.NULL : finishReason);
            choices.put(ch);
            o.put("choices", choices);
        } catch (Exception ignored) {}
        return o.toString();
    }

    public static JSONObject modelsList() {
        JSONObject o = new JSONObject();
        try {
            o.put("object", "list");
            JSONArray data = new JSONArray();
            data.put(model("gemini", "Gemini (web)"));
            o.put("data", data);
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject model(String id, String desc) {
        JSONObject m = new JSONObject();
        try { m.put("id", id); m.put("object", "model"); m.put("created", 1700000000); m.put("owned_by", "gemini-web"); } catch (Exception ignored) {}
        return m;
    }
}
