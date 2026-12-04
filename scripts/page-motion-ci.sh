#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

reports=build/page-motion-ci
package=cn.toside.music.nativeapp
runner="$package.test/$package.NativeTestRunner"
test_class="$package.ui.PageMotionSystemBackTest"
mkdir -p "$reports"

adb shell settings put global device_provisioned 1
adb shell settings put secure user_setup_complete 1
adb shell settings put secure back_gesture_inset_scale_left 1
adb shell settings put secure back_gesture_inset_scale_right 1
adb shell cmd overlay enable-exclusive --user 0 --category com.android.internal.systemui.navbar.gestural
adb shell settings put global enable_back_animation 1
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$scale" 1
done
adb shell settings put system show_touches 1
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
{
  adb shell getprop ro.build.version.release
  adb shell getprop ro.build.version.sdk
  adb shell cmd overlay list --user 0
  adb shell wm size
  adb shell wm density
  adb shell settings list global | grep 'animation_scale'
  adb shell settings get global animator_duration_scale
  adb shell settings get secure navigation_mode
  adb shell getprop qemu.hw.mainkeys
  adb shell dumpsys window displays
  adb shell getevent -lp || true
} > "$reports/emulator.txt"
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

record_test() {
  local label=$1 method=$2 remote="/sdcard/page-motion-$1.mp4"
  local recorder result=0
  adb shell am force-stop "$package"
  adb logcat -c
  adb shell screenrecord --size 720x1600 --time-limit 95 --bit-rate 4000000 "$remote" > "$reports/$label-recorder.txt" 2>&1 &
  recorder=$!
  sleep 2
  adb shell am instrument -w -r -e class "$test_class#$method" -e pageMotionSystemBack true "$runner" \
    | tr -d '\r' | tee "$reports/$label-test.txt" || result=1
  sleep 1
  adb shell 'pkill -2 -x screenrecord || true'
  wait "$recorder" || true
  adb pull "$remote" "$reports/$label.mp4" || result=1
  adb logcat -d -s PageMotionVerification:I TestRunner:I AndroidRuntime:E BackAnimationController:V BackNavigationController:V NoBackGesture:V '*:S' > "$reports/$label-frames.txt" || true
  adb shell dumpsys activity service com.android.systemui/.SystemUIService > "$reports/$label-systemui.txt" || true
  grep -q '^OK (1 test)' "$reports/$label-test.txt" || result=1
  if grep -q 'INSTRUMENTATION_STATUS_CODE: -4' "$reports/$label-test.txt"; then result=1; fi
  test -s "$reports/$label.mp4" || result=1
  return "$result"
}

result=0
record_test search-grid searchGridSystemBack || result=1
record_test browser-grid browserGridSystemBack || result=1
exit "$result"
