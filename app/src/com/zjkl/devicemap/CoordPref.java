package com.zjkl.devicemap;

import android.content.Context;
import android.content.SharedPreferences;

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

    /** 判定逻辑版本：升级后清掉旧版本的自动判定，让新默认值生效。 */
    private static final String KEY_VER = "gps_coord_ver";
    private static final int VER = 2;

    public CoordPref(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("devicemap", Context.MODE_PRIVATE);
        migrateIfNeeded();
    }

    /**
     * v1 的默认判定按品牌白名单给"不转换"，OPPO/vivo 等机型因此偏 500~800 米。
     * v2 统一改为"需要转换"。升级时把 v1 存下的判定清掉，否则老用户
     * 即使装了新版，SharedPreferences 里的旧值仍然会盖住新默认值。
     */
    private void migrateIfNeeded() {
        if (sp.getInt(KEY_VER, 1) >= VER) return;
        sp.edit().remove(KEY).putInt(KEY_VER, VER).apply();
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
        // 结论修正：国产 ROM 的 LocationManager 给的是 GNSS 芯片原始输出（WGS-84），
        // 合规偏移是地图 SDK 在应用层做的，系统层不做。之前按品牌白名单返回
        // "不需要转换"，导致 OPPO/vivo 等机型蓝点整体偏 500~800 米。
        // 现在统一按"需要转换"处理，个别机型不准时用校准一次性修正。
        return true;
    }
}
