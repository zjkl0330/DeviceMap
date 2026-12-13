package com.zjkl.devicemap;

import org.json.JSONArray;
import org.json.JSONObject;

/** 把 document.cookie 字符串转成 Cookie 数组。 */
public class CookieUtil {

    /**
     * 解析形如 "a=1; b=2" 的串。
     * domain 统一给 .vivo.com.cn / .vivo.com 两套，覆盖接口与登录域。
     */
    public static JSONArray parse(String cookieString) throws Exception {
        JSONArray out = new JSONArray();
        if (cookieString == null) return out;
        String[] parts = cookieString.split(";");
        for (String p : parts) {
            String s = p.trim();
            if (s.length() == 0) continue;
            int eq = s.indexOf('=');
            if (eq <= 0) continue;
            String name = s.substring(0, eq).trim();
            String value = s.substring(eq + 1).trim();
            if (name.length() == 0) continue;
            // 跳过明显不是鉴权的
            if ("_ga".equals(name) || "_gid".equals(name)) continue;

            boolean isCsrf = "vivo_yun_csrftoken".equals(name);
            add(out, name, value, ".vivo.com.cn", isCsrf);
            if (name.startsWith("vivo_account_cookie_iqoo")) {
                add(out, name, value, ".vivo.com", isCsrf);
                add(out, name, value, "webcloud.vivo.com.cn", isCsrf);
                add(out, name, value, "find.vivo.com.cn", isCsrf);
            }
        }
        return out;
    }

    private static void add(JSONArray arr, String name, String value, String domain,
                            boolean csrf) throws Exception {
        // 去重
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (name.equals(o.optString("name")) && domain.equals(o.optString("domain"))) return;
        }
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("value", value);
        o.put("domain", domain);
        o.put("path", "/");
        o.put("secure", true);
        arr.put(o);
    }
}
