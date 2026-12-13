package com.zjkl.devicemap;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生定位：直接问系统要坐标，不经过 WebView/Chromium 的 geolocation 层。
 *
 * 之前浏览器那边稳定报 "Cannot generate approximate location"，
 * 是因为请求卡在 Chromium 的定位适配层，压根没到系统。
 * 这里用 LocationManager 自己注册监听，系统会给什么就是什么。
 *
 * 策略：多个 provider 同时要，谁先给出够准的就用谁；
 * 都不准时取最后一次已知位置兜底。
 */
public class NativeLocation {

    public interface Callback {
        /** 成功：lat/lon 为 WGS-84 或 GCJ-02 取决于系统，accuracy 单位米。 */
        void onLocation(double lat, double lon, double accuracy, String provider);

        /** 失败：reason 给人看。 */
        void onFail(String reason);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private final List<LocationListener> listeners = new ArrayList<>();
    private boolean done = false;

    public NativeLocation(Context c) {
        this.ctx = c;
    }

    public static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isLocationEnabled(Context c) {
        try {
            LocationManager m = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (m == null) return false;
            if (Build.VERSION.SDK_INT >= 28) {
                return m.isLocationEnabled();
            }
            String gps = android.provider.Settings.Secure.getString(
                    c.getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_PROVIDERS_ALLOWED);
            return gps != null && (gps.contains("gps") || gps.contains("network"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 取一次位置，最多等 timeoutMs。 */
    @SuppressLint("MissingPermission")
    public void request(long timeoutMs, final Callback cb) {
        if (!hasPermission(ctx)) {
            cb.onFail("没有定位权限");
            return;
        }
        if (!isLocationEnabled(ctx)) {
            cb.onFail("系统定位开关是关的");
            return;
        }

        lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            cb.onFail("系统没有定位服务");
            return;
        }

        done = false;

        // 1) 先看有没有近期的缓存位置，有就直接用（最快，且往往就是系统刚算出来的）
        Location cached = bestLastKnown();
        if (cached != null && isFresh(cached, 120_000) && cached.getAccuracy() <= 100) {
            finish(cached, cb);
            return;
        }

        // 2) 注册监听实时更新
        List<String> providers = new ArrayList<>();
        try {
            for (String p : lm.getProviders(true)) providers.add(p);
        } catch (Exception ignored) {
        }
        if (providers.isEmpty()) {
            if (cached != null) { finish(cached, cb); return; }
            cb.onFail("系统没有可用的定位来源");
            return;
        }

        final LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                // 有精度就用，没精度也接受（总比没有强）
                if (loc.getAccuracy() > 0 && loc.getAccuracy() > 500) return;
                finish(loc, cb);
            }

            @Override
            public void onStatusChanged(String p, int s, Bundle b) {}

            @Override
            public void onProviderEnabled(String p) {}

            @Override
            public void onProviderDisabled(String p) {}
        };

        boolean registered = false;
        for (String p : providers) {
            try {
                lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper());
                listeners.add(listener);
                registered = true;
            } catch (Exception ignored) {
            }
        }

        if (!registered) {
            if (cached != null) { finish(cached, cb); return; }
            cb.onFail("注册定位监听失败");
            return;
        }

        // 3) 超时兜底
        final Location fallback = cached;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (done) return;
                if (fallback != null) {
                    finish(fallback, cb);
                } else {
                    cleanup();
                    if (!done) {
                        done = true;
                        cb.onFail("系统没有返回定位（室内或定位服务异常）");
                    }
                }
            }
        }, timeoutMs);
    }

    /** 多个 provider 的最后已知位置里选最合适的。 */
    @SuppressLint("MissingPermission")
    private Location bestLastKnown() {
        Location best = null;
        try {
            for (String p : lm.getProviders(true)) {
                Location l;
                try {
                    l = lm.getLastKnownLocation(p);
                } catch (Exception e) {
                    continue;
                }
                if (l == null) continue;
                if (best == null) { best = l; continue; }
                boolean lNewer = l.getTime() > best.getTime();
                boolean lBetter = l.getAccuracy() > 0
                        && (best.getAccuracy() <= 0 || l.getAccuracy() < best.getAccuracy());
                if (lNewer && (lBetter || isFresh(l, 60_000))) best = l;
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    private boolean isFresh(Location l, long ms) {
        return System.currentTimeMillis() - l.getTime() <= ms;
    }

    private void finish(Location loc, Callback cb) {
        if (done) return;
        done = true;
        cleanup();
        String prov = loc.getProvider() == null ? "" : loc.getProvider();
        cb.onLocation(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), prov);
    }

    private void cleanup() {
        if (lm != null) {
            for (LocationListener l : listeners) {
                try { lm.removeUpdates(l); } catch (Exception ignored) {}
            }
        }
        listeners.clear();
    }

    public void cancel() {
        done = true;
        cleanup();
    }

    /** 持续监听位置变化，每有更新回调一次。返回停止函数。 */
    @SuppressLint("MissingPermission")
    public Runnable watch(final long minMs, final Callback cb) {
        if (!hasPermission(ctx) || lm == null) {
            lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        }
        if (lm == null || !hasPermission(ctx)) {
            cb.onFail("没有定位权限");
            return new Runnable() {
                @Override
                public void run() {
                }
            };
        }

        final LocationListener l = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                String prov = loc.getProvider() == null ? "" : loc.getProvider();
                cb.onLocation(loc.getLatitude(), loc.getLongitude(),
                        loc.getAccuracy(), prov);
            }

            @Override
            public void onStatusChanged(String p, int s, Bundle b) {}

            @Override
            public void onProviderEnabled(String p) {}

            @Override
            public void onProviderDisabled(String p) {}
        };

        try {
            for (String pr : lm.getProviders(true)) {
                try {
                    lm.requestLocationUpdates(pr, minMs, 5f, l, Looper.getMainLooper());
                } catch (Exception ignored) {
                }
            }
            listeners.add(l);
        } catch (Exception e) {
            cb.onFail("注册监听失败");
        }

        return new Runnable() {
            @Override
            public void run() {
                try {
                    lm.removeUpdates(l);
                } catch (Exception ignored) {
                }
                listeners.remove(l);
            }
        };
    }
}
