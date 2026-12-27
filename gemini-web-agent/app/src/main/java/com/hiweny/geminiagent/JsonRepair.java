package com.hiweny.geminiagent;


public final class JsonRepair {

    private JsonRepair() {}

    
    public static String normalizeFullWidth(String s) {
        if (s == null || s.isEmpty()) return s;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\uFF1A' || c == '\uFF02' || c == '\uFF0C' || c == '\uFF5B' || c == '\uFF5D'
                    || c == '\uFF3B' || c == '\uFF3D' || c == '\u201C' || c == '\u201D'
                    || c == '\u3014' || c == '\u3015') { has = true; break; }
        }
        if (!has) return s;

        StringBuilder sb = new StringBuilder(s.length());
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inStr) {
                sb.append(ch);
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
                continue;
            }
            switch (ch) {
                case '\u201C': case '\u201D': sb.append('"'); inStr = true; break;
                case '\uFF02': sb.append('"'); inStr = true; break;
                case '\uFF1A': sb.append(':'); break;
                case '\uFF0C': sb.append(','); break;
                case '\uFF5B': case '\u3014': sb.append('{'); break;
                case '\uFF5D': case '\u3015': sb.append('}'); break;
                case '\uFF3B': sb.append('['); break;
                case '\uFF3D': sb.append(']'); break;
                case '"': sb.append(ch); inStr = true; break;
                default: sb.append(ch); break;
            }
        }
        return sb.toString();
    }

    
    public static String tryRebuild(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty()) return null;
        if (t.charAt(0) != '{' && t.charAt(0) != '[') return null;

        StringBuilder sb = new StringBuilder(t.length() + 16);
        java.util.List<Character> stack = new java.util.ArrayList<Character>();
        boolean inStr = false, esc = false;
        int insertions = 0;

        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (inStr) {
                sb.append(ch);
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
                continue;
            }
            if (ch == '"') { inStr = true; sb.append(ch); continue; }
            if (ch == '{' || ch == '[') { stack.add(ch); sb.append(ch); continue; }
            if (ch == '}' || ch == ']') {
                char want = ch == '}' ? '{' : '[';
                while (!stack.isEmpty() && stack.get(stack.size() - 1) != want) {
                    if (insertions >= 8) return null;
                    sb.append(stack.get(stack.size() - 1) == '{' ? '}' : ']');
                    stack.remove(stack.size() - 1);
                    insertions++;
                }
                if (stack.isEmpty()) return null;
                stack.remove(stack.size() - 1);
                sb.append(ch);
                continue;
            }
            if (ch == ',') {


                int bi = stack.indexOf('[');
                if ((bi == 0 || bi == 1) && stack.size() - bi - 1 == 1 && stack.get(stack.size() - 1) == '{'
                        && nextStartsCallElement(t, i + 1)) {
                    if (insertions >= 8) return null;
                    sb.append('}');
                    stack.remove(stack.size() - 1);
                    insertions++;
                }
                sb.append(ch);
                continue;
            }
            sb.append(ch);
        }

        if (inStr) return null;
        if (insertions > 8) return null;
        while (!stack.isEmpty()) {
            sb.append(stack.get(stack.size() - 1) == '{' ? '}' : ']');
            stack.remove(stack.size() - 1);
        }
        return sb.toString();
    }

    private static boolean nextStartsCallElement(String t, int i) {
        while (i < t.length() && Character.isWhitespace(t.charAt(i))) i++;
        return startsAt(t, i, "{\"name\":") || startsAt(t, i, "{\"name\" :") || startsAt(t, i, "{ \"name\"");
    }

    private static boolean startsAt(String t, int i, String p) {
        return i >= 0 && i + p.length() <= t.length() && t.regionMatches(i, p, 0, p.length());
    }

    
    public static int balancedEnd(String text, int start) {
        if (text == null || start < 0 || start >= text.length()) return -1;
        char open = text.charAt(start);
        if (open != '{' && open != '[') return -1;
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; continue; }
            if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') {
                depth--;
                if (depth == 0) return i + 1;
            }
        }
        return -1;
    }
}
