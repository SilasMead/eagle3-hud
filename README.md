# Eagle3 HUD

在北极狐（ArcFox）华阳 Adayo 车机的**副屏（1000×400）**上叠一层极简导航：
黑底 + 白色路网 + 绿色路线 + 车头朝上的转向箭头。不修改系统分区，只做显示层。

> 仅供个人学习与自用，不保证适配其它车型。

---

## 它做什么

车机副屏通常只显示一块原厂 AR-HUD 区域。这个 App 用一个悬浮窗把副屏铺满，然后：

- **路线**：从导航软件拿到全程路径点，投影成极简绿线
- **路网**：读取本地离线路网（OSM 提取），画白色道路
- **车头**：GPS 方位 + 速度，地图永远车头朝上
- **转向箭头**：三个箭帽沿轨迹飞，左转/右转是直角弯，左前/右前是斜线

## 两种路线来源

| 模式 | 来源 | 说明 |
|---|---|---|
| 元境模式 | `com.baic.icc.bmap` 的 Binder 通道 | 直接复用原厂地图渲染，最稳 |
| 高德模式 | `com.autonavi.amapauto` + 本机 adb 注入 | 抓 native 路径点，几何更准 |

代码里两条链路都在，靠界面上/配置里切换。**开源版不包含** `fi64`（frida）和高德 native 钩子脚本，
所以高德模式需要你自己准备对应的注入组件；元境模式不依赖这些。

## 目录结构

```
src/com/fox/eagle3/
  HudService.java        核心服务：屏幕、路线、GPS、广播、注入
  HudView.java           HUD 绘制：路网、绿线、车标
  TurnArrowView.java     副屏上方的转向箭帽动画
  NativeMapView.java     元境原生画面直通（SurfaceTexture + GL）
  KoteiWidgetClient.java 元境 Binder 客户端
  RoadNet.java           离线路网加载 / 最近道路 / 算路
  LocalAdb.java          本机 adb 通道（拿 root shell 用）
  BootReceiver.java      开机自启 + ADB 开关自愈
  ControlPanel.java      主屏控制台（悬浮球 / 调参滑块）
  MapPack.java           按省份下载离线地图包
  Provinces.java         省份拼音表
  Gcj.java               GCJ-02 / WGS-84 坐标转换
  GlArrow.java           箭帽 OpenGL 预渲染
```

## 构建

需要 JDK 11+、Android SDK Platform 30、Build-Tools 30.0.3。

```bash
export ANDROID_SDK=/path/to/android-sdk
bash build.sh
```

输出 `Eagle3.apk`。签名优先用 AOSP testkey（`EAGLE3_KEYDIR`），没有就用 debug keystore，谁 clone 都能编。

## 安装

```bash
# USB 连接
bash install.sh

# 无线（先连车机热点）
bash install.sh 192.168.1.23
```

安装脚本会装包、循环授权定位、启动并自检。注意 `install -r` 会清掉运行时权限，脚本里已处理。

## 离线路网

`roads.bin` 不随仓库分发（每省几十 MB）。App 会按顺序找：

1. `assets/roads.bin`（打包进 APK，可选）
2. `/sdcard/Android/data/com.fox.eagle3/files/roads.bin`

格式是自己定义的二进制（节点 + 边 + 道路等级），由 OSM 数据提取生成。
没有路网也能跑——只是副屏上没有白色道路，绿线仍然正常。

## 已知限制

- 只在 **HS7008A / Android 11 / 副屏 1000×400** 上验证过
- 元境模式需要车机自带 `com.baic.icc.bmap`
- 高德模式需要本机 adb 与注入组件（未包含）
- 车机重启后 `adb_enabled` 可能被复位；`BootReceiver` 会尝试写回，但需要一次
  `pm grant com.fox.eagle3 android.permission.WRITE_SECURE_SETTINGS`
- 副屏截屏（screencap / screenrecord）在这台车机上抓不到，调试只能看日志

## 免责声明

本项目只做**显示层**，不参与车辆控制，不修改 `/system`。
在车机上做任何调试都有风险，请自行评估。作者不对任何车机损坏、保修失效负责。

## License

MIT
