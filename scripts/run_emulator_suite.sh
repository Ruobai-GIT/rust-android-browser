#!/usr/bin/env bash
# Runs M0 instrumented acceptance tests against an already booted emulator and installed APKs.
# Usage: SUITE=full EXPECT_ABI=x86_64 EXPECT_PAGE_SIZE=4096 bash scripts/run_emulator_suite.sh
set -euo pipefail

# Prevent MSYS2/Git Bash on Windows from rewriting POSIX device paths (e.g. /sdcard/...) into
# local Windows paths when invoking native adb.exe.
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) export MSYS2_ARG_CONV_EXCL="*" ;;
esac

SUITE="${SUITE:-full}"
EXPECT_ABI="${EXPECT_ABI:-x86_64}"
EXPECT_PAGE_SIZE="${EXPECT_PAGE_SIZE:-4096}"
ROOT_DIR="${GITHUB_WORKSPACE:-$PWD}"
cd "$ROOT_DIR"
mkdir -p test-results

PKG="dev.m0browser.test/androidx.test.runner.AndroidJUnitRunner"
BASE="dev.m0browser.test"

ADB_BIN="${ADB:-adb}"

# Cross-platform timeout wrapper (Ubuntu provides `timeout`; macOS runners need a Perl fallback).
run_with_timeout() {
  local secs="$1"
  shift
  if command -v timeout >/dev/null 2>&1; then
    timeout "$secs" "$@"
  else
    perl -e 'my $s = shift @ARGV; alarm $s; exec @ARGV or die $!;' "$secs" "$@"
  fi
}

adb_cmd() {
  run_with_timeout 60 "$ADB_BIN" "$@"
}

# A vanished emulator makes plain adb logcat wait indefinitely. Save host diagnostics and
# stop this job promptly, without obscuring the first instrument failure or timing out uploads.
require_device_after_failure() {
  if ! run_with_timeout 15 "$ADB_BIN" wait-for-device; then
    DEVICE_DISCONNECTED=1
    echo "Emulator disconnected after $1" | tee test-results/device-disconnected.txt
    run_with_timeout 5 "$ADB_BIN" devices -l >> test-results/device-disconnected.txt 2>&1 || true
    if [ -r /sys/fs/cgroup/memory.events ]; then
      cat /sys/fs/cgroup/memory.events >> test-results/device-disconnected.txt
    fi
    exit 1
  fi
}

collect_reports() {
  if [ "${DEVICE_DISCONNECTED:-0}" = 1 ]; then return; fi
  echo "=== Collecting device reports ==="
  mkdir -p test-results/device-info
  run_with_timeout 30 "$ADB_BIN" logcat -d -s M0DeviceInfo:I '*:S' > test-results/m0-device-info-logcat.txt 2>/dev/null || true
  run_with_timeout 40 "$ADB_BIN" logcat -d -t 15000 > test-results/logcat-tail.txt 2>/dev/null || true
  run_with_timeout 20 "$ADB_BIN" shell "ps -A | grep m0browser" > test-results/processes.txt 2>/dev/null || true
  # Reports are written to targetContext (dev.m0browser) external files dir.
  local files
  files=$(run_with_timeout 20 "$ADB_BIN" shell "ls -1 /sdcard/Android/data/dev.m0browser/files/m0-reports/ 2>/dev/null" 2>/dev/null | tr -d '\r' || true)
  echo "$files" > test-results/device-files.txt
  for f in $files; do
    run_with_timeout 15 "$ADB_BIN" pull "/sdcard/Android/data/dev.m0browser/files/m0-reports/$f" "test-results/device-info/$f" >/dev/null 2>&1 || true
  done
  run_with_timeout 15 "$ADB_BIN" shell "dumpsys dropbox --print data_app_anr data_app_crash 2>/dev/null | tail -n 400" > test-results/dropbox-crashes.txt 2>/dev/null || true
  python3 - <<'PY' || true
import json, pathlib
src = pathlib.Path("test-results/m0-device-info-logcat.txt")
out = pathlib.Path("test-results/device-info")
out.mkdir(parents=True, exist_ok=True)
if src.exists():
    idx = 0
    for line in src.read_text(encoding="utf-8", errors="replace").splitlines():
        i = line.find('{')
        if i < 0 or 'manufacturer' not in line:
            continue
        raw = line[i:].strip()
        try:
            obj = json.loads(raw)
        except Exception:
            continue
        idx += 1
        name = f"logcat-report-{idx:03d}-{obj.get('scenario', 'info')}.json"
        (out / name).write_text(json.dumps(obj, indent=2, ensure_ascii=False), encoding="utf-8")
PY
}

