#!/usr/bin/env bash
# Runs M0 instrumented acceptance tests against an already booted emulator and installed APKs.
# Usage: SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh
set -euo pipefail

SUITE="${SUITE:-full}"
EXPECT_ABI="${EXPECT_ABI:-x86_64}"
EXPECT_PAGE_SIZE="${EXPECT_PAGE_SIZE:-4096}"
mkdir -p test-results

PKG="dev.m0browser.test/androidx.test.runner.AndroidJUnitRunner"
BASE="dev.m0browser.test"

adb wait-for-device
for i in $(seq 1 180); do
  BOOT=$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  if [ "$BOOT" = "1" ]; then break; fi
  sleep 2
done
if [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" != "1" ]; then
  echo "Emulator did not finish booting within timeout"
  exit 1
fi

adb shell getprop ro.build.version.sdk | tee test-results/sdk.txt
adb shell getprop ro.product.cpu.abi | tee test-results/cpu_abi.txt
adb shell getprop ro.build.version.release | tee test-results/release.txt
dumpsys_out="$(adb shell dumpsys package com.google.android.webview 2>/dev/null || true)"
echo "$dumpsys_out" | grep -E "versionName|versionCode" | head -n 5 | tee test-results/webview.txt || true

# Ensure clean state before each matrix run.
adb shell pm clear dev.m0browser || true
adb shell pm clear dev.m0browser.test || true
adb install -r -t apks/android-app-release.apk
adb install -r -t apks/android-app-release-androidTest.apk

run_class() {
  local cls="$1"
  shift
  local log="test-results/instrument-${cls//[^A-Za-z0-9_.]/_}.log"
  echo "=== Running $cls $* ==="
  set +e
  timeout 240 adb shell am instrument -w "$@" -e class "$BASE.$cls" "$PKG" 2>&1 | tee "$log"
  local rc=${PIPESTATUS[0]}
  set -e
  if [ "$rc" -ne 0 ] || ! grep -q "OK (" "$log"; then
    echo "FAILED class $cls (exit=$rc)"
    return 1
  fi
}

run_method() {
  local fq="$1"
  local log="test-results/instrument-${fq//[^A-Za-z0-9_.]/_}.log"
  echo "=== Running $fq ==="
  set +e
  timeout 240 adb shell am instrument -w -e class "$BASE.$fq" "$PKG" 2>&1 | tee "$log"
  local rc=${PIPESTATUS[0]}
  set -e
  if [ "$rc" -ne 0 ] || ! grep -q "OK (" "$log"; then
    echo "FAILED method $fq (exit=$rc)"
    return 1
  fi
}

# T10: minified, non-debuggable Release + JNA/UniFFI + SQLite + 16KB ELF + ABI/page-size check.
run_class "BridgeReleaseTest" -e expectPageSize "$EXPECT_PAGE_SIZE" -e expectAbi "$EXPECT_ABI"

# T05, T06, T07, T08 + shared navigation fixtures.
run_class "StorageAndRulesTest"

if [ "$SUITE" = "api29" ]; then
  # On API 29 WebView typically lacks MULTI_PROFILE; PrivateIsolationTest auto-adapts to verify
  # explicit private refusal + normal browsing unaffected, and we also run the real private test
  # in case the system image ships a newer WebView supporting MULTI_PROFILE.
  run_method "PrivateIsolationTest#t03_normal_privateA_sameRound_privateB_isolationMatrix"
  run_method "PrivateLifecycleTest#t04_simulatedDeleteFailureQueuedRetriedAndNeverReused"
  run_method "PrivateLifecycleTest#t04_simulatedMissingMultiProfileDeniesPrivateAndPreservesNormal"
elif [ "$SUITE" = "ps16k" ]; then
  # On 16KB page emulator verify T03 real isolation and T04 deterministic simulations as well.
  run_method "PrivateIsolationTest#t03_normal_privateA_sameRound_privateB_isolationMatrix"
  run_method "PrivateLifecycleTest#t04_simulatedDeleteFailureQueuedRetriedAndNeverReused"
  run_method "PrivateLifecycleTest#t04_simulatedMissingMultiProfileDeniesPrivateAndPreservesNormal"
else
  run_class "PrivateIsolationTest"
  run_method "PrivateLifecycleTest#t04_simulatedDeleteFailureQueuedRetriedAndNeverReused"
  run_method "PrivateLifecycleTest#t04_simulatedMissingMultiProfileDeniesPrivateAndPreservesNormal"
fi

if [ "$SUITE" = "full" ]; then
  # T01 / T02 cold restore 20 tabs, view budget, renderer crash.
  run_class "TabRestoreAndRecoveryTest"

  # T04 real process kill: phase 1 writes markers then calls Process.killProcess(myPid()).
  # Instrumentation connection dies with the process, so non-zero exit / lost connection is EXPECTED.
  echo "=== T04 phase 1 (expect process death) ==="
  set +e
  timeout 120 adb shell am instrument -w -e phase 1 \
    "dev.m0browser.test/$BASE.PrivateProcessKillRunner" > test-results/t04-kill-phase1.log 2>&1
  P1_RC=$?
  set -e
  echo "Phase 1 exit code (non-zero expected): $P1_RC"
  cat test-results/t04-kill-phase1.log
  if [ "$P1_RC" -eq 0 ] && grep -q "FAIL" test-results/t04-kill-phase1.log; then
    echo "Phase 1 reported failure"
    exit 1
  fi
  # Confirm process is really gone before cold-starting phase 2.
  for i in $(seq 1 20); do
    PID=$(adb shell pidof dev.m0browser 2>/dev/null | tr -d '\r' || true)
    if [ -z "$PID" ]; then break; fi
    sleep 1
  done
  adb shell am force-stop dev.m0browser || true
  sleep 3

  # Verify phase-1 marker file exists on device (proves kill happened AFTER markers were written, not at startup).
  set +e
  adb shell am instrument -w -e phase 2 \
    "dev.m0browser.test/$BASE.PrivateProcessKillRunner" 2>&1 | tee test-results/t04-kill-phase2.log
  P2_RC=${PIPESTATUS[0]}
  set -e
  cat test-results/t04-kill-phase2.log | tail -n 40
  if [ "$P2_RC" -ne 0 ] || ! grep -q "OK (" test-results/t04-kill-phase2.log; then
    echo "FAILED T04 phase 2 verification (exit=$P2_RC)"
    exit 1
  fi
fi

echo "All instrumented tests passed for SUITE=$SUITE"
