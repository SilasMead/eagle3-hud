#!/bin/bash
# Eagle3 HUD 安装脚本（开源版，不依赖任何私有工具）
#
# 用法：
#   bash install.sh                # 已连上车机（USB 或已 adb connect）
#   bash install.sh 192.168.1.23   # 指定车机 IP，自动 connect
#
# 关键点：install -r 会清掉运行时权限，且 pm grant 在 PackageManager 未就绪时会静默失败
# 所以必须「装完 → 循环 grant 直到 dumpsys 确认 granted=true → 再启动」

set -u
ADB="${ADB:-adb}"
PKG=com.fox.eagle3
HERE="$(cd "$(dirname "$0")" && pwd)"

echo "════ 1. 连接车机 ════"
if ! $ADB shell true 2>/dev/null; then
  if [ $# -ge 1 ]; then
    echo "  尝试连接 $1:5555"
    $ADB connect "$1:5555" >/dev/null 2>&1
    sleep 2
  fi
fi
if ! $ADB shell true 2>/dev/null; then
  echo "❌ 车机未连接。"
  echo "   · USB：车机开 ADB 后直接插线"
  echo "   · 无线：先连车机热点，再执行 bash install.sh <车机IP>"
  exit 1
fi
$ADB devices | grep -v "List of devices" | head -2

echo
echo "════ 2. 安装 APK ════"
if [ ! -f "$HERE/Eagle3.apk" ]; then
  echo "❌ 找不到 $HERE/Eagle3.apk，先执行 bash build.sh"
  exit 1
fi
$ADB install -r "$HERE/Eagle3.apk" 2>&1 | tail -1

echo
echo "════ 3. 授予权限（循环重试直到生效）════"
ok=0
for i in 1 2 3 4 5; do
  $ADB shell pm grant $PKG android.permission.ACCESS_FINE_LOCATION 2>/dev/null
  $ADB shell pm grant $PKG android.permission.ACCESS_COARSE_LOCATION 2>/dev/null
  sleep 1
  n=$($ADB shell "dumpsys package $PKG" 2>/dev/null | grep -c "ACCESS_FINE_LOCATION: granted=true")
  echo "  第 $i 次 → granted=$([ "$n" != "0" ] && echo YES || echo NO)"
  if [ "$n" != "0" ]; then ok=1; break; fi
done
if [ "$ok" = "0" ]; then
  echo "  ⚠️ 自动授权失败，请在车机上手动点权限弹窗，或执行："
  echo "     $ADB shell pm grant $PKG android.permission.ACCESS_FINE_LOCATION"
fi

echo
echo "════ 4. 启动 ════"
$ADB shell am force-stop $PKG
$ADB shell am start -n $PKG/.MainActivity >/dev/null 2>&1
sleep 6

echo
echo "════ 5. 自检 ════"
LOG=/sdcard/Android/data/$PKG/files/eagle3.log
gps=$($ADB shell "grep -c 'GPS ' $LOG" 2>/dev/null | tr -d '\r')
echo "  GPS 日志: ${gps:-0} 条"
$ADB shell "tail -5 $LOG" 2>/dev/null
echo
echo "完成。完整日志：$ADB shell tail -30 $LOG"
