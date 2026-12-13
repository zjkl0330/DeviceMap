package com.zjkl.devicemap;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地存储：账号 Cookie、我的位置。
 * 全部在 App 自己的 SharedPreferences 里，换手机靠导出/导入迁移。
 */
public class Store {

    private static final String PREF = "devicemap";

    private final SharedPreferences sp;

    public Store(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ 账号

    /** [{id,name,phone,ts,cookies:[{name,value,domain,path}]}] */
    public JSONArray accounts() {
        try {
            String s = sp.getString("accounts", "[]");
            return new JSONArray(s);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public void saveAccounts(JSONArray arr) {
        sp.edit().putString("accounts", arr.toString()).apply();
    }

    public String currentId() {
        return sp.getString("current", "");
    }

    public void setCurrent(String id) {
        sp.edit().putString("current", id == null ? "" : id).apply();
    }

    public JSONObject findAccount(String id) {
        JSONArray arr = accounts();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }

    public JSONObject currentAccount() {
        String id = currentId();
        if (id != null && id.length() > 0) {
            JSONObject a = findAccount(id);
            if (a != null) return a;
        }
        JSONArray arr = accounts();
        if (arr.length() > 0) {
            JSONObject a = arr.optJSONObject(0);
            if (a != null) setCurrent(a.optString("id"));
            return a;
        }
        return null;
    }

    /** 保存或更新一个账号；同 openid 覆盖。 */
    public JSONObject upsertAccount(JSONArray cookies, String name) throws Exception {
        String openid = null;
        boolean hasAuth = false;
        for (int i = 0; i < cookies.length(); i++) {
            JSONObject c = cookies.optJSONObject(i);
            if (c == null) continue;
            String n = c.optString("name");
            if ("vivo_account_cookie_iqoo_openid".equals(n)) openid = c.optString("value");
            if ("vivo_account_cookie_iqoo_authtoken".equals(n)) hasAuth = true;
        }
        if (!hasAuth) throw new Exception("没有 vivo 登录 Cookie，请先完成登录");
        String id = (openid != null && openid.length() > 0) ? openid : ("acc" + System.currentTimeMillis());

        JSONArray arr = accounts();
        JSONObject acc = new JSONObject();
        acc.put("id", id);
        acc.put("name", name != null && name.length() > 0 ? name : "vivo 账号");
        acc.put("phone", "");
        acc.put("ts", System.currentTimeMillis());
        acc.put("cookies", cookies);

        boolean replaced = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) {
                // 保留原来的名字
                String oldName = o.optString("name");
                if ((name == null || name.length() == 0) && oldName.length() > 0) {
                    acc.put("name", oldName);
                }
                arr.put(i, acc);
                replaced = true;
                break;
            }
        }
        if (!replaced) arr.put(acc);
        saveAccounts(arr);
        setCurrent(id);
        return acc;
    }

    public void deleteAccount(String id) {
        JSONArray arr = accounts();
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (id != null && id.equals(o.optString("id"))) continue;
            out.put(o);
        }
        saveAccounts(out);
        if (id != null && id.equals(currentId())) {
            setCurrent(out.length() > 0 ? out.optJSONObject(0).optString("id") : "");
        }
    }

    public List<String> cookieHeaderParts(String host) {
        List<String> out = new ArrayList<>();
        JSONObject acc = currentAccount();
        if (acc == null) return out;
        JSONArray cs = acc.optJSONArray("cookies");
        if (cs == null) return out;
        for (int i = 0; i < cs.length(); i++) {
            JSONObject c = cs.optJSONObject(i);
            if (c == null) continue;
            String dom = c.optString("domain");
            if (dom.startsWith(".")) dom = dom.substring(1);
            if (host.equals(dom) || host.endsWith("." + dom)) {
                out.add(c.optString("name") + "=" + c.optString("value"));
            }
        }
        return out;
    }

    public String cookieHeader(String host) {
        StringBuilder sb = new StringBuilder();
        for (String p : cookieHeaderParts(host)) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(p);
        }
        return sb.toString();
    }

    public String csrf() {
        JSONObject acc = currentAccount();
        if (acc == null) return "";
        JSONArray cs = acc.optJSONArray("cookies");
        if (cs == null) return "";
        for (int i = 0; i < cs.length(); i++) {
            JSONObject c = cs.optJSONObject(i);
            if (c != null && "vivo_yun_csrftoken".equals(c.optString("name"))) {
                return c.optString("value");
            }
        }
        return "";
    }

    public boolean hasAccount() {
        return currentAccount() != null;
    }

    // ------------------------------------------------------------ 我的位置

    /** {lat,lon,ts,accuracy,source} 或 null */
    public JSONObject myLocation() {
        try {
            String s = sp.getString("myLocation", "");
            if (s.length() == 0) return null;
            return new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    public void saveMyLocation(double lat, double lon, double accuracy, String source) {
        try {
            JSONObject o = new JSONObject();
            o.put("lat", lat);
            o.put("lon", lon);
            o.put("accuracy", accuracy);
            o.put("source", source);
            o.put("ts", System.currentTimeMillis());
            sp.edit().putString("myLocation", o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 位置微调（米）：东/北方向。用于兜底校准。 */
    public double[] offsetE() {
        return new double[]{
                sp.getFloat("offsetN", 0f),
                sp.getFloat("offsetE", 0f)
        };
    }

    public void setOffset(double north, double east) {
        sp.edit().putFloat("offsetN", (float) north)
                .putFloat("offsetE", (float) east).apply();
    }

    public void clearMyLocation() {
        sp.edit().remove("myLocation").apply();
    }

    // ------------------------------------------------------------ 设置

    // ------------------------------------------------------------ OPPO

    public String oppoCookies() {
        return sp.getString("oppo_cookies", "");
    }

    public String oppoTokeKey() {
        return sp.getString("oppo_tokenkey", "");
    }

    public void saveOppo(String cookieHeader, String tokenKey) {
        sp.edit()
                .putString("oppo_cookies", cookieHeader == null ? "" : cookieHeader)
                .putString("oppo_tokenkey", tokenKey == null ? "" : tokenKey)
                .apply();
    }

    public boolean hasOppo() {
        String c = oppoCookies();
        return c != null && c.length() > 0;
    }

    public void clearOppo() {
        sp.edit().remove("oppo_cookies").remove("oppo_tokenkey").apply();
    }

    /** 演示模式：没登录时用内置测试数据，方便验证界面。 */
    public boolean demoMode() {
        return sp.getBoolean("demo", false);
    }

    public void setDemoMode(boolean on) {
        sp.edit().putBoolean("demo", on).apply();
    }

    public int refreshSeconds() {
        return sp.getInt("refreshSec", 30);
    }

    public void setRefreshSeconds(int s) {
        sp.edit().putInt("refreshSec", s).apply();
    }
}
