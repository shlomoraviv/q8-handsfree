#!/usr/bin/env bash
# Takes real screenshots of the app on the CI emulator (demo mode with sample data).
set -x
APK="$1"
OUT="$2"
mkdir -p "$OUT"
PKG=com.q8.handsfree
ACT=$PKG/.MainActivity

adb wait-for-device
adb shell input keyevent 82 || true
adb shell wm dismiss-keyguard || true
adb shell settings put system screen_off_timeout 1800000 || true
adb shell svc power stayon true || true

# clean status bar (SystemUI demo mode)
adb shell settings put global sysui_demo_allowed 1 || true
adb shell am broadcast -a com.android.systemui.demo -e command enter || true
adb shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm 1000 || true
adb shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false || true
adb shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 || true
adb shell am broadcast -a com.android.systemui.demo -e command notifications -e visible false || true

adb install -r -g "$APK"

shot() {
  local name="$1"; shift
  adb shell am start -W -n $ACT --ez demo true "$@"
  sleep 4
  adb exec-out screencap -p > "$OUT/$name.png"
}

shot 1-dialer   --ei page 0 --es number 0501234567
shot 2-recents  --ei page 1
shot 3-contacts --ei page 2
shot 4-settings --ei page 3
shot 5-incoming --ei page 0 --es call incoming
adb shell input keyevent 4 || true
sleep 1
shot 6-active   --ei page 0 --es call active

ls -la "$OUT"
