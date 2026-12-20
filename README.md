# 鹰眼地图 · Eagle3

**[下载 12.1.0 社区签名版](https://github.com/SilasMead/eagle3-hud/releases/tag/v12.1.0)** · [安装与地图导入](share/README.md) · [设计文档](share/docs/设计与验证.md) · [地图包](https://github.com/SilasMead/eagle3-maps) · [狐桌面](https://github.com/SilasMead/FoxDesktop)

新用户请从 **share/** 开始。分享版在应用窗口中显示地区离线路网、GPS 位置和兼容元境小组件。无需平台签名，不覆盖 HUD。使用独立包名，可与旧版并存。旧版副屏、高德进程路线获取和自动开启调试功能不在当前 APK 内。

构建分享版请进入 share 运行 ./build.sh。根目录 src、build.sh 和 install.sh 为历史研究版本，安装条件与新版不同，请勿混用。

## 历史设计记录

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


历史功能描述仅对应旧项目。完整版本历史可查阅 Git 提交。
