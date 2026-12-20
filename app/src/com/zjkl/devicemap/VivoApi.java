package com.zjkl.devicemap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.zip.GZIPInputStream;

/**
 * vivo 查找设备接口（纯 Java，不依赖任何外部运行时）。
 *
 * POST https://webcloud.vivo.com.cn/findphone/v3/devices
 * POST https://webcloud.vivo.com.cn/findphone/devicestatus
 * GET  https://webcloud.vivo.com.cn/queryaccount
 */
public class VivoApi {

    private static final String HOST = "webcloud.vivo.com.cn";
    private static final String ORIGIN = "https://find.vivo.com.cn";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 12; K1) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36 EdgA/158.0.0.0";

    private final Store store;

    public VivoApi(Store s) {
        this.store = s;
    }

    public static class ApiException extends Exception {
        public final boolean auth;

        public ApiException(String m, boolean auth) {
            super(m);
            this.auth = auth;
        }
    }

    // ------------------------------------------------------------ HTTP

    private String request(String path, String form, String method) throws ApiException {
        String cookie = store.cookieHeader(HOST);
        if (cookie == null || cookie.length() == 0) {
            throw new ApiException("没有登录态，请先登录 vivo 账号", true);
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL("https://" + HOST + path);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            conn.setRequestProperty("Cookie", cookie);
            String csrf = store.csrf();
            if (csrf != null && csrf.length() > 0) {
                conn.setRequestProperty("x-yun-csrftoken", csrf);
            }
            conn.setRequestProperty("Origin", ORIGIN);
            conn.setRequestProperty("Referer", ORIGIN + "/");
            conn.setInstanceFollowRedirects(true);

            if (form != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded");
                byte[] body = form.getBytes("UTF-8");
                conn.setFixedLengthStreamingMode(body.length);
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }

            int code = conn.getResponseCode();
            InputStream in;
            try {
                in = conn.getInputStream();
            } catch (Exception e) {
                in = conn.getErrorStream();
            }
            if (in == null) throw new ApiException("HTTP " + code, false);

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            String enc = conn.getContentEncoding();
            InputStream src = "gzip".equalsIgnoreCase(enc) ? new GZIPInputStream(in) : in;
            byte[] buf = new byte[8192];
            int n;
            while ((n = src.read(buf)) > 0) bos.write(buf, 0, n);
            src.close();

            String text = new String(bos.toByteArray(), "UTF-8").trim();
            if (!text.startsWith("{")) {
                throw new ApiException("登录态失效，请重新登录", true);
            }

            JSONObject j = new JSONObject(text);
            String c = j.optString("code", "");
            if ("21005".equals(c) || "21006".equals(c) || "21007".equals(c)
                    || "21008".equals(c)) {
                throw new ApiException("登录态失效（" + c + "）", true);
            }
            if (!"0".equals(c)) {
                throw new ApiException("接口错误 " + c + "：" + j.optString("msg"), false);
            }
            JSONObject data = j.optJSONObject("data");
            return data == null ? "{}" : data.toString();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("网络错误：" + e.getMessage(), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------ 业务

    public JSONObject account() throws ApiException {
        try {
            return new JSONObject(request("/queryaccount", null, "GET"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("解析账号失败", false);
        }
    }

    public JSONArray devices() throws ApiException {
        try {
            JSONObject d = new JSONObject(request("/findphone/v3/devices", "round=0", "POST"));
            JSONArray out = new JSONArray();
            JSONArray list = d.optJSONArray("myDevices");
            if (list == null) return out;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                JSONObject x = new JSONObject();
                x.put("id", o.opt("id"));
                x.put("model", o.optString("model"));
                x.put("alias", o.optString("alias", o.optString("model")));
                x.put("imei", o.optString("imei"));
                x.put("emmcId", o.optString("emmcId"));
                x.put("version", o.opt("version"));
                x.put("online", o.opt("online"));
                out.put(x);
            }
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("解析设备列表失败", false);
        }
    }

    /** 设备历史轨迹点。 */
    public JSONArray history(JSONObject dev, int pageSize) throws ApiException {
        String form = "version=" + enc(String.valueOf(dev.opt("version")))
                + "&model=" + enc(dev.optString("model"))
                + "&imei=" + enc(dev.optString("imei"))
                + "&emmcId=" + enc(dev.optString("emmcId"))
                + "&round=0&pageNo=1&pageSize=" + pageSize;
        try {
            JSONObject d = new JSONObject(request("/findphone/locationHistory", form, "POST"));
            JSONArray list = d.optJSONArray("locationList");
            JSONArray out = new JSONArray();
            if (list == null) return out;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                double lat = optDouble(o, "latitude");
                double lon = optDouble(o, "longitude");
                if (Double.isNaN(lat) || Double.isNaN(lon)) continue;
                JSONObject x = new JSONObject();
                x.put("lat", lat);
                x.put("lon", lon);
                x.put("address", o.optString("locationDesc"));
                x.put("radius", optDouble(o, "radius"));
                x.put("time", o.optLong("time", 0));
                out.put(x);
            }
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("解析轨迹失败", false);
        }
    }

    /** 设备支持哪些指令，以及各自最后执行时间。 */
    public JSONObject commands(JSONObject dev) throws ApiException {
        String form = "version=" + enc(String.valueOf(dev.opt("version")))
                + "&model=" + enc(dev.optString("model"))
                + "&imei=" + enc(dev.optString("imei"))
                + "&emmcId=" + enc(dev.optString("emmcId"))
                + "&round=0";
        try {
            return new JSONObject(request("/findphone/commands", form, "POST"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("解析指令失败", false);
        }
    }

    /** 发一条设备指令（ring=响铃）。 */
    public JSONObject sendCommand(JSONObject dev, String command) throws ApiException {
        String form = "version=" + enc(String.valueOf(dev.opt("version")))
                + "&model=" + enc(dev.optString("model"))
                + "&imei=" + enc(dev.optString("imei"))
                + "&emmcId=" + enc(dev.optString("emmcId"))
                + "&command=" + enc(command)
                + "&round=0";
        try {
            return new JSONObject(request("/findphone/operation", form, "POST"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("指令发送失败", false);
        }
    }

    /**
     * 调试用：返回 devicestatus 的原始 JSON。
     * 云端字段名没有公开文档，各版本还不一致，只能把原始返回打出来核对。
     */
    public JSONObject rawStatus(JSONObject dev) throws ApiException {
        String form = "version=" + enc(String.valueOf(dev.opt("version")))
                + "&model=" + enc(dev.optString("model"))
                + "&imei=" + enc(dev.optString("imei"))
                + "&round=0&source=devicepage"
                + "&emmcId=" + enc(dev.optString("emmcId"));
        try {
            return new JSONObject(request("/findphone/devicestatus", form, "POST"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("读取原始状态失败", false);
        }
    }

    /** 单设备实时状态（含经纬度）。 */
    public JSONObject status(JSONObject dev) throws ApiException {
        String form = "version=" + enc(String.valueOf(dev.opt("version")))
                + "&model=" + enc(dev.optString("model"))
                + "&imei=" + enc(dev.optString("imei"))
                + "&round=0&source=devicepage"
                + "&emmcId=" + enc(dev.optString("emmcId"));
        try {
            JSONObject d = new JSONObject(request("/findphone/devicestatus", form, "POST"));
            JSONObject vo = d.optJSONObject("deviceVO");
            if (vo == null) vo = new JSONObject();
            JSONObject loc = vo.optJSONObject("location");
            if (loc == null) loc = new JSONObject();

            JSONObject out = new JSONObject();
            out.put("name", dev.optString("alias", dev.optString("model")));
            out.put("model", dev.optString("model"));
            out.put("online", vo.opt("online"));
            out.put("address", loc.optString("locationDesc"));

            // 信号 / SIM
            JSONObject sig = d.optJSONObject("signalInfo");
            if (sig != null) {
                out.put("carrier", sig.optString("simOperator"));
                out.put("netType", sig.optString("simNetWorkType"));
                out.put("signal", sig.optString("simSignalStrength"));
                out.put("sim1", cleanPhone(sig.optString("simNumber1")));
                out.put("sim2", cleanPhone(sig.optString("simNumber2")));
            }

            // 电量。字段名各家 ROM/版本不一致，逐个兜一遍，别只认一个 key。
            JSONObject bat = d.optJSONObject("batteryInfo");
            if (bat == null) bat = vo.optJSONObject("battery");
            if (bat != null) {
                int lvl = firstInt(bat, "batteryCapacity", "batteryLevel",
                        "capacity", "battery", "power", "percent", "level");
                if (lvl >= 0) {
                    out.put("batteryLevel", lvl + "%");
                    out.put("batteryRaw", lvl);
                }
                out.put("lowBattery", truthy(bat, "isLowBattery", "lowBattery"));
                out.put("powerSaving", truthy(bat, "isPowerSavingMode", "powerSaving"));
                out.put("charging", truthy(bat, "isCharging", "charging"));
                out.put("chargingType", bat.optString("chargingType"));
            }

            double lat = optDouble(loc, "latitude");
            double lon = optDouble(loc, "longitude");
            // vivo 走百度底图 → 坐标是 BD-09，转成 GCJ-02 才能对上高德
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                double[] g = CoordConv.bd09ToGcj(lat, lon);
                lat = g[0];
                lon = g[1];
            }
            out.put("lat", lat);
            out.put("lon", lon);
            out.put("radius", optDouble(loc, "radius"));
            out.put("located_at", loc.optLong("time", 0));
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("解析设备状态失败", false);
        }
    }

    /**
     * 逐个尝试候选字段名取第一个有效整数。
     * 云端字段名在不同 ROM / 接口版本下不一致（batteryCapacity / batteryLevel /
     * capacity ...），只认一个 key 就会读不到。取不到返回 -1。
     */
    private static int firstInt(JSONObject o, String... keys) {
        for (String k : keys) {
            if (!o.has(k)) continue;
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            if (v instanceof Number) return ((Number) v).intValue();
            String t = String.valueOf(v).trim().replace("%", "");
            try {
                return (int) Double.parseDouble(t);
            } catch (Exception ignored) {
            }
        }
        return -1;
    }

    /** 布尔字段可能是 1/"1"/true/"true"，统一判断。 */
    private static boolean truthy(JSONObject o, String... keys) {
        for (String k : keys) {
            if (!o.has(k)) continue;
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            if (v instanceof Boolean) return (Boolean) v;
            String t = String.valueOf(v).trim();
            if ("1".equals(t) || "true".equalsIgnoreCase(t)) return true;
        }
        return false;
    }

    /** +8615979633671 → 159****3671 */
    private static String cleanPhone(String p) {
        if (p == null) return "";
        String s = p.trim();
        if (s.startsWith("+86")) s = s.substring(3);
        else if (s.startsWith("86") && s.length() > 11) s = s.substring(2);
        if (s.length() == 11) return s.substring(0, 3) + "****" + s.substring(7);
        return s;
    }

    private static double optDouble(JSONObject o, String k) {
        if (o == null) return Double.NaN;
        String s = o.optString(k, "");
        if (s.length() == 0 || "null".equals(s)) return Double.NaN;
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return Double.NaN;
        }
    }
}
