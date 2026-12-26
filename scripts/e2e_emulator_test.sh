#!/usr/bin/env bash
set -euo pipefail

OUT_DIR="e2e-artifacts"
mkdir -p "$OUT_DIR"

APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
PKG="com.airdive.agent"
ACC_SVC="$PKG/$PKG.accessibility.AirDiveAccessibilityService"

echo "=== 1. Waiting for Android device & installing APK ==="
adb wait-for-device
adb shell input keyevent 82 || true
adb install -r -g "$APK_PATH"

echo "=== 2. Granting Accessibility, Overlay, Mic, and Notification permissions ==="
adb shell pm grant "$PKG" android.permission.RECORD_AUDIO || true
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
adb shell settings put secure enabled_accessibility_services "$ACC_SVC"
adb shell settings put secure accessibility_enabled 1

echo "=== 3. Launching MainActivity & verifying clean start ==="
adb logcat -c
adb shell am start -n "$PKG/.ui.MainActivity"
sleep 3
adb exec-out screencap -p > "$OUT_DIR/01_main_activity.png"

echo "=== 4. Configuring AirDive for Smart Turn E2E benchmark ==="
if [[ -n "${GEMINI_API_KEY:-}" ]]; then
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_CONFIGURE \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es api_key "$GEMINI_API_KEY" \
    --es engine_mode "SMART_TURN" \
    --ez allow_all true \
    --ez minimal_hud true
else
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_CONFIGURE \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es engine_mode "SMART_TURN" \
    --ez allow_all true \
    --ez minimal_hud true
fi
sleep 1

echo "=== 5. Starting background screen recording ==="
adb shell screenrecord --time-limit 60 /sdcard/e2e_recording.mp4 &
REC_PID=$!
sleep 1

echo "=== 6. Running on-device real Android E2E & latency benchmark ==="
REPORT_REMOTE="/sdcard/Android/data/$PKG/files/airdive_e2e_report.json"
adb shell rm -f "$REPORT_REMOTE" || true

if [[ -n "${LIVE_GOAL:-}" && -n "${GEMINI_API_KEY:-}" ]]; then
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_RUN_BENCHMARK \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es live_goal "$LIVE_GOAL"
else
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_RUN_BENCHMARK \
    -n "$PKG/.debug.DebugE2EReceiver"
fi

echo "=== 7. Waiting for benchmark completion report ==="
FOUND=0
for i in $(seq 1 65); do
  if adb shell "[ -f $REPORT_REMOTE ]" 2>/dev/null; then
    FOUND=1
    break
  fi
  sleep 1
done

adb exec-out screencap -p > "$OUT_DIR/02_post_benchmark.png" || true

# Stop screen recording cleanly so MP4 moov atom finalizes
adb shell pkill -2 screenrecord || true
sleep 2
wait "$REC_PID" 2>/dev/null || true
adb pull /sdcard/e2e_recording.mp4 "$OUT_DIR/e2e_recording.mp4" || true
adb logcat -d -s AirDiveE2E:I AndroidRuntime:E > "$OUT_DIR/logcat.txt" || true

if [[ "$FOUND" -ne 1 ]]; then
  echo "ERROR: Benchmark report not produced within timeout!"
  cat "$OUT_DIR/logcat.txt"
  exit 1
fi

adb pull "$REPORT_REMOTE" "$OUT_DIR/airdive_e2e_report.json"
echo "=== 8. E2E Benchmark Report ==="
cat "$OUT_DIR/airdive_e2e_report.json"

python3 - "$OUT_DIR/airdive_e2e_report.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
print("\n=== SUMMARY ===")
for r in data.get("results", []):
    status = "PASS" if r["passed"] else "FAIL"
    print(f"  [{status}] {r['name']}: {r['elapsed_ms']}ms — {r['detail']}")
assert data.get("ok") is True, "One or more real-emulator E2E checks failed!"
print("ALL REAL-EMULATOR E2E CHECKS PASSED!")
PY
