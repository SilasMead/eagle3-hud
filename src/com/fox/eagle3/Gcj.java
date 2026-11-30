package com.fox.eagle3;

/**
 * 坐标系转换：WGS-84 <-> GCJ-02。
 *
 * 为什么要它：
 *   - 手机/车机 GPS 给的是 WGS-84
 *   - OSM 路网（本应用内嵌）是 WGS-84
 *   - 高德广播里的目的地 endPOI 是 GCJ-02
 * 三者不统一，重庆实测偏移 477m —— 不转换的话终点会落到隔壁街。
 *
 * 策略：内部全部用 WGS-84（路网和 GPS 天然一致），只在高德数据进来时转一次。
 */
final class Gcj {

    private static final double A = 6378245.0;
    private static final double EE = 0.00669342162296594323;

    private Gcj() {}

    private static boolean outOfChina(double lat, double lng) {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    private static double tLat(double x, double y) {
        double r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return r;
    }

    private static double tLng(double x, double y) {
        double r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return r;
    }

    /** WGS-84 → GCJ-02，返回 {lat, lng} */
    static double[] wgs2gcj(double lat, double lng) {
        if (outOfChina(lat, lng)) return new double[]{lat, lng};
        double dLat = tLat(lng - 105.0, lat - 35.0);
        double dLng = tLng(lng - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI);
        dLng = (dLng * 180.0) / (A / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[]{lat + dLat, lng + dLng};
    }

    /** GCJ-02 → WGS-84，迭代反解，误差 < 1m */
    static double[] gcj2wgs(double glat, double glng) {
        if (outOfChina(glat, glng)) return new double[]{glat, glng};
        double wlat = glat, wlng = glng;
        for (int i = 0; i < 10; i++) {
            double[] t = wgs2gcj(wlat, wlng);
            wlat += glat - t[0];
            wlng += glng - t[1];
        }
        return new double[]{wlat, wlng};
    }
}
