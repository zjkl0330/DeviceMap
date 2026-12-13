package com.zjkl.devicemap;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 判断"这台手机的 GPS 给的是哪种坐标系"。
 *
 * 现实情况（实测得出）：
 *   - 部分机型 LocationManager 返回 WGS-84（需要转 GCJ-02）
 *   - 部分机型系统层已做合规转换，返回的就是 GCJ-02（不能转）
 *   - 无法靠品牌/型号可靠判断，因为同品牌不同 ROM 都不同
 *
 * 策略：
 *   1. 记录一个校准结果，成功后长期沿用
 *   2. 用户可用"位置校准"手动修正，偏移量被记住
 *   3. 首次使用按"WGS-84 需转换"处理（国内多数机型如此）
 */
public class CoordPref {

    private static final String KEY = "gps_coord";
    // 1 = WGS-84（需要转换）  0 = 已是 GCJ-02（不用转）
    private static final int UNKNOWN = -1;

    private final SharedPreferences sp;

    public CoordPref(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("devicemap", Context.MODE_PRIVATE);
    }

    /** 当前判定：true 表示要转换。 */
    public boolean needsConvert() {
        int v = sp.getInt(KEY, UNKNOWN);
        if (v == UNKNOWN) {
            return defaultForDevice();
        }
        return v == 1;
    }

    public void setNeedsConvert(boolean yes) {
        sp.edit().putInt(KEY, yes ? 1 : 0).apply();
    }

    public boolean isCalibrated() {
        return sp.getInt(KEY, UNKNOWN) != UNKNOWN;
    }

    /**
     * 首次的默认判断。
     *
     * 国产 ROM（华为/小米/OPPO/vivo/荣耀）多数在系统层就做了 GCJ 转换，
     * 但华为部分机型给的是原始 WGS-84。这里给一个保守默认：需要转换，
     * 让用户用校准功能一次性修正。
     */
    private boolean defaultForDevice() {
        String brand = Build.BRAND == null ? "" : Build.BRAND.toLowerCase();
        String manu = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase();
        // 这些品牌实测系统层已转换
        for (String b : new String[]{"xiaomi", "redmi", "oppo", "vivo", "realme", "oneplus"}) {
            if (brand.contains(b) || manu.contains(b)) return false;
        }
        // 华为/荣耀及其他：保守起见需要转换，用户可校准
        return true;
    }
}
