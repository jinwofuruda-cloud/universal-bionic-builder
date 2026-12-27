package com.hiweny.geminiagent;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public final class ToolMarkup {

    private ToolMarkup() {}


    private static final String BAR = "[|\\uFF5C]\\s*";

    private static final String BAROPT = "(?:[|\\uFF5C]\\s*)?";

    private static final String SEP = "[\\s_\\u2581|\\uFF5C]*";

    
    public static final Pattern STRONG = Pattern.compile(
            "<\\s*/?\\s*" + BAROPT + "\\s*tool" + SEP + "(?:calls?|call)" + SEP + "(?:begin|end|sep)" + SEP + BAROPT + ">"
                    + "|<\\s*/?\\s*tool_calls?\\s*>",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern BEGIN = Pattern.compile(
            "<\\s*/?\\s*" + BAROPT + "\\s*tool" + SEP + "(?:calls?|call)" + SEP + "begin" + SEP + BAROPT + ">"
                    + "|<\\s*tool_calls?\\s*>",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern END = Pattern.compile(
            "<\\s*/?\\s*" + BAROPT + "\\s*tool" + SEP + "(?:calls?|call)" + SEP + "end" + SEP + BAROPT + ">"
                    + "|<\\s*/\\s*tool_calls?\\s*>",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern NATIVE_SEP = Pattern.compile(
            "(?:function\\s*)?<\\s*" + BAROPT + "\\s*tool" + SEP + "sep" + SEP + BAROPT + ">",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern JSON_SIG = Pattern.compile("\\{\\s*\"tool_calls\"\\s*:");

    
    public static final Pattern BARE_JSON_SIG = Pattern.compile(
            "\\{\\s*\"(?:tool_calls?|function_calls?|calls)\"\\s*:|\\[\\s*\\{\\s*\"name\"\\s*:",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern BAR_WRAP = Pattern.compile(
            "<\\s*/?\\s*" + BAR + "[A-Za-z0-9_\\s\\u2581|\\uFF5C]{0,40}" + BAR + ">",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern BAR_LOOSE = Pattern.compile(
            "<[^<\\n]{0,24}?[|\\uFF5C][^<\\n]{0,120}?[|\\uFF5C]\\s*/?\\s*>",
            Pattern.CASE_INSENSITIVE);

    
    public static final Pattern DSML_BLOCK = Pattern.compile(
            "<\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*calls?[|\\uFF5C\\s]*>.*?<\\s*/\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*calls?[|\\uFF5C\\s]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public static final Pattern DSML_INVOKE = Pattern.compile(
            "<\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*invoke\\b[^>]*>",
            Pattern.CASE_INSENSITIVE);

    public static final Pattern DSML_TAG = Pattern.compile(
            "<\\s*/?\\s*[|\\uFF5C\\s]*DSML[|\\uFF5C\\s]*[^>]*>",
            Pattern.CASE_INSENSITIVE);

    public static final Pattern WEAK_LINE = Pattern.compile(
            "(?:^|\\n)[ \\t]*(?:in)?voke\\s*>[ \\t]*(?=\\n|$)"
                    + "|(?:^|\\n)[ \\t]*calls?\\s*>[ \\t]*(?=\\n|$)"
                    + "|(?:^|\\n)[ \\t]*</?[ \\t]*[|\\uFF5C]?[ \\t]*(?:tool[\\s_\\u2581]*)?(?:calls?|call)[\\s_\\u2581]*(?:begin|end|sep)?[ \\t]*[|\\uFF5C]?[ \\t]*>[ \\t]*(?=\\n|$)",
            Pattern.CASE_INSENSITIVE);

    
    private static final Pattern PARTIAL_TAIL = Pattern.compile(
            "<\\s*/?\\s*(?:[|\\uFF5C]\\s*)?(?:tool[\\s_\\u2581]*)?(?:calls?|call)[\\s_\\u2581]*(?:begin|end|sep)?[\\s_\\u2581]*[|\\uFF5C]?\\s*$",
            Pattern.CASE_INSENSITIVE);

    
    public static int earliestSignal(String text) {
        return earliestSignal(text, false);
    }

    
    public static int earliestSignal(String text, boolean allowBareJson) {
        if (text == null || text.isEmpty()) return -1;
        int best = -1;
        Matcher m = STRONG.matcher(text);
        if (m.find()) best = m.start();
        Matcher j = JSON_SIG.matcher(text);
        if (j.find() && (best < 0 || j.start() < best)) best = j.start();
        if (allowBareJson) {
            Matcher b = BARE_JSON_SIG.matcher(text);
            if (b.find() && (best < 0 || b.start() < best)) best = b.start();
        }
        Matcher d = DSML_BLOCK.matcher(text);
        if (d.find() && (best < 0 || d.start() < best)) best = d.start();
        Matcher di = DSML_INVOKE.matcher(text);
        if (di.find() && (best < 0 || di.start() < best)) best = di.start();
        return best;
    }

    
    public static int partialTailStart(String text, int maxLen) {
        if (text == null || text.isEmpty()) return -1;
        int from = Math.max(0, text.length() - maxLen);
        int i = text.lastIndexOf('<');
        if (i < from) return -1;
        String frag = text.substring(i);
        if (frag.indexOf('>') >= 0) return -1;
        return PARTIAL_TAIL.matcher(frag).find() ? i : -1;
    }

    
    public static int safeEmitEnd(String text, int hold) {
        return safeEmitEnd(text, hold, false);
    }

    public static int safeEmitEnd(String text, int hold, boolean allowBareJson) {
        if (text == null || text.isEmpty()) return 0;
        int m = earliestSignal(text, allowBareJson);
        if (m >= 0) return m;
        int p = partialTailStart(text, 72);
        if (p >= 0) return p;
        return Math.max(0, text.length() - hold);
    }

    
    public static boolean looksLikeToolCallJson(String s) {
        if (s == null || s.isEmpty()) return false;
        String t = s.toLowerCase();
        if (t.contains("tool_sep") || t.contains("tool\u2581sep") || t.contains("tool sep")
                || t.contains("<tool_call") || t.contains("tool_call_begin") || t.contains("tool\u2581call\u2581begin")) return true;
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        if (i >= s.length()) return false;
        char c = s.charAt(i);
        if (c != '{' && c != '[') return false;
        return t.contains("\"name\"") || t.contains("tool_calls")
                || t.contains("\"arguments\"") || t.contains("\"parameters\"") || t.contains("\"function\"");
    }

    
    public static String removeSpans(String text, List<int[]> spans) {
        if (text == null || text.isEmpty() || spans == null || spans.isEmpty()) return text;
        StringBuilder sb = new StringBuilder();
        int cur = 0;
        for (int[] sp : spans) {
            int s0 = sp[0], e0 = sp[1];
            if (s0 > cur) sb.append(text, cur, s0);
            if (e0 > cur) cur = e0;
        }
        if (cur < text.length()) sb.append(text, cur, text.length());
        return sb.toString();
    }

    
    public static String stripStray(String text) {
        if (text == null || text.isEmpty()) return text;
        String low = text.toLowerCase();
        // Tightened fast-path: require actual markup markers, not just the word "calls".
        // "function calls", "API calls" etc. are normal prose and must not trigger stripping.
        boolean fast = low.contains("voke>") || low.contains("calls>")
                || low.contains("calls_begin") || low.contains("calls_end")
                || low.contains("tool\u2581calls") || low.contains("tool_calls")
                || low.contains("tool calls") || low.contains("|tool") || low.contains("\uFF5Ctool")
                || low.contains("<tool") || low.contains("invoke") || low.contains("dsml");
        if (!fast) return text;
        String out = STRONG.matcher(text).replaceAll("");
        out = DSML_BLOCK.matcher(out).replaceAll("");
        out = DSML_TAG.matcher(out).replaceAll("");
        out = BAR_WRAP.matcher(out).replaceAll("");
        out = BAR_LOOSE.matcher(out).replaceAll("");
        Matcher wm = WEAK_LINE.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (wm.find()) {
            String v = wm.group();
            wm.appendReplacement(sb, Matcher.quoteReplacement(v.startsWith("\n") ? "\n" : ""));
        }
        wm.appendTail(sb);
        return sb.toString();
    }
}
