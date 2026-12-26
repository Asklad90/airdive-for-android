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

echo "=== 3. Listing key installed apps & launching MainActivity ==="
adb shell pm list packages -3 > "$OUT_DIR/installed_3p_packages.txt" || true
adb logcat -c
adb shell am start -n "$PKG/.ui.MainActivity"
sleep 3
adb exec-out screencap -p > "$OUT_DIR/01_main_activity.png"

echo "=== 4. Configuring AirDive for Smart Turn E2E benchmark ==="
if [[ -n "${GEMINI_API_KEY:-}" ]]; then
  echo "GEMINI_API_KEY secret detected (length=${#GEMINI_API_KEY}) — enabling LIVE Gemini stress tests"
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_CONFIGURE \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es api_key "$GEMINI_API_KEY" \
    --es engine_mode "SMART_TURN" \
    --ez allow_all true \
    --ez minimal_hud true >/dev/null
else
  echo "No GEMINI_API_KEY secret — running offline Android OS benchmark only"
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_CONFIGURE \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es engine_mode "SMART_TURN" \
    --ez allow_all true \
    --ez minimal_hud true
fi
sleep 1

echo "=== 5. Starting background screen recording (up to 180s) ==="
adb shell screenrecord --time-limit 180 /sdcard/e2e_recording.mp4 &
REC_PID=$!
sleep 1

echo "=== 6. Running on-device real Android E2E & live multi-task Gemini benchmark ==="
REMOTE_DIR="/sdcard/Android/data/$PKG/files"
REPORT_REMOTE="$REMOTE_DIR/airdive_e2e_report.json"
adb shell rm -f "$REPORT_REMOTE" "$REMOTE_DIR"/live_task_*.jpg || true

DEFAULT_LIVE_GOALS="Open Settings, go to Display, and turn on Dark theme||Open Chrome, search Spiderman, and go to Images||Open Settings, go to System, and open Languages||Open Settings, go to System, and open Languages"
EFFECTIVE_GOALS="${LIVE_GOAL:-$DEFAULT_LIVE_GOALS}"

if [[ -n "${GEMINI_API_KEY:-}" && -n "$EFFECTIVE_GOALS" ]]; then
  echo "Running live goals: $EFFECTIVE_GOALS"
  GOALS_B64=$(printf '%s' "$EFFECTIVE_GOALS" | base64 | tr -d '\n')
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_RUN_BENCHMARK \
    -n "$PKG/.debug.DebugE2EReceiver" \
    --es live_goals_b64 "$GOALS_B64"
  WAIT_SECS=390
else
  adb shell am broadcast \
    -a com.airdive.agent.DEBUG_RUN_BENCHMARK \
    -n "$PKG/.debug.DebugE2EReceiver"
  WAIT_SECS=75
fi

echo "=== 7. Waiting up to ${WAIT_SECS}s for benchmark completion report ==="
FOUND=0
for i in $(seq 1 "$WAIT_SECS"); do
  if adb shell "[ -f $REPORT_REMOTE ]" 2>/dev/null; then
    FOUND=1
    break
  fi
  if (( i % 20 == 0 )); then
    echo "  ...still running (${i}s elapsed)"
  fi
  sleep 1
done

adb exec-out screencap -p > "$OUT_DIR/02_post_benchmark.png" || true

# Stop screen recording cleanly so MP4 moov atom finalizes
adb shell pkill -2 screenrecord || true
sleep 2
wait "$REC_PID" 2>/dev/null || true
adb pull /sdcard/e2e_recording.mp4 "$OUT_DIR/e2e_recording.mp4" || true
for f in $(adb shell "ls $REMOTE_DIR/live_task_*.jpg 2>/dev/null" | tr -d '\r'); do
  adb pull "$f" "$OUT_DIR/$(basename "$f")" || true
done
adb logcat -d -s AirDiveE2E:I AndroidRuntime:E > "$OUT_DIR/logcat.txt" || true

if [[ "$FOUND" -ne 1 ]]; then
  echo "ERROR: Benchmark report not produced within ${WAIT_SECS}s!"
  cat "$OUT_DIR/logcat.txt"
  exit 1
fi

adb pull "$REPORT_REMOTE" "$OUT_DIR/airdive_e2e_report.json"
echo "=== 8. E2E Benchmark Summary ==="

python3 - "$OUT_DIR/airdive_e2e_report.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
print("\n=== SUMMARY ===")
for r in data.get("results", []):
    status = "PASS" if r["passed"] else "FAIL"
    print(f"  [{status}] {r['name']}: {r['elapsed_ms']}ms — {r['detail']}")
for t in data.get("live_tasks", []):
    print(f"\n--- Live Task #{t['task_num']}: {t['goal']} ({t['status']}, {t['elapsed_ms']}ms, {t['steps']} steps: {t['vision_steps']} vision / {t['tree_only_steps']} tree-only) ---")
    for line in t.get("logs", []):
        print("   ", line)
if not data.get("ok"):
    print("\nNOTE: One or more checks did not pass — inspect artifacts for diagnostics!")
    sys.exit(1)
print("\nALL REAL-EMULATOR E2E & LIVE GEMINI CHECKS PASSED!")
PY