trap collect_reports EXIT

echo "=== Waiting for emulator (adb=$ADB_BIN) ==="
run_with_timeout 120 "$ADB_BIN" wait-for-device
for i in $(seq 1 180); do
  BOOT=$(adb_cmd shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  if [ "$BOOT" = "1" ]; then break; fi
  sleep 2
done
if [ "$(adb_cmd shell getprop sys.boot_completed | tr -d '\r')" != "1" ]; then
  echo "Emulator did not finish booting within timeout"
  exit 1
fi

adb_cmd shell getprop ro.build.version.sdk | tee test-results/sdk.txt
adb_cmd shell getprop ro.product.cpu.abi | tee test-results/cpu_abi.txt
adb_cmd shell getprop ro.build.version.release | tee test-results/release.txt
echo "PAGE_SIZE=$(adb_cmd shell getconf PAGE_SIZE | tr -d '\r')" | tee test-results/page_size.txt
for scale in animator_duration_scale transition_animation_scale window_animation_scale; do
  echo "$scale=$(adb_cmd shell settings get global "$scale" | tr -d '\r')"
done | tee test-results/animation-scales.txt
dumpsys_out="$(adb_cmd shell dumpsys package com.google.android.webview 2>/dev/null || true)"
echo "$dumpsys_out" | grep -E "versionName|versionCode" | head -n 5 | tee test-results/webview.txt || true

# Wait for package manager service to be ready and install APKs with retry.
for attempt in 1 2 3 4 5; do
  if adb_cmd shell pm path android >/dev/null 2>&1; then
    break
  fi
  echo "Waiting for package manager (attempt $attempt)..."
  sleep 5
done
adb_cmd shell pm clear dev.m0browser || true
adb_cmd shell pm clear dev.m0browser.test || true

install_with_retry() {
  local apk="$1"
  for attempt in 1 2 3 4; do
    if adb_cmd install -r -t "$apk"; then
      return 0
    fi
    echo "adb install failed for $apk (attempt $attempt), retrying in 5s..."
    sleep 5
  done
  echo "FAILED to install $apk after retries"
  return 1
}

if [ -z "${APP_APK:-}" ]; then
  APP_APK=$(find "$ROOT_DIR/apks" -name 'android-app-release.apk' -type f | head -n 1)
fi
if [ -z "${TEST_APK:-}" ]; then
  TEST_APK=$(find "$ROOT_DIR/apks" -name 'android-app-release-androidTest.apk' -type f | head -n 1)
fi
if [ -z "$APP_APK" ] || [ -z "$TEST_APK" ]; then
  echo "ERROR: APKs not found under $ROOT_DIR/apks; contents:"
  find "$ROOT_DIR/apks" -maxdepth 5 || true
  exit 1
fi
echo "Using APP_APK=$APP_APK"
echo "Using TEST_APK=$TEST_APK"
install_with_retry "$APP_APK"
install_with_retry "$TEST_APK"
adb_cmd shell cmd package compile -m speed -f dev.m0browser || true
adb_cmd shell cmd package compile -m speed -f dev.m0browser.test || true
# Settle post-boot CPU churn before launching instrumentation processes.
sleep 10
adb_cmd shell am force-stop dev.m0browser || true
adb_cmd shell am force-stop dev.m0browser.test || true
adb_cmd logcat -c || true
echo "=== APKs installed, starting instrumented tests ==="

FAILURES_COUNT=0
FAILURE_SUMMARY=""

record_failure() {
  FAILURES_COUNT=$((FAILURES_COUNT + 1))
  FAILURE_SUMMARY="${FAILURE_SUMMARY}  - $1\n"
}

run_class() {
  local cls="$1"
  shift
  local log="test-results/instrument-${cls//[^A-Za-z0-9_.]/_}.log"
  echo "=== Running $cls $* ==="
  adb_cmd logcat -c || true
  set +e
  run_with_timeout 900 "$ADB_BIN" shell am instrument -w -e class "$BASE.$cls" "$@" "$PKG" 2>&1 | tee "$log"
  local rc=${PIPESTATUS[0]}
  set -e
  if [ "$rc" -ne 0 ] || ! grep -q "OK (" "$log"; then
    echo "FAILED class $cls (exit=$rc)"
    require_device_after_failure "$cls"
    run_with_timeout 20 "$ADB_BIN" logcat -d -t 600 AndroidRuntime:E ActivityManager:E libc:F DEBUG:F '*:S' | tee -a "$log" || true
    record_failure "class $cls (exit=$rc)"
    adb_cmd shell am force-stop dev.m0browser || true
    sleep 2
  fi
}

run_method() {
  local fq="$1"
  local log="test-results/instrument-${fq//[^A-Za-z0-9_.]/_}.log"
  echo "=== Running $fq ==="
  adb_cmd logcat -c || true
  set +e
  run_with_timeout 900 "$ADB_BIN" shell am instrument -w -e class "$BASE.$fq" "$PKG" 2>&1 | tee "$log"
  local rc=${PIPESTATUS[0]}
  set -e
  if [ "$rc" -ne 0 ] || ! grep -q "OK (" "$log"; then
    echo "FAILED method $fq (exit=$rc)"
    require_device_after_failure "$fq"
    run_with_timeout 20 "$ADB_BIN" logcat -d -t 600 AndroidRuntime:E ActivityManager:E libc:F DEBUG:F '*:S' | tee -a "$log" || true
    record_failure "method $fq (exit=$rc)"
    adb_cmd shell am force-stop dev.m0browser || true
    sleep 2
  fi
}

run_t04_kill_test() {
  # T01 / T02 cold restore 20 tabs, view budget, renderer crash.
  run_class "TabRestoreAndRecoveryTest"

  # T04 real process kill: phase 1 writes markers then calls Process.killProcess(myPid()).
  # Instrumentation connection dies with the process, so non-zero exit / lost connection is EXPECTED.
  echo "=== T04 phase 1 (expect process death) ==="
  set +e
  run_with_timeout 120 "$ADB_BIN" shell am instrument -w -e phase 1 \
    "dev.m0browser.test/$BASE.PrivateProcessKillRunner" > test-results/t04-kill-phase1.log 2>&1
  P1_RC=$?
  set -e
  echo "Phase 1 exit code (non-zero expected): $P1_RC"
  cat test-results/t04-kill-phase1.log
  if [ "$P1_RC" -eq 0 ] && grep -q "FAIL" test-results/t04-kill-phase1.log; then
    echo "Phase 1 reported failure"
    record_failure "T04 phase 1 reported failure"
  fi
  # Confirm process is really gone before cold-starting phase 2.
  for i in $(seq 1 20); do
    PID=$(adb_cmd shell pidof dev.m0browser 2>/dev/null | tr -d '\r' || true)
    if [ -z "$PID" ]; then break; fi
    sleep 1
  done
  adb_cmd shell am force-stop dev.m0browser || true
  sleep 3

  # Verify phase-1 marker file exists on device (proves kill happened AFTER markers were written, not at startup).
  set +e
  run_with_timeout 240 "$ADB_BIN" shell am instrument -w -e phase 2 \
    "dev.m0browser.test/$BASE.PrivateProcessKillRunner" 2>&1 | tee test-results/t04-kill-phase2.log
  P2_RC=${PIPESTATUS[0]}
  set -e
  cat test-results/t04-kill-phase2.log | tail -n 40
  if [ "$P2_RC" -ne 0 ] || ! grep -q "OK (" test-results/t04-kill-phase2.log; then
    echo "FAILED T04 phase 2 verification (exit=$P2_RC)"
    record_failure "T04 phase 2 verification (exit=$P2_RC)"
  fi
}

# T10: minified, non-debuggable Release + JNA/UniFFI + SQLite + 16KB ELF + ABI/page-size check.
run_class "BridgeReleaseTest" -e expectPageSize "$EXPECT_PAGE_SIZE" -e expectAbi "$EXPECT_ABI"

# On API 36+, Android 16 can silently run non-16KB-aligned native libraries in "page-size compat mode"
# instead of failing to load them. Verify our app is NOT in compat mode so 16KB support is genuine.
sdk_int=$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r' || echo 0)
if [[ "$sdk_int" =~ ^[0-9]+$ ]] && [ "$sdk_int" -ge 36 ]; then
  pkg_dump="$(adb_cmd shell dumpsys package dev.m0browser 2>/dev/null || true)"
  echo "$pkg_dump" > test-results/package-dump.txt
  compat_val="$(echo "$pkg_dump" | grep -oE 'pageSizeCompat=[0-9]+' | head -n 1 || true)"
  echo "PageSizeCompat check: found '$compat_val' (SDK $sdk_int)"
  if [ "$compat_val" != "pageSizeCompat=0" ]; then
    record_failure "Page-size compat check failed: expected pageSizeCompat=0 on API $sdk_int, got '${compat_val:-missing}'"
  fi
fi

# T05, T06, T07, T08 + shared navigation fixtures.
run_class "StorageAndRulesTest"

# End-to-end address bar UI input test (simulated IME typing + Go button).
run_class "AddressBarInputUiTest"
if [ "${GITHUB_ACTIONS:-}" = "true" ] && [ "$SUITE" = "full" ]; then
  run_class "SafariUiTest" -e captureMotion true
  run_class "DownloadTest" -e captureDownloads true
else
  run_class "SafariUiTest"
  run_class "DownloadTest"
fi
run_class "ExternalViewIntentTest"

if [ "$SUITE" = "api29" ]; then
  run_method "PrivateIsolationTest#t03_normal_privateA_sameRound_privateB_isolationMatrix"
  run_class "PrivateLifecycleTest"
elif [ "$SUITE" = "ps16k" ] || [ "$SUITE" = "arm64_smoke" ]; then
  run_method "PrivateIsolationTest#t03_normal_privateA_sameRound_privateB_isolationMatrix"
  run_class "PrivateLifecycleTest"
else
  run_class "PrivateIsolationTest"
  run_class "PrivateLifecycleTest"
fi

# Round-2 targeted security regressions (A01-A07, A10, A11, A13, A14 + Janitor 10 safety cases).
run_class "M0Round2SecurityTest"

# Round-2 extended T03 storage channels (WebSQL, Service Worker, concurrent groups) and A14 real network boundaries.
run_class "StorageAndNetworkBoundaryTest"

if [ "$SUITE" = "full" ] || [ "$SUITE" = "ps16k" ]; then
  run_t04_kill_test
elif [ "$SUITE" = "api29" ]; then
  # On API 29 (no MULTI_PROFILE), T04 still verifies capability refusal + T01/T02 cold restore safety.
  run_class "TabRestoreAndRecoveryTest"
fi

# External real SIGKILL tests run LAST (they intentionally kill the app process and restart adbd).
# Failure in A08/A09 is fatal for the suite.
echo "=== Running external real process death tests (A08 main SIGKILL, A09 renderer SIGKILL) ==="
set +e
run_with_timeout 600 bash "$ROOT_DIR/scripts/run_external_death_tests.sh" 2>&1 | tee test-results/external-death-tests.log
EXT_RC=${PIPESTATUS[0]}
set -e
if [ "$EXT_RC" -ne 0 ]; then
  record_failure "External real process death tests (A08/A09) exit=$EXT_RC"
fi

mkdir -p test-results
python3 - "$SUITE" "$EXPECT_ABI" "$EXPECT_PAGE_SIZE" "$FAILURES_COUNT" <<'PY'
import json, sys, pathlib
suite, abi, page_size, failures = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
out = {
    "suite": suite,
    "expectAbi": abi,
    "expectPageSizeBytes": page_size,
    "failureCount": failures,
    "result": "PASS" if failures == 0 else "FAIL",
}
pathlib.Path("test-results/suite-summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
PY

if [ "$FAILURES_COUNT" -gt 0 ]; then
  echo "FAILED suites on SUITE=$SUITE ($FAILURES_COUNT failures):"
  printf "%b" "$FAILURE_SUMMARY"
  exit 1
fi

echo "All instrumented tests passed for SUITE=$SUITE"
