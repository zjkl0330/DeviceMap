package com.zjkl.devicemap;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * App 内置的本地 HTTP 服务。
 *
 * 页面和接口都由 App 自己提供，不依赖外部 Python / proot，
 * 换个手机装上就能用。只监听 127.0.0.1，不对局域网开放。
 */
public class LocalServer {

    public static final int PORT = 8787;

    private final Context ctx;
    private final Store store;
    private final VivoApi api;
    private final OppoApi oppoApi;
    private final AssetManager assets;

    private ServerSocket server;
    private volatile boolean running = false;
    private Thread thread;

    // 简单的快照缓存，避免连续请求打接口
    private JSONObject cache;
    private long cacheAt = 0;
    private static final long CACHE_MS = 8000;

    public LocalServer(Context c) {
        this.ctx = c.getApplicationContext();
        this.store = new Store(c);
        this.api = new VivoApi(store);
        this.oppoApi = new OppoApi(store);
        this.assets = c.getAssets();
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    server = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
                    while (running) {
                        Socket s = server.accept();
                        new Thread(new Handler(s)).start();
                    }
                } catch (Exception ignored) {
                }
            }
        }, "localserver");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ 请求处理

    private class Handler implements Runnable {
        private final Socket sock;

        Handler(Socket s) {
            this.sock = s;
        }

        @Override
        public void run() {
            try {
                InputStream in = sock.getInputStream();
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                int b, last4 = 0;
                while ((b = in.read()) != -1) {
                    head.write(b);
                    last4 = (last4 << 8) | (b & 0xff);
                    if (last4 == 0x0d0a0d0a) break;
                    if (head.size() > 65536) break;
                }
                String headers = new String(head.toByteArray(), "UTF-8");
                if (headers.length() == 0) {
                    sock.close();
                    return;
                }
                String[] lines = headers.split("\r\n");
                String[] first = lines[0].split(" ");
                if (first.length < 2) {
                    sock.close();
                    return;
                }
                String method = first[0];
                String path = first[1];

                int contentLength = 0;
                for (String l : lines) {
                    String low = l.toLowerCase(Locale.US);
                    if (low.startsWith("content-length:")) {
                        try {
                            contentLength = Integer.parseInt(l.substring(15).trim());
                        } catch (Exception ignored) {
                        }
                    }
                }
                byte[] bodyBytes = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int r = in.read(bodyBytes, read, contentLength - read);
                    if (r <= 0) break;
                    read += r;
                }
                String body = new String(bodyBytes, 0, read, "UTF-8");

                dispatch(method, path, body);
            } catch (Exception ignored) {
            } finally {
                try {
                    sock.close();
                } catch (Exception ignored) {
                }
            }
        }

        private void dispatch(String method, String path, String body) {
            String p = path;
            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) {
                p = path.substring(0, q);
                query = path.substring(q + 1);
            }
            try {
                if (p.equals("/") || p.equals("/index.html")) {
                    serveIndex();
                } else if (p.equals("/app.js")) {
                    serveAsset("web/app.js", "application/javascript; charset=utf-8");
                } else if (p.equals("/app.css")) {
                    serveAsset("web/app.css", "text/css; charset=utf-8");
                } else if (p.equals("/leaflet.js")) {
                    serveAsset("web/leaflet.js", "application/javascript; charset=utf-8");
                } else if (p.equals("/leaflet.css")) {
                    serveAsset("web/leaflet.css", "text/css; charset=utf-8");
                } else if (p.equals("/manifest.webmanifest")) {
                    serveAsset("web/manifest.webmanifest", "application/manifest+json; charset=utf-8");
                } else if (p.equals("/sw.js")) {
                    serveAsset("web/sw.js", "application/javascript; charset=utf-8");
                } else if (p.equals("/icon-192.png")) {
                    serveAsset("web/icons/icon-192.png", "image/png");
                } else if (p.equals("/icon-512.png")) {
                    serveAsset("web/icons/icon-512.png", "image/png");
                } else if (p.startsWith("/api/")) {
                    handleApi(p, method, body, query);
                } else {
                    send(404, "text/plain; charset=utf-8", "not found".getBytes("UTF-8"));
                }
            } catch (Exception e) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("ok", false);
                    o.put("error", "内部错误：" + e.getMessage());
                    send(200, "application/json; charset=utf-8",
                            o.toString().getBytes("UTF-8"));
                } catch (Exception ignored) {
                }
            }
        }

        /** index.html 里的 js/css 引用带上版本戳，装新版必然重新拉取。 */
        private void serveIndex() throws IOException {
            String ver = String.valueOf(android.os.Build.VERSION.SDK_INT);
            try {
                ver = ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0).versionName;
            } catch (Exception ignored) {
            }
            String html;
            try {
                java.io.InputStream is = assets.open("index.html");
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
                html = new String(bos.toByteArray(), "UTF-8");
            } catch (Exception e) {
                send(404, "text/plain; charset=utf-8", "missing index".getBytes("UTF-8"));
                return;
            }
            // 给 /app.js /app.css /leaflet.js /leaflet.css 加 ?v=版本
            for (String f : new String[]{"/app.js", "/app.css", "/leaflet.js", "/leaflet.css"}) {
                html = html.replace("\"" + f + "\"", "\"" + f + "?v=" + ver + "\"");
            }
            send(200, "text/html; charset=utf-8", html.getBytes("UTF-8"));
        }

        private void serveAsset(String name, String type) throws IOException {
            try {
                InputStream is = assets.open(name);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
                send(200, type, bos.toByteArray());
            } catch (Exception e) {
                send(404, "text/plain; charset=utf-8", ("missing " + name).getBytes("UTF-8"));
            }
        }

        private void handleApi(String p, String method, String body, String query)
                throws Exception {
            if (p.equals("/api/ping")) {
                json(ok().put("version", "2.0.0"));
                return;
            }
            if (p.equals("/api/debug/raw")) {
                // 调试：把 vivo devicestatus 的原始返回打出来，核对真实字段名
                try {
                    JSONObject acc = store.currentAccount();
                    VivoApi api = new VivoApi(store);
                    JSONArray devs = api.devices();
                    if (devs.length() == 0) {
                        json(new JSONObject().put("ok", false).put("error", "没有设备"));
                        return;
                    }
                    JSONObject raw = api.rawStatus(devs.optJSONObject(0));
                    json(new JSONObject().put("ok", true).put("raw", raw));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false)
                            .put("error", String.valueOf(e.getMessage())));
                }
                return;
            }
            if (p.equals("/api/debug/oppo")) {
                // 调试：OPPO 设备列表原始返回，核对电量字段名
                try {
                    JSONArray raw = oppoApi.devices();
                    json(new JSONObject().put("ok", true).put("raw", raw));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false)
                            .put("error", String.valueOf(e.getMessage())));
                }
                return;
            }
            if (p.equals("/api/state")) {
                boolean force = query.contains("force=1");
                json(ok().put("data", snapshot(force)));
                return;
            }
            if (p.equals("/api/accounts")) {
                JSONArray arr = store.accounts();
                JSONArray out = new JSONArray();
                String cur = store.currentId();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.optJSONObject(i);
                    if (a == null) continue;
                    JSONObject x = new JSONObject();
                    x.put("id", a.optString("id"));
                    x.put("name", a.optString("name"));
                    long ts = a.optLong("ts", 0);
                    x.put("age_h", Math.max(0, (System.currentTimeMillis() - ts) / 3600000.0));
                    x.put("has_auth", a.optJSONArray("cookies") != null);
                    x.put("current", a.optString("id").equals(cur));
                    out.put(x);
                }
                json(ok().put("accounts", out).put("current", cur));
                return;
            }
            if (p.equals("/api/account")) {
                JSONObject r = ok();
                try {
                    JSONObject prof = api.account();
                    JSONArray devs = api.devices();
                    r.put("ok", true);
                    r.put("profile", prof);
                    r.put("device_count", devs.length());
                } catch (Exception e) {
                    r.put("ok", false);
                    r.put("error", e.getMessage());
                }
                json(r);
                return;
            }
            if (p.equals("/api/account/switch")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                String id = req.optString("id");
                if (store.findAccount(id) == null) {
                    json(new JSONObject().put("ok", false).put("error", "账号不存在"));
                    return;
                }
                store.setCurrent(id);
                cache = null;
                json(ok().put("current", id));
                return;
            }
            if (p.equals("/api/account/delete")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                store.deleteAccount(req.optString("id"));
                cache = null;
                json(ok());
                return;
            }
            if (p.equals("/api/account/rename")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                String id = req.optString("id");
                JSONObject acc = store.findAccount(id);
                if (acc == null) {
                    json(new JSONObject().put("ok", false).put("error", "账号不存在"));
                    return;
                }
                acc.put("name", req.optString("name", acc.optString("name")));
                JSONArray arr = store.accounts();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && id.equals(o.optString("id"))) arr.put(i, acc);
                }
                store.saveAccounts(arr);
                json(ok());
                return;
            }
            if (p.equals("/api/account/import")) {
                // 页面传回 cookies 数组
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                JSONArray cookies = req.optJSONArray("cookies");
                if (cookies == null || cookies.length() == 0) {
                    json(new JSONObject().put("ok", false).put("error", "没有 Cookie"));
                    return;
                }
                try {
                    JSONObject acc = store.upsertAccount(cookies, req.optString("name"));
                    cache = null;
                    json(ok().put("account", acc));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false).put("error", e.getMessage()));
                }
                return;
            }
            if (p.equals("/api/account/export")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                JSONArray ids = req.optJSONArray("ids");
                JSONArray all = store.accounts();
                JSONArray out = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject a = all.optJSONObject(i);
                    if (a == null) continue;
                    if (ids != null && ids.length() > 0) {
                        boolean want = false;
                        for (int k = 0; k < ids.length(); k++) {
                            if (ids.optString(k).equals(a.optString("id"))) { want = true; break; }
                        }
                        if (!want) continue;
                    }
                    out.put(a);
                }
                JSONObject env = new JSONObject();
                env.put("format", "devicemap-accounts");
                env.put("v", 1);
                env.put("accounts", out);
                String enc = android.util.Base64.encodeToString(
                        env.toString().getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                json(ok().put("blob", enc).put("count", out.length()));
                return;
            }
            if (p.equals("/api/account/import-blob")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                String blob = req.optString("blob").trim();
                if (blob.length() == 0) {
                    json(new JSONObject().put("ok", false).put("error", "内容为空"));
                    return;
                }
                try {
                    String jsonStr = new String(android.util.Base64.decode(blob,
                            android.util.Base64.DEFAULT), "UTF-8");
                    JSONObject env = new JSONObject(jsonStr);
                    JSONArray add = env.optJSONArray("accounts");
                    if (add == null) {
                        json(new JSONObject().put("ok", false).put("error", "格式不对"));
                        return;
                    }
                    JSONArray cur = store.accounts();
                    int n = 0;
                    for (int i = 0; i < add.length(); i++) {
                        JSONObject a = add.optJSONObject(i);
                        if (a == null) continue;
                        JSONArray cs = a.optJSONArray("cookies");
                        if (cs == null) continue;
                        store.upsertAccount(cs, a.optString("name"));
                        n++;
                    }
                    cache = null;
                    json(ok().put("count", n));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false).put("error", "解析失败"));
                }
                return;
            }
            if (p.equals("/api/oppo/login")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                String cookies = req.optString("cookies");
                String tokenkey = req.optString("tokenkey");
                if (cookies == null || cookies.length() == 0) {
                    json(new JSONObject().put("ok", false).put("error", "没有 Cookie"));
                    return;
                }
                store.saveOppo(cookies, tokenkey);
                cache = null;
                try {
                    JSONObject info = oppoApi.userinfo();
                    json(ok().put("user", info));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false).put("error", e.getMessage()));
                }
                return;
            }
            if (p.equals("/api/oppo/grab")) {
                json(new JSONObject().put("ok", false)
                        .put("error", "请在 App 内登录 OPPO 账号"));
                return;
            }
            if (p.equals("/api/oppo/clear")) {
                store.clearOppo();
                cache = null;
                json(ok());
                return;
            }
            if (p.equals("/api/history")) {
                try {
                    JSONArray devs = api.devices();
                    if (devs.length() == 0) {
                        json(new JSONObject().put("ok", false).put("error", "没有设备"));
                        return;
                    }
                    JSONArray pts = api.history(devs.optJSONObject(0), 20);
                    json(ok().put("points", pts));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false).put("error", e.getMessage()));
                }
                return;
            }
            if (p.equals("/api/ring")) {
                try {
                    JSONArray devs = api.devices();
                    if (devs.length() == 0) {
                        json(new JSONObject().put("ok", false).put("error", "没有设备"));
                        return;
                    }
                    api.sendCommand(devs.optJSONObject(0), "ring");
                    json(ok().put("msg", "已发送响铃"));
                } catch (Exception e) {
                    json(new JSONObject().put("ok", false).put("error", e.getMessage()));
                }
                return;
            }
            if (p.equals("/api/here")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                double[] c = Geo.parse(req.optString("text"));
                if (c == null) {
                    json(new JSONObject().put("ok", false).put("error", "没解析出经纬度"));
                    return;
                }
                store.saveMyLocation(c[0], c[1], 20, "manual");
                cache = null;
                json(ok());
                return;
            }
            if (p.equals("/api/offset")) {
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                store.setOffset(req.optDouble("north", 0), req.optDouble("east", 0));
                cache = null;
                json(ok().put("north", req.optDouble("north", 0))
                        .put("east", req.optDouble("east", 0)));
                return;
            }
            if (p.equals("/api/clear-here")) {
                store.clearMyLocation();
                cache = null;
                json(ok());
                return;
            }
            if (p.equals("/api/locate-save")) {
                // 原生定位把结果交给这里落库
                JSONObject req = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
                double lat = req.optDouble("lat", Double.NaN);
                double lon = req.optDouble("lon", Double.NaN);
                if (Double.isNaN(lat) || Double.isNaN(lon)) {
                    json(new JSONObject().put("ok", false).put("error", "坐标无效"));
                    return;
                }
                store.saveMyLocation(lat, lon, req.optDouble("accuracy", 50),
                        req.optString("source", "gps"));
                cache = null;
                json(ok());
                return;
            }
            if (p.equals("/api/diagnose")) {
                JSONObject src = new JSONObject();
                JSONObject my = store.myLocation();
                src.put("manual", new JSONObject()
                        .put("ok", my != null)
                        .put("detail", my == null ? "未设定" : "已设定"));
                src.put("gps", new JSONObject()
                        .put("ok", NativeLocation.hasPermission(ctx) && NativeLocation.isLocationEnabled(ctx))
                        .put("detail", NativeLocation.hasPermission(ctx)
                                ? (NativeLocation.isLocationEnabled(ctx) ? "可用" : "定位开关关闭")
                                : "没有定位权限"));
                double ageH = -1;
                JSONObject acc = store.currentAccount();
                if (acc != null) {
                    ageH = Math.max(0, (System.currentTimeMillis() - acc.optLong("ts", 0)) / 3600000.0);
                }
                json(ok().put("sources", src).put("cookie_age_h", ageH)
                        .put("device", "android-native"));
                return;
            }
            json(new JSONObject().put("ok", false).put("error", "unknown api"));
        }

        private void json(JSONObject o) throws IOException {
            send(200, "application/json; charset=utf-8", o.toString().getBytes("UTF-8"));
        }

        private JSONObject ok() {
            try {
                return new JSONObject().put("ok", true);
            } catch (Exception e) {
                return new JSONObject();
            }
        }

        private void send(int code, String type, byte[] body) throws IOException {
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(code).append(" OK\r\n");
            h.append("Content-Type: ").append(type).append("\r\n");
            h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("Cache-Control: no-store, no-cache, must-revalidate\r\n");
            h.append("Pragma: no-cache\r\n");
            h.append("Expires: 0\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes("UTF-8"));
            os.write(body);
            os.flush();
        }

        /** 组装一次快照：我的位置 + 全部设备。 */
        private JSONObject snapshot(boolean force) throws Exception {
            if (!force && cache != null && System.currentTimeMillis() - cacheAt < CACHE_MS) {
                return cache;
            }

            JSONArray devs;
            String vivoErr = null;
            try {
                devs = api.devices();
            } catch (Exception e) {
                devs = new JSONArray();
                vivoErr = e.getMessage();
            }
            JSONObject me = store.myLocation();

            JSONArray outDevs = new JSONArray();
            for (int i = 0; i < devs.length(); i++) {
                JSONObject d = devs.optJSONObject(i);
                if (d == null) continue;
                JSONObject st = api.status(d);
                if (me != null) {
                    double mla = me.optDouble("lat", Double.NaN);
                    double mlo = me.optDouble("lon", Double.NaN);
                    double dla = st.optDouble("lat", Double.NaN);
                    double dlo = st.optDouble("lon", Double.NaN);
                    if (!Double.isNaN(mla) && !Double.isNaN(dla)) {
                        double dist = Geo.distance(mla, mlo, dla, dlo);
                        double brg = Geo.bearing(mla, mlo, dla, dlo);
                        st.put("distance", dist);
                        st.put("bearing", brg);
                        st.put("direction", Geo.compass(brg));
                    }
                }
                outDevs.put(st);
            }

            // 合并 OPPO 设备
            String oppoErr = null;
            if (store.hasOppo()) {
                try {
                    JSONArray od = oppoApi.normalized();
                    for (int i = 0; i < od.length(); i++) {
                        JSONObject d = od.optJSONObject(i);
                        if (d == null) continue;
                        if (me != null) {
                            double mla = me.optDouble("lat", Double.NaN);
                            double mlo = me.optDouble("lon", Double.NaN);
                            double dla = d.optDouble("lat", Double.NaN);
                            double dlo = d.optDouble("lon", Double.NaN);
                            if (!Double.isNaN(mla) && !Double.isNaN(dla)) {
                                double dist = Geo.distance(mla, mlo, dla, dlo);
                                double brg = Geo.bearing(mla, mlo, dla, dlo);
                                d.put("distance", dist);
                                d.put("bearing", brg);
                                d.put("direction", Geo.compass(brg));
                            }
                        }
                        outDevs.put(d);
                    }
                } catch (Exception e) {
                    oppoErr = e.getMessage();
                }
            }

            JSONObject data = new JSONObject();
            if (me != null) {
                // 应用手动微调（米 → 度）
                double[] off = store.offsetE();
                double mLat = me.optDouble("lat", 0) + off[0] / 111320.0;
                double mLon = me.optDouble("lon", 0)
                        + off[1] / (111320.0 * Math.cos(Math.toRadians(me.optDouble("lat", 0))));
                JSONObject m = new JSONObject();
                m.put("lat", mLat);
                m.put("lon", mLon);
                m.put("accuracy", me.optDouble("accuracy", 50));
                m.put("source", me.optString("source", "manual"));
                m.put("detail", "manual".equals(me.optString("source"))
                        ? "手动设定" : "系统定位");
                m.put("precision", "fine");
                m.put("ts", me.optLong("ts", 0) / 1000.0);
                m.put("is_stale_manual",
                        "manual".equals(me.optString("source")));
                data.put("me", m);
            } else {
                data.put("me", JSONObject.NULL);
            }
            data.put("devices", outDevs);
            data.put("fetched_at", System.currentTimeMillis());
            data.put("platform", "android-native");
            data.put("has_oppo", store.hasOppo());
            if (vivoErr != null) data.put("vivo_error", vivoErr);
            if (oppoErr != null) data.put("oppo_error", oppoErr);

            cache = data;
            cacheAt = System.currentTimeMillis();
            return data;
        }
    }
}
