package com.fox.eagle3;

/**
 * 全国省级行政区表：用于「定位 → 识别所属省 → 下载对应离线地图包」。
 *
 * 为什么按省分包而不是按城市：
 *   全国 300+ 个地级市，逐个生成不现实；而只有 34 个省级行政区，
 *   且每个省包本身就包含全省所有城市/县城的路网（我们自用的重庆包 21MB 就覆盖全市 14 万条路）。
 *
 * 数据源：https://download.openstreetmap.fr/extracts/asia/china/<slug>-latest.osm.pbf
 * 生成：tools/pbf2roads.py
 */
final class Provinces {

    static final class P {
        final String name;      // 中文名
        final String slug;      // OSM 数据文件 slug
        final double lat, lng;  // 中心点（用于"最近省"兜底判断）
        // 粗略包围盒（lat1, lng1, lat2, lng2）—— 只用于快速过滤，边界城市会落到邻省
        final double la1, lo1, la2, lo2;

        P(String name, String slug, double lat, double lng,
          double la1, double lo1, double la2, double lo2) {
            this.name = name; this.slug = slug;
            this.lat = lat; this.lng = lng;
            this.la1 = la1; this.lo1 = lo1; this.la2 = la2; this.lo2 = lo2;
        }

        boolean inBox(double la, double lo) {
            return la >= la1 && la <= la2 && lo >= lo1 && lo <= lo2;
        }
    }

    /** 34 个省级行政区（不含港澳台） */
    static final P[] ALL = {
        new P("北京", "beijing",      39.90, 116.41,  39.44, 115.42,  41.06, 117.51),
        new P("天津", "tianjin",      39.13, 117.20,  38.55, 116.70,  40.25, 118.06),
        new P("河北", "hebei",        38.04, 114.50,  36.05, 113.45,  42.62, 119.85),
        new P("山西", "shanxi",       37.87, 112.55,  34.58, 110.23,  40.73, 114.55),
        new P("内蒙古", "neimenggu",  40.82, 111.75,  37.40,  97.12,  53.33, 126.04),
        new P("辽宁", "liaoning",     41.80, 123.43,  38.72, 118.83,  43.49, 125.78),
        new P("吉林", "jilin",        43.88, 125.32,  40.87, 121.62,  46.30, 131.31),
        new P("黑龙江", "heilongjiang",45.75, 126.65,  43.42, 121.18,  53.56, 135.09),
        new P("上海", "shanghai",     31.23, 121.47,  30.68, 120.85,  31.88, 122.12),
        new P("江苏", "jiangsu",      32.06, 118.80,  30.76, 116.36,  35.13, 121.96),
        new P("浙江", "zhejiang",     30.27, 120.16,  27.03, 118.02,  31.18, 123.15),
        new P("安徽", "anhui",        31.82, 117.23,  29.40, 114.87,  34.65, 119.65),
        new P("福建", "fujian",       26.07, 119.30,  23.53, 115.84,  28.32, 120.72),
        new P("江西", "jiangxi",      28.68, 115.86,  24.49, 113.57,  30.08, 118.48),
        new P("山东", "shandong",     36.67, 117.00,  34.38, 114.81,  38.40, 122.71),
        new P("河南", "henan",        34.75, 113.63,  31.38, 110.35,  36.37, 116.65),
        new P("湖北", "hubei",        30.59, 114.31,  29.03, 108.36,  33.27, 116.13),
        new P("湖南", "hunan",        28.23, 112.94,  24.63, 108.79,  30.13, 114.26),
        new P("广东", "guangdong",    23.13, 113.26,  20.22, 109.66,  25.52, 117.20),
        new P("广西", "guangxi",      22.82, 108.37,  20.89, 104.45,  26.39, 112.06),
        new P("海南", "hainan",       20.03, 110.33,  18.15, 108.62,  20.17, 111.05),
        new P("重庆", "chongqing",    29.56, 106.55,  28.16, 105.29,  32.20, 110.19),
        new P("四川", "sichuan",      30.57, 104.07,  26.05,  97.35,  34.31, 108.55),
        new P("贵州", "guizhou",      26.60, 106.63,  24.62, 103.60,  29.22, 109.56),
        new P("云南", "yunnan",       25.04, 102.72,  21.14,  97.53,  29.25, 106.19),
        new P("西藏", "xizang",       29.65,  91.13,  26.85,  78.39,  36.53, 99.11),
        new P("陕西", "shaanxi",      34.34, 108.94,  31.71, 105.49,  39.59, 111.24),
        new P("甘肃", "gansu",        36.06, 103.83,  32.11,  92.13,  42.79, 108.71),
        new P("青海", "qinghai",      36.62, 101.78,  31.60,  89.35,  39.20, 103.07),
        new P("宁夏", "ningxia",      38.47, 106.27,  35.24, 104.28,  39.39, 107.66),
        new P("新疆", "xinjiang",     43.83,  87.62,  34.33,  73.40,  49.18,  96.39),
        new P("台湾", "taiwan",       25.03, 121.57,  21.90, 119.30,  25.30, 122.00),
        new P("香港", "hongkong",     22.32, 114.17,  22.15, 113.83,  22.56, 114.44),
        new P("澳门", "macau",        22.20, 113.54,  22.10, 113.52,  22.22, 113.60),
    };

    private Provinces() { }

    /**
     * 按经纬度识别省份。
     * 策略：先看哪些包围盒命中；多个命中时取中心点最近的（省界不规则，最近中心更靠谱）。
     * 全不命中时，取离得最近的那个省的包围盒距离。
     */
    static P find(double lat, double lng) {
        P best = null;
        double bestD = Double.MAX_VALUE;
        for (P p : ALL) {
            double d = dist(lat, lng, p.lat, p.lng);
            if (p.inBox(lat, lng) && d < bestD) {
                bestD = d;
                best = p;
            }
        }
        if (best != null) return best;

        // 没命中任何包围盒（在海上/边界外），退回最近的省
        for (P p : ALL) {
            double d = dist(lat, lng, p.lat, p.lng);
            if (d < bestD) { bestD = d; best = p; }
        }
        return best;
    }

    static double dist(double la1, double lo1, double la2, double lo2) {
        double dy = (la1 - la2) * 111320.0;
        double dx = (lo1 - lo2) * 111320.0 * Math.cos(Math.toRadians(la1));
        return Math.sqrt(dx * dx + dy * dy);
    }
}
