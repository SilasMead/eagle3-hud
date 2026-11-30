package com.fox.eagle3;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

/**
 * 只是个入口：申请权限 + 拉起服务 + 让服务在主屏弹出控制面板，然后立刻退出。
 *
 * 为什么不留界面：
 *   这台车机（北汽 ArcFox）会把**任何**前台 Activity 强制投到 1000×400 副屏，
 *   setLaunchDisplayId(DEFAULT_DISPLAY) 也无效。本界面按 1920×1080 设计，
 *   一旦上了副屏就是一片黑，把原厂 AR HUD 顶掉。所以 Activity 必须秒退，
 *   真正的控制面板由 HudService 用悬浮窗画在主屏上。
 */
public class MainActivity extends Activity {

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);

        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{"android.permission.ACCESS_FINE_LOCATION",
                    "android.permission.ACCESS_COARSE_LOCATION"}, 1);
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) { }
        }

        try {
            Intent i = new Intent(this, HudService.class);
            // ★ 不再带 showPanel：点图标进来只摆一个悬浮球，想调参再点球打开控制台。
            //   以前每次都弹面板、还要手动点「收起」，用户明确嫌烦。
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) { }

        finish();
    }
}
