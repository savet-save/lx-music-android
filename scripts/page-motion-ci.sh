#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

reports=build/page-motion-ci
package=cn.toside.music.nativeapp
runner="$package.test/$package.NativeTestRunner"
test_class="$package.ui.PageMotionSystemBackTest"
mkdir -p "$reports"

adb shell wm size 720x1280
adb shell wm density 320
adb shell cmd overlay enable-exclusive --user 0 --category com.android.internal.systemui.navbar.gestural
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
} > "$reports/emulator.txt"
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

record_test() {
  local label=$1 method=$2 remote="/sdcard/page-motion-$1.mp4"
  local recorder result=0
  adb shell am force-stop "$package"
  adb logcat -c
  adb shell screenrecord --time-limit 95 --bit-rate 4000000 "$remote" > "$reports/$label-recorder.txt" 2>&1 &
  recorder=$!
  sleep 2
  adb shell am instrument -w -r -e class "$test_class#$method" -e pageMotionSystemBack true "$runner" \
    | tr -d '\r' | tee "$reports/$label-test.txt" || result=1
  sleep 1
  adb shell 'pkill -2 -x screenrecord || true'
  wait "$recorder" || true
  adb pull "$remote" "$reports/$label.mp4" || result=1
  adb logcat -d -s PageMotionVerification:I TestRunner:I AndroidRuntime:E '*:S' > "$reports/$label-frames.txt" || true
  grep -q '^OK (1 test)' "$reports/$label-test.txt" || result=1
  if grep -q 'INSTRUMENTATION_STATUS_CODE: -4' "$reports/$label-test.txt"; then result=1; fi
  test -s "$reports/$label.mp4" || result=1
  return "$result"
}

result=0
record_test search-grid searchGridSystemBack || result=1
record_test browser-grid browserGridSystemBack || result=1
exit "$result"
