# 鹰眼地图 12.1.0 · 公开分享版

[下载安装包与源码](https://github.com/SilasMead/eagle3-hud/releases/tag/v12.1.0) · [路网目录](docs/CATALOG.md) · [架构和测试](docs/设计与验证.md) · [双应用恢复验收](https://github.com/SilasMead/FoxDesktop/blob/main/docs/安装与恢复验收.md)

这是独立的横屏 Android 地图。目标设备为 Android 11 的极狐 S5，支持在普通应用窗口查看地区道路和 GPS 位置，兼容设备还可尝试元境地图小组件。应用使用独立包名 io.github.silasmead.eaglemap，可与旧 com.fox.eagle3 并存。两者的安装与数据目录相互独立。

| 功能 | 当前分享版 | 旧版差异 |
|---|---|---|
| 离线路网 | 33 个地区按需下载、离线校验、附近道路、方位跟随 | 不自动使用旧版 roads.bin |
| 位置 | 点定位后向 Android 申请精确位置，离开应用停止 | 不在后台追踪车辆 |
| 元境 | 单独点选，要求已安装且允许绑定的兼容地图服务 | 不保证不同固件均能渲染 |
| HUD | 当前应用窗口，不接管原车副屏 | 旧版的副屏悬浮层、控制台、转向提示和自启动未启用 |
| 导航 | 元境画面由现有服务决定，离线模式只显示本地道路 | 不抓取高德进程路线，不自动开启调试，不运行本地 ADB |

## 从零安装

1. 先保留原厂导航及车机默认桌面。停车后安装 EagleMap-12.1.0.apk，确认桌面出现“鹰眼地图 · 分享版”。不要求设备平台签名。
2. 点“下载地图”，选择地区。首次下载需要联网，若已有同名有效文件则复用。校验通过后会从当地道路选一个示例位置，顶部有明确说明。
3. 点“定位”并授予使用期间精确位置。没有卫星定位时不能把示例点当作当前位置。车库可能收不到定位。回到前台如显示已暂停，再点定位。
4. “离线路网”可选择手动导入或已下载的包。“元境地图”与离线路网分开运行，缺少服务时返回离线选项。如果元境出现黑屏、原车地图异常或显示不符，退出分享版并使用原车导航。
5. 点“退出”关闭。卸载前保留路网副本。分享版未在实车和模拟器上完成功能验收，不能替代原车导航、仪表和告警。

## 12.1.0 离线装机

发布的 APK 内置重庆路网，首次打开自动校验并显示示例位置。点“导入文件”选择其他地区的 roads-地区.bin，再选择对应地区。程序会检查长度和 SHA-256，失败会保留已有有效包。下次启动自动打开上次成功载入的地区。没有文件选择器的设备可按下文手动复制。随包路网 © OpenStreetMap contributors，遵循 [ODbL 1.0](https://www.openstreetmap.org/copyright)。

复现带路网的构建，在 share 目录执行 `MAP_DIR=/path/to/maps ./build.sh`，该目录须包含目录清单中的 roads-chongqing.bin。省略 MAP_DIR 时生成轻量版。构建输出未签名。

## 离线导入

在安装应用后先启动一次，点“离线路网”并选一次地区，确认创建了应用专属目录。将下载目录中的原文件放入本应用外部 files 目录。支持 ADB 的授权设备可用以下示例，将 SERIAL 替换成核对过的设备序列号。

~~~sh
adb -s SERIAL push roads-hubei.bin /sdcard/Android/data/io.github.silasmead.eaglemap/files/roads-hubei.bin
~~~

使用相同地区名称从应用中打开。文件名、长度、SHA-256 必须匹配。不要把其他地区的包改名，不要把地图放进系统分区。受限设备如不允许导入，请使用应用内下载。下载链路经 GitHub 和其文件托管服务，所选地区名可能出现在网络请求中。分享版不向地图包服务器发送 GPS 坐标。元境导航遵循其自身的数据条款。

## 开发

安装 JDK 17、Android SDK Platform 35、Build Tools 35.0.0、Bash、zip，设置 JAVA_HOME、PATH 和 ANDROID_HOME。在本目录执行下列命令。

~~~sh
./build.sh
./tests/verify.sh /absolute/path/to/map-directory
~~~

构建输出为 out/EagleMap-12.1.0-unsigned.apk，开发者请用自己的证书签名。测试目录需包含全部 33 个已下载文件。仅需安装时请使用发布页已签名 APK。地图数据 © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright)，使用 ODbL 1.0。代码使用 MIT，地图按各自许可分发。
