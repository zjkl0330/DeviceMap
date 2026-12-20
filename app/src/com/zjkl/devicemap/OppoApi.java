package com.zjkl.devicemap;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Random;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * OPPO / HeyTap 查找设备（纯 Java，不依赖外部运行时）。
 *
 * 加密（从官方前端 JS 逆向得到，公钥是客户端公开信息）：
 *   base64(RSA(key)).base64(RSA(iv)).base64(AES-CBC(json))
 * 响应用同一对 key/iv 解密。
 */
public class OppoApi {

    private static final String HOST = "https://find.heytap.com";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 12; K1) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36 EdgA/158.0.0.0";

    /** 前端硬编码的 RSA 公钥（DER, base64）。 */
    private static final String PUBKEY_B64 =
            "MFwwDQYJKoZIhvcNAQEBBQADSwAwSAJBAKMjoNhKnpqt47eBRdaccgOlCYqkBIvqBzLk"
                    + "RTakY8/3Bz79EYcmpd3LJ61KoougpkYEGTNZ/pfEisXNKoG+uC8CAwEAAQ==";

    private static final String EP_DEVICES = "/console/web/v4/getUserDevices";
    private static final String EP_EXIST = "/console/web/v2/existUserDevices";
    private static final String EP_USERINFO = "/console/web/v1/getUserBaseInfo";

    private final Store store;

    public OppoApi(Store s) {
        this.store = s;
    }

    public static class ApiException extends Exception {
        public final boolean auth;

        public ApiException(String m, boolean auth) {
            super(m);
            this.auth = auth;
        }
    }

    // ------------------------------------------------------------ 加密

    private static String randKeyB64() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Random r = new Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        return Base64.encodeToString(sb.toString().getBytes(), Base64.NO_WRAP);
    }

    private static PublicKey pubKey() throws Exception {
        byte[] der = Base64.decode(PUBKEY_B64, Base64.DEFAULT);
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    }

    private static String rsaEncrypt(PublicKey pk, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        c.init(Cipher.ENCRYPT_MODE, pk);
        return Base64.encodeToString(c.doFinal(data), Base64.NO_WRAP);
    }

    /** 返回 [密文, keyB64, ivB64]。 */
    private String[] encrypt(String json) throws Exception {
        PublicKey pk = pubKey();
        String keyB64 = randKeyB64();
        String ivB64 = randKeyB64();
        byte[] key = Base64.decode(keyB64, Base64.DEFAULT);
        byte[] iv = Base64.decode(ivB64, Base64.DEFAULT);

        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new IvParameterSpec(iv));
        String aesB64 = Base64.encodeToString(c.doFinal(json.getBytes("UTF-8")),
                Base64.NO_WRAP);

        String body = rsaEncrypt(pk, keyB64.getBytes("UTF-8")) + "."
                + rsaEncrypt(pk, ivB64.getBytes("UTF-8")) + "."
                + aesB64;
        return new String[]{body, keyB64, ivB64};
    }

    private String decrypt(String cipherB64, String keyB64, String ivB64) throws Exception {
        byte[] key = Base64.decode(keyB64, Base64.DEFAULT);
        byte[] iv = Base64.decode(ivB64, Base64.DEFAULT);
        byte[] ct = Base64.decode(cipherB64.replaceAll("\\s+", ""), Base64.DEFAULT);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return new String(c.doFinal(ct), "UTF-8");
    }

    // ------------------------------------------------------------ HTTP

    private JSONObject call(String path, String jsonPayload) throws ApiException {
        if (store.oppoCookies() == null || store.oppoCookies().length() == 0) {
            throw new ApiException("没有 OPPO 登录态", true);
        }
        HttpURLConnection conn = null;
        try {
            String[] enc = encrypt(jsonPayload);
            URL u = new URL(HOST + path);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Cookie", store.oppoCookies());
            String tk = store.oppoTokeKey();
            if (tk != null && tk.length() > 0) conn.setRequestProperty("TOKENKEY", tk);
            conn.setRequestProperty("Origin", "https://cloud.heytap.com");
            conn.setRequestProperty("Referer", "https://cloud.heytap.com/pagemodule.html");

            byte[] body = enc[0].getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();

            InputStream in;
            try {
                in = conn.getInputStream();
            } catch (Exception e) {
                in = conn.getErrorStream();
            }
            if (in == null) throw new ApiException("HTTP 无响应", false);

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();

            String text = new String(bos.toByteArray(), "UTF-8").trim();
            if (!text.startsWith("{")) {
                text = decrypt(text, enc[1], enc[2]).trim();
            }

            JSONObject j = new JSONObject(text);
            int code = j.optInt("code", -1);
            if (code == 401 || code == 403 || code == 1001 || code == 1002) {
                throw new ApiException("OPPO 登录态失效（" + code + "）", true);
            }
            if (code != 0 && code != 200) {
                throw new ApiException("OPPO 接口错误 " + code
                        + "：" + j.optString("errmsg"), false);
            }
            return j;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("OPPO 请求失败：" + e.getMessage(), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ 业务

    public JSONObject userinfo() throws ApiException {
        return call(EP_USERINFO, "{}");
    }

    public JSONArray devices() throws ApiException {
        JSONObject j = call(EP_DEVICES, "{}");
        JSONArray data = j.optJSONArray("data");
        return data == null ? new JSONArray() : data;
    }

    /** 逐个尝试候选字段名取第一个有效整数，取不到返回 -1。 */
    private static int firstInt(JSONObject o, String... keys) {
        if (o == null) return -1;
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
        if (o == null) return false;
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

    /** 规整成统一结构。 */
    public JSONArray normalized() throws ApiException {
        JSONArray raw = devices();
        JSONArray out = new JSONArray();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject d = raw.optJSONObject(i);
            if (d == null) continue;
            try {
                String coord = d.optString("coordinate").replace(" ", "");
                double lat = Double.NaN, lon = Double.NaN;
                if (coord.contains(",")) {
                    String[] p = coord.split(",");
                    if (p.length >= 2) {
                        try {
                            lat = Double.parseDouble(p[0]);
                            lon = Double.parseDouble(p[1]);
                        } catch (Exception ignored) {
                        }
                    }
                }
                // OPPO 与 vivo 同样走百度底图，坐标是 BD-09，统一转 GCJ-02
                if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                    double[] g = CoordConv.bd09ToGcj(lat, lon);
                    lat = g[0];
                    lon = g[1];
                }
                JSONObject x = new JSONObject();
                x.put("platform", "oppo");
                x.put("id", d.optString("deviceId"));
                x.put("name", d.optString("deviceName", "OPPO 设备"));
                x.put("model", d.optString("deviceName"));
                x.put("online", d.optInt("onlineStatus") == 1 ? 1 : 0);
                x.put("lat", lat);
                x.put("lon", lon);
                x.put("address", d.optString("poi"));
                x.put("poi_time", d.optString("poiTime"));
                x.put("sim1", d.optString("phoneNumber1"));
                x.put("sim2", d.optString("phoneNumber2"));

                // 电量。之前完全没解析，前端只能显示"—"。
                // OPPO 云服务的 key 没有公开文档，把常见写法都兜一遍。
                JSONObject bat = d.optJSONObject("batteryInfo");
                if (bat == null) bat = d.optJSONObject("battery");
                JSONObject src = bat != null ? bat : d;
                int lvl = firstInt(src, "batteryCapacity", "batteryLevel",
                        "batteryPercent", "capacity", "power", "electricity",
                        "electricQuantity", "battery");
                if (lvl >= 0) {
                    x.put("batteryLevel", lvl + "%");
                    x.put("batteryRaw", lvl);
                }
                x.put("lowBattery", truthy(src, "isLowBattery", "lowBattery"));
                x.put("powerSaving", truthy(src, "isPowerSavingMode",
                        "powerSaving", "powerSaveMode"));
                x.put("charging", truthy(src, "isCharging", "charging"));
                x.put("radius", JSONObject.NULL);
                x.put("located_at", 0);
                out.put(x);
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
