package com.hiweny.geminiagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;


public final class ToolArgsFixer {

    private ToolArgsFixer() {
    }

    
    public static int fix(JSONArray calls, JSONArray tools) {
        int fixedCount = 0;
        if (calls == null || tools == null || tools.length() == 0) return 0;
        Map<String, Map<String, String>> index = buildIndex(tools);
        if (index.isEmpty()) return 0;

        for (int i = 0; i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            if (call == null) continue;
            String name = call.optString("name", "").trim();
            if (name.isEmpty()) continue;
            Map<String, String> props = index.get(name);
            if (props == null || props.isEmpty()) continue;

            JSONObject args = call.optJSONObject("arguments");
            if (args == null) continue;
            List<String> keys = new ArrayList<>();
            for (Iterator<String> it = args.keys(); it.hasNext(); ) keys.add(it.next());
            for (String k : keys) {
                Object v = args.opt(k);
                if (v == null || v instanceof String) continue;
                if (!(v instanceof JSONObject) && !(v instanceof JSONArray)) continue;
                if (!"string".equals(props.get(k))) continue;
                try {
                    args.put(k, v.toString());
                    fixedCount++;
                    Util.log("Normalisasi argumen alat: " + name + "." + k + ": dideklarasikan string, objek/array diserialisasi menjadi string");
                } catch (Exception ignored) {
                }
            }
        }
        return fixedCount;
    }

    
    private static Map<String, Map<String, String>> buildIndex(JSONArray tools) {
        Map<String, Map<String, String>> idx = new HashMap<>();
        if (tools == null) return idx;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            if (fn == null) fn = t;
            String name = fn.optString("name", "").trim();
            if (name.isEmpty()) continue;

            Map<String, String> props = new HashMap<>();
            JSONObject prms = asObject(fn.opt("parameters"));
            JSONObject properties = prms == null ? null : prms.optJSONObject("properties");
            if (properties != null) {
                for (Iterator<String> it = properties.keys(); it.hasNext(); ) {
                    String k = it.next();
                    Set<String> types = new HashSet<>();
                    collectTypes(properties.opt(k), types);
                    props.put(k, decide(types));
                }
            }
            idx.put(name, props);
        }
        return idx;
    }

    
    private static JSONObject asObject(Object o) {
        if (o instanceof JSONObject) return (JSONObject) o;
        if (o instanceof String) {
            String s = ((String) o).trim();
            if (s.isEmpty()) return null;
            try {
                return new JSONObject(s);
            } catch (Exception ignored) {
            }
            Object v = LooseJson.parse(s);
            if (v instanceof JSONObject) return (JSONObject) v;
        }
        return null;
    }

    
    private static void collectTypes(Object node, Set<String> out) {
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                Object x = a.opt(i);
                if (x instanceof String) out.add(((String) x).trim().toLowerCase(Locale.ROOT));
            }
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject o = (JSONObject) node;
        Object tp = o.opt("type");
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
            JSONArray arr = o.optJSONArray(key);
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) collectTypes(arr.opt(i), out);
        }
    }

    
    private static String decide(Set<String> types) {
        if (types.isEmpty()) return "";
        if (types.contains("object") || types.contains("array")) return "other";
        if (types.contains("string")) return "string";
        return "other";
    }
}
