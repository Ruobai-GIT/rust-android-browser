#!/usr/bin/env bash
# Executable manual/on-device acceptance harness for ARM64 (and ARM64 16 KB page-size) devices.
#
# Usage (with an ARM64 device connected via USB debugging):
#   # 1) ARM64 device, 4KB page size:
#   SUITE=full EXPECT_PAGE_SIZE=4096 bash scripts/verify_arm64_device.sh
#   # 2) ARM64 16KB page-size device (must actually report getconf PAGE_SIZE = 16384):
#   SUITE=ps16k EXPECT_PAGE_SIZE=16384 bash scripts/verify_arm64_device.sh
#
# Inputs:
#   APP_APK  - optional explicit path to android-app-release.apk
#   TEST_APK - optional explicit path to android-app-release-androidTest.apk
#   SUITE    - full | ps16k (default: full)
#
# Safety rules:
#   - Refuses to run when ro.product.cpu.abi is not arm64-v8a (never passes off x86_64 as ARM64).
#   - When EXPECT_PAGE_SIZE=16384 is requested, refuses to pass unless getconf PAGE_SIZE == 16384
#     and dumpsys package dev.m0browser reports pageSizeCompat=0.
set -euo pipefail

# Prevent MSYS2/Git Bash on Windows from rewriting POSIX device paths (e.g. /sdcard/...) into
# local Windows paths when invoking native adb.exe.
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) export MSYS2_ARG_CONV_EXCL="*" ;;
esac

ROOT_DIR="${GITHUB_WORKSPACE:-$PWD}"
cd "$ROOT_DIR"

ADB_BIN="${ADB:-adb}"
SUITE="${SUITE:-full}"
EXPECT_ABI="arm64-v8a"
EXPECT_PAGE_SIZE="${EXPECT_PAGE_SIZE:-4096}"
OUT_DIR="${OUT_DIR:-arm64-device-verification-$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT_DIR/apks"

echo "=== [1/6] Checking connected device ==="
"$ADB_BIN" devices -l | tee "$OUT_DIR/adb-devices.txt"
if ! "$ADB_BIN" get-state >/dev/null 2>&1; then
  echo "ERROR: no authorized Android device connected via adb." >&2
  exit 2
fi

ABI="$("$ADB_BIN" shell getprop ro.product.cpu.abi | tr -d '\r')"
PAGE_SIZE="$("$ADB_BIN" shell getconf PAGE_SIZE | tr -d '\r')"
SDK="$("$ADB_BIN" shell getprop ro.build.version.sdk | tr -d '\r')"
MODEL="$("$ADB_BIN" shell getprop ro.product.model | tr -d '\r')"
FINGERPRINT="$("$ADB_BIN" shell getprop ro.build.fingerprint | tr -d '\r')"

cat > "$OUT_DIR/device-info.json" <<EOF
{
  "abi": "$ABI",
  "pageSizeBytes": $PAGE_SIZE,
  "sdk": "$SDK",
  "model": "$MODEL",
  "fingerprint": "$FINGERPRINT"
}
EOF

if [ "$ABI" != "arm64-v8a" ]; then
  echo "ERROR: connected device ABI is '$ABI', not arm64-v8a. Refusing to substitute another architecture." >&2
  exit 3
fi
if [ "$EXPECT_PAGE_SIZE" = "16384" ] && [ "$PAGE_SIZE" != "16384" ]; then
  echo "ERROR: EXPECT_PAGE_SIZE=16384 requested, but device PAGE_SIZE is $PAGE_SIZE. Refusing to claim 16 KB verification." >&2
  exit 4
fi

echo "=== [2/6] Locating Release APK and Release AndroidTest APK ==="
if [ -z "${APP_APK:-}" ]; then
  APP_APK=$(find . -path '*/outputs/apk/release/android-app-release.apk' -type f | head -n 1 || true)
fi
if [ -z "${TEST_APK:-}" ]; then
  TEST_APK=$(find . -path '*/outputs/apk/androidTest/release/android-app-release-androidTest.apk' -type f | head -n 1 || true)
fi
if [ -z "${APP_APK:-}" ] || [ ! -f "${APP_APK:-}" ] || [ -z "${TEST_APK:-}" ] || [ ! -f "${TEST_APK:-}" ]; then
  echo "ERROR: APKs not found locally." >&2
  echo "Build them with:" >&2
  echo "  ./gradlew :android-app:assembleRelease :android-app:assembleReleaseAndroidTest" >&2
  echo "Or download m0-apks artifact from CI and set APP_APK=... TEST_APK=... environment variables." >&2
  exit 5
fi
echo "APP_APK=$APP_APK"
echo "TEST_APK=$TEST_APK"
cp "$APP_APK" "$OUT_DIR/apks/android-app-release.apk"
cp "$TEST_APK" "$OUT_DIR/apks/android-app-release-androidTest.apk"

echo "=== [3/6] Static ELF / ZIP 16KB / ABI / DT_NEEDED verification on host ==="
python3 scripts/check_alignment.py \
  --apk "$APP_APK" \
  --report "$OUT_DIR/alignment-release.json"

echo "=== [4/6] Installing APKs on ARM64 device ==="
"$ADB_BIN" install -r "$APP_APK"
"$ADB_BIN" install -r -t "$TEST_APK"

echo "=== [5/6] Checking native library load, page size, pageSizeCompat, isolation, network ==="
set +e
SUITE="$SUITE" EXPECT_ABI="$EXPECT_ABI" EXPECT_PAGE_SIZE="$EXPECT_PAGE_SIZE" \
  APP_APK="$ROOT_DIR/$OUT_DIR/apks/android-app-release.apk" \
  TEST_APK="$ROOT_DIR/$OUT_DIR/apks/android-app-release-androidTest.apk" \
  bash scripts/run_emulator_suite.sh 2>&1 | tee "$OUT_DIR/device-suite.log"
SUITE_RC=${PIPESTATUS[0]}
set -e

echo "=== [6/6] Archiving logs, dropbox and tombstones ==="
"$ADB_BIN" shell dumpsys package dev.m0browser > "$OUT_DIR/package-dump.txt" 2>/dev/null || true
"$ADB_BIN" shell dumpsys dropbox --print data_app_crash data_app_anr > "$OUT_DIR/dropbox.txt" 2>/dev/null || true
"$ADB_BIN" logcat -d -t 20000 > "$OUT_DIR/logcat-final.txt" 2>/dev/null || true
cp -r test-results "$OUT_DIR/test-results" 2>/dev/null || true

if [ "$SUITE_RC" -eq 0 ]; then
  echo "ARM64 device acceptance ($SUITE, pageSize=$PAGE_SIZE) PASSED. Evidence in $OUT_DIR"
  exit 0
else
  echo "ARM64 device acceptance FAILED (exit=$SUITE_RC). Inspect $OUT_DIR" >&2
  exit "$SUITE_RC"
fi
