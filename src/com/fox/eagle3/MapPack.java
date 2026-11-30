package com.fox.eagle3;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 离线地图包管理：按省下载 / 检测 / 激活。
 *
 * 存放规则：
 *   getExternalFilesDir()/roads-<slug>.bin   各省包（下载后保留，切换省不用重下）
 *   getExternalFilesDir()/roads.bin          当前生效的包（RoadNet 优先读这个）
 *
 * 激活 = 把 roads-<slug>.bin 复制成 roads.bin。21MB 复制约 1 秒，比改 RoadNet 读多文件省事。
 */
final class MapPack {

    private static final String TAG = "Eagle3Map";

    /** GitHub Releases 地址前缀，放各省 roads-<slug>.bin */
    static final String BASE_URL =
            "https://github.com/silas/eagle3-maps/releases/download/v1/";

    private MapPack() { }

    static File dir(Context ctx) {
        File d = ctx.getExternalFilesDir(null);
        return d != null ? d : new File("/sdcard/Android/data/com.fox.eagle3/files");
    }

    /** 当前生效的路网文件 */
    static File active(Context ctx) {
        return new File(dir(ctx), "roads.bin");
    }

    /** 某省的包 */
    static File pack(Context ctx, String slug) {
        return new File(dir(ctx), "roads-" + slug + ".bin");
    }

    static boolean has(Context ctx, String slug) {
        File f = pack(ctx, slug);
        return f.isFile() && f.length() > 64 * 1024;
    }

    /** 当前生效的包是不是这个省（简单判断：大小一致） */
    static boolean isActive(Context ctx, String slug) {
        File a = active(ctx), p = pack(ctx, slug);
        return a.isFile() && p.isFile() && a.length() == p.length() && a.length() > 64 * 1024;
    }

    static String urlFor(String slug) {
        return BASE_URL + "roads-" + slug + ".bin";
    }

    /**
     * 把某个省的包激活成 roads.bin。
     * 先写临时文件再 rename，避免激活到一半被杀留下个半个文件。
     */
    static boolean activate(Context ctx, String slug) {
        File src = pack(ctx, slug);
        if (!src.isFile()) return false;
        File tmp = new File(dir(ctx), "roads.bin.tmp");
        try {
            copy(src, tmp, null);
            File dst = active(ctx);
            if (dst.exists() && !dst.delete()) return false;
            if (!tmp.renameTo(dst)) return false;
            Log.i(TAG, "已激活地图包: " + slug + " (" + (dst.length() / 1024 / 1024) + "MB)");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "激活失败 " + slug, t);
            tmp.delete();
            return false;
        }
    }

    /** 下载某省的包。progress 回调 0~100，可传 null。 */
    static boolean download(Context ctx, String slug, Progress progress) {
        File dst = pack(ctx, slug);
        File tmp = new File(dir(ctx), "roads-" + slug + ".bin.part");
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlFor(slug));
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "Eagle3");
            int code = c.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "下载失败 HTTP " + code + " " + slug);
                return false;
            }
            long total = c.getContentLength();
            InputStream in = c.getInputStream();
            FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            long got = 0;
            int r;
            int lastPct = -1;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
                got += r;
                if (progress != null && total > 0) {
                    int pct = (int) (got * 100 / total);
                    if (pct != lastPct) { lastPct = pct; progress.onProgress(pct, got, total); }
                }
            }
            out.flush();
            out.close();
            in.close();

            if (got < 64 * 1024) {
                Log.w(TAG, "下载内容过小，可能是 404 页面: " + got + "B");
                tmp.delete();
                return false;
            }
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) return false;
            Log.i(TAG, "下载完成: " + slug + " " + (got / 1024 / 1024) + "MB");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "下载异常 " + slug, t);
            tmp.delete();
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static void copy(File src, File dst, Progress p) throws Exception {
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        byte[] buf = new byte[64 * 1024];
        long total = src.length(), got = 0;
        int r;
        while ((r = in.read(buf)) > 0) {
            out.write(buf, 0, r);
            got += r;
            if (p != null && total > 0) p.onProgress((int) (got * 100 / total), got, total);
        }
        out.flush();
        out.close();
        in.close();
    }

    interface Progress {
        void onProgress(int pct, long got, long total);
    }
}
