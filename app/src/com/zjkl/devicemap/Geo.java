package com.zjkl.devicemap;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 距离、方位、坐标解析。 */
public class Geo {

    private static final double R = 6371008.8;

    public static double distance(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    public static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2)
                - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static String compass(double deg) {
        String[] names = {"北", "东北", "东", "东南", "南", "西南", "西", "西北"};
        int i = (int) (((deg + 22.5) % 360) / 45);
        return names[Math.max(0, Math.min(7, i))];
    }

    private static double[] ok(double a, double b) {
        if (a < -90 || a > 90 || b < -180 || b > 180) return null;
        return new double[]{a, b};
    }

    /**
     * 从地图链接或纯文本里解析经纬度。
     * 支持高德 position=lng,lat、lng=&lat=、百度 location=lat,lng、
     * Google ?q= / @lat,lng、Apple ?ll=、经度…纬度…、裸坐标。
     */
    public static double[] parse(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.length() == 0) return null;

        Matcher m = Pattern.compile("position=([0-9.]+),([0-9.]+)").matcher(t);
        if (m.find()) return ok(dbl(m.group(2)), dbl(m.group(1)));

        Matcher ml = Pattern.compile("[?&]lng=([0-9.]+)").matcher(t);
        Matcher mt = Pattern.compile("[?&]lat=([0-9.]+)").matcher(t);
        if (ml.find() && mt.find()) return ok(dbl(mt.group(1)), dbl(ml.group(1)));

        Matcher m2 = Pattern.compile("(?:location|q|query|ll)=(-?[0-9.]+),(-?[0-9.]+)").matcher(t);
        if (m2.find()) {
            double a = dbl(m2.group(1)), b = dbl(m2.group(2));
            if (a >= 15 && a <= 55 && b >= 70 && b <= 140) return ok(a, b);
            if (a >= 70 && a <= 140 && b >= 15 && b <= 55) return ok(b, a);
        }

        Matcher m3 = Pattern.compile("@(-?[0-9.]+),(-?[0-9.]+)").matcher(t);
        if (m3.find()) return ok(dbl(m3.group(1)), dbl(m3.group(2)));

        Matcher mj = Pattern.compile("经度\\s*[:：=]?\\s*(-?[0-9.]+)").matcher(t);
        Matcher mw = Pattern.compile("纬度\\s*[:：=]?\\s*(-?[0-9.]+)").matcher(t);
        if (mj.find() && mw.find()) return ok(dbl(mw.group(1)), dbl(mj.group(1)));

        Matcher m4 = Pattern.compile("(-?[0-9]{1,3}(?:\\.[0-9]{2,})?)\\s*[,， ]\\s*(-?[0-9]{1,3}(?:\\.[0-9]{2,})?)").matcher(t);
        if (m4.find()) {
            double a = dbl(m4.group(1)), b = dbl(m4.group(2));
            if (a >= 15 && a <= 55 && b >= 70 && b <= 140) return ok(a, b);
            if (a >= 70 && a <= 140 && b >= 15 && b <= 55) return ok(b, a);
        }
        return null;
    }

    private static double dbl(String s) {
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return Double.NaN;
        }
    }
}
