#!/usr/bin/env bash
# M0 Round-2 A08 / A09 external REAL process death tests.
# Invoked AFTER all normal instrumented suites complete.
# Both kills are executed from THIS EXTERNAL SHELL via `kill -9` (never by calling an
# in-app helper API), and verified with /proc existence, PID/process-name identity,
# pre/post WebView directory inventories and ownership-ledger state transitions.
set -euo pipefail

# On Windows Git Bash (MSYS2), prevent automatic path mangling of POSIX device paths like
# /sdcard/... into C:/Program Files/Git/sdcard/... when invoking native adb.exe.
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) export MSYS2_ARG_CONV_EXCL="*" ;;
esac

ROOT_DIR="${GITHUB_WORKSPACE:-$PWD}"
cd "$ROOT_DIR"
mkdir -p test-results/device-info

ADB_BIN="${ADB:-adb}"
BASE="dev.m0browser.test"
RUNNER_MAIN="$BASE/dev.m0browser.test.Round2RealDeathRunner"
# Reports are written by the target app process (Round2ProcessDeathTest.reportDir() uses targetContext
# = dev.m0browser), NOT the instrumentation APK package (dev.m0browser.test). Keeping both sides on the
# exact same directory is essential — previously they mismatched and phase 1 timed out after 90s.
DEVICE_REPORTS="/sdcard/Android/data/dev.m0browser/files/m0-reports"
EVIDENCE_DIR="test-results/external-death-evidence"
mkdir -p "$EVIDENCE_DIR"

cleanup_external() {
  adb_cmd shell am force-stop dev.m0browser.test >/dev/null 2>&1 || true
  adb_cmd shell am force-stop dev.m0browser >/dev/null 2>&1 || true
}
trap cleanup_external EXIT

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

echo "=== Ensuring root adbd for external kill -9 (BEFORE starting instrumentation) ==="
adb_cmd root > "$EVIDENCE_DIR/adb-root.txt" 2>&1 || true
adb_cmd wait-for-device
for _ in $(seq 1 60); do
  b="$(adb_cmd shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  id="$(adb_cmd shell id 2>/dev/null | tr -d '\r' || true)"
  if [ "$b" = "1" ] && echo "$id" | grep -q "uid=0(root)"; then
    break
  fi
  sleep 1
done
id_out="$(adb_cmd shell id | tr -d '\r')"
echo "External shell identity: $id_out" | tee "$EVIDENCE_DIR/shell-identity.txt"
if ! echo "$id_out" | grep -q "uid=0(root)"; then
  echo "ERROR: external shell could not obtain root (required to send SIGKILL to isolated WebView renderer processes)." >&2
  exit 1
fi

rm -f test-results/r2-main-phase1.log test-results/r2-main-phase2.log test-results/r2-renderer-hold.log

# ---------------------------------------------------------------------------
# A08: Real host process external SIGKILL + cold-start recovery
# ---------------------------------------------------------------------------
echo "=== A08: External SIGKILL of main process ==="
adb_cmd shell am force-stop dev.m0browser || true
adb_cmd shell am force-stop dev.m0browser.test || true
adb_cmd shell rm -f "$DEVICE_REPORTS/round2_main_kill_phase1.json" \
  "$DEVICE_REPORTS/round2_main_kill_phase2_result.json" || true
"$ADB_BIN" logcat -c || true
sleep 2

set +e
run_with_timeout 150 "$ADB_BIN" shell am instrument -w -e phase 1 "$RUNNER_MAIN" \
  > test-results/r2-main-phase1.log 2>&1 &
P1_INSTR_PID=$!
set -e

P1_JSON=""
for _ in $(seq 1 120); do
  P1_JSON="$(adb_cmd shell cat "$DEVICE_REPORTS/round2_main_kill_phase1.json" 2>/dev/null | tr -d '\r' || true)"
  if echo "$P1_JSON" | python3 -c 'import sys,json
try:
    d=json.load(sys.stdin); sys.exit(0 if d.get("readyForExternalKill") else 1)
except Exception:
    sys.exit(1)' 2>/dev/null; then
    break
  fi
  if ! kill -0 "$P1_INSTR_PID" 2>/dev/null; then
    echo "Phase 1 instrument exited before becoming ready:"
    cat test-results/r2-main-phase1.log
    exit 1
  fi
  sleep 1
done
echo "$P1_JSON" > "$EVIDENCE_DIR/phase1-device-report.json"

TARGET_PID="$(echo "$P1_JSON" | python3 -c 'import sys,json; print(json.load(sys.stdin)["pid"])')"
PROC_NAME="$(echo "$P1_JSON" | python3 -c 'import sys,json; print(json.load(sys.stdin)["processName"])')"
CMDLINE_BEFORE="$(adb_cmd shell "tr '\0' ' ' < /proc/$TARGET_PID/cmdline" | tr -d '\r' || true)"
PS_BEFORE="$(adb_cmd shell "ps -p $TARGET_PID -o PID,PPID,USER,NAME,ARGS" | tr -d '\r' || true)"
DIRS_BEFORE="$(adb_cmd shell "ls -1 /data/data/dev.m0browser/app_webview 2>/dev/null" | tr -d '\r' || true)"
echo "$CMDLINE_BEFORE" > "$EVIDENCE_DIR/main-cmdline-before.txt"
echo "$PS_BEFORE" > "$EVIDENCE_DIR/main-ps-before.txt"
echo "$DIRS_BEFORE" > "$EVIDENCE_DIR/main-webview-dirs-before.txt"

echo "Sending external SIGKILL to main PID=$TARGET_PID processName=$PROC_NAME cmdline=$CMDLINE_BEFORE"
adb_cmd shell kill -9 "$TARGET_PID"
sleep 2
kill "$P1_INSTR_PID" 2>/dev/null || true
wait "$P1_INSTR_PID" 2>/dev/null || true

OLD_PROC_PRESENT="false"
for _ in $(seq 1 20); do
  if adb_cmd shell "test -d /proc/$TARGET_PID"; then
    sleep 0.5
  else
    OLD_PROC_PRESENT="false"
    break
  fi
  OLD_PROC_PRESENT="true"
done
PIDOF_AFTER="$(adb_cmd shell pidof dev.m0browser | tr -d '\r' || true)"
DIRS_AFTER_KILL="$(adb_cmd shell "ls -1 /data/data/dev.m0browser/app_webview 2>/dev/null" | tr -d '\r' || true)"
echo "$DIRS_AFTER_KILL" > "$EVIDENCE_DIR/main-webview-dirs-after-kill.txt"
"$ADB_BIN" logcat -d -t 3000 | grep -E "am_proc_died|$TARGET_PID" > "$EVIDENCE_DIR/main-kill-logcat.txt" || true

python3 - "$TARGET_PID" "$PROC_NAME" "$CMDLINE_BEFORE" "$OLD_PROC_PRESENT" "$PIDOF_AFTER" <<'PY'
import json, sys, datetime, pathlib
pid, pname, cmdline, still_present, pidof_after = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]
ev = {
    "test": "A08_external_main_process_sigkill",
    "timestampUtc": datetime.datetime.utcnow().isoformat() + "Z",
    "killedFromExternalShell": True,
    "killSignal": "SIGKILL (kill -9 from external root shell)",
    "targetPid": int(pid),
    "processName": pname,
    "cmdlineBeforeKill": cmdline,
    "procDirStillPresentAfterKill": still_present == "true",
    "pidofDevM0BrowserAfterKill": pidof_after.strip(),
}
pathlib.Path("test-results/external-death-evidence/a08-external-kill.json").write_text(
    json.dumps(ev, indent=2), encoding="utf-8"
)
if ev["procDirStillPresentAfterKill"]:
    raise SystemExit(f"FAIL: /proc/{pid} still exists after external kill -9")
PY

set +e
run_with_timeout 240 "$ADB_BIN" shell am instrument -w -e phase 2 "$RUNNER_MAIN" \
  2>&1 | tee test-results/r2-main-phase2.log
P2_RC=${PIPESTATUS[0]}
set -e
"$ADB_BIN" pull "$DEVICE_REPORTS/round2_main_kill_phase1.json" test-results/device-info/round2_main_kill_phase1.json >/dev/null 2>&1 || true
"$ADB_BIN" pull "$DEVICE_REPORTS/round2_main_kill_phase2_result.json" test-results/device-info/round2_main_kill_phase2_result.json >/dev/null 2>&1 || true
if [ "$P2_RC" -ne 0 ] || ! grep -q "OK (round2_external_sigkill_phase2_verified)" test-results/r2-main-phase2.log; then
  echo "FAILED A08 phase 2 (exit=$P2_RC)"
  exit 1
fi
echo "A08 external SIGKILL + cold start PASS"

# ---------------------------------------------------------------------------
# A09: Real WebView renderer process external SIGKILL (host process must survive)
# ---------------------------------------------------------------------------
echo "=== A09: External SIGKILL of WebView renderer process (host must survive) ==="
adb_cmd shell am force-stop dev.m0browser || true
adb_cmd shell am force-stop dev.m0browser.test || true
adb_cmd shell rm -f "$DEVICE_REPORTS/round2_renderer_kill_prep.json" \
  "$DEVICE_REPORTS/round2_renderer_kill_result.json" \
  "$DEVICE_REPORTS/round2_renderer_live_verify_result.json" || true
"$ADB_BIN" logcat -c || true
sleep 2

set +e
run_with_timeout 120 "$ADB_BIN" shell am instrument -w -e phase renderer_hold "$RUNNER_MAIN" \
  > test-results/r2-renderer-hold.log 2>&1 &
R_HOLD_PID=$!
set -e

PREP_JSON=""
for _ in $(seq 1 90); do
  PREP_JSON="$(adb_cmd shell cat "$DEVICE_REPORTS/round2_renderer_kill_prep.json" 2>/dev/null | tr -d '\r' || true)"
  if echo "$PREP_JSON" | python3 -c 'import sys,json
try:
    d=json.load(sys.stdin); sys.exit(0 if d.get("windowReady") else 1)
except Exception:
    sys.exit(1)' 2>/dev/null; then
    break
  fi
  if ! kill -0 "$R_HOLD_PID" 2>/dev/null; then
    echo "Renderer hold instrument exited before ready:"
    cat test-results/r2-renderer-hold.log
    exit 1
  fi
  sleep 1
done
echo "$PREP_JSON" > "$EVIDENCE_DIR/renderer-prep.json"
HOST_PID="$(echo "$PREP_JSON" | python3 -c 'import sys,json; print(json.load(sys.stdin)["hostPid"])')"

# Let renderer spawn & warm up; identify renderer processes belonging to dev.m0browser ONLY.
sleep 3
"$ADB_BIN" logcat -d -t 8000 > "$EVIDENCE_DIR/renderer-logcat-before.txt" || true
RENDERER_PIDS="$(python3 - "$HOST_PID" "$EVIDENCE_DIR/renderer-prep.json" <<'PY'
import os, re, sys, subprocess
import json as _json
host_pid = sys.argv[1].strip()
txt = open("test-results/external-death-evidence/renderer-logcat-before.txt", encoding="utf-8", errors="replace").read()
pids = set()
# 1. Primary source: ActivityManager.getRunningAppProcesses() recorded by the host itself in prep JSON.
try:
    prep = _json.load(open(sys.argv[2], encoding="utf-8"))
    for pid in prep.get("rendererPidsFromActivityManager", []) or []:
        pids.add(str(int(pid)))
except Exception as e:
    print(f"Warning reading prep rendererPidsFromActivityManager: {e}", file=sys.stderr)
# 2. Supplement with logcat Start proc lines for services bound by dev.m0browser.
for m in re.finditer(r"Start proc (\d+):[^\s]*sandboxed_process[^\s]*\s+for\s+\{dev\.m0browser/", txt):
    pids.add(m.group(1))

adb = os.environ.get("ADB", "adb")
alive = []
for p in sorted(pids, key=int):
    if p == host_pid:
        continue
    # Cross-check /proc/<pid>/cmdline confirms a sandboxed renderer AND is currently alive.
    r = subprocess.run(
        [adb, "shell", f"tr '\\0' ' ' < /proc/{p}/cmdline 2>/dev/null"],
        capture_output=True, text=True, timeout=15,
    )
    cmd = r.stdout.strip()
    if r.returncode == 0 and "sandboxed_process" in cmd:
        print(f"Verified renderer candidate pid={p} cmdline={cmd}", file=sys.stderr)
        alive.append(p)
print(" ".join(alive))
PY
)"
echo "Host PID=$HOST_PID, identified dev.m0browser renderer PIDs: ${RENDERER_PIDS:-NONE}"
if [ -z "$RENDERER_PIDS" ]; then
  echo "ERROR: No live dev.m0browser sandboxed_process found in logcat to kill" >&2
  kill "$R_HOLD_PID" 2>/dev/null || true
  exit 1
fi

RENDERER_PS_BEFORE="$(adb_cmd shell "ps -o PID,PPID,USER,NAME -p $(echo $RENDERER_PIDS | tr ' ' ',')" | tr -d '\r' || true)"
DIRS_BEFORE_RKILL="$(adb_cmd shell "ls -1 /data/data/dev.m0browser/app_webview 2>/dev/null" | tr -d '\r' || true)"
echo "$RENDERER_PS_BEFORE" > "$EVIDENCE_DIR/renderer-ps-before.txt"
echo "$DIRS_BEFORE_RKILL" > "$EVIDENCE_DIR/renderer-webview-dirs-before.txt"

echo "Sending external SIGKILL to renderer PIDs: $RENDERER_PIDS (host $HOST_PID is NOT killed)"
adb_cmd shell kill -9 $RENDERER_PIDS
sleep 4

HOST_STILL_ALIVE="false"
if adb_cmd shell "test -d /proc/$HOST_PID"; then
  HOST_STILL_ALIVE="true"
fi

python3 - "$HOST_PID" "$HOST_STILL_ALIVE" $RENDERER_PIDS <<'PY'
import json, sys, datetime, pathlib, subprocess, os
host_pid = sys.argv[1]
host_alive = sys.argv[2] == "true"
r_pids = [int(x) for x in sys.argv[3:]]
dead_verified = []
still_alive = []
for p in r_pids:
    # kill -0 fails (or process absent / zombie) once killed.
    r = subprocess.run([os.environ.get("ADB", "adb"), "shell", f"test -d /proc/{p}"], capture_output=True)
    if r.returncode != 0:
        dead_verified.append(p)
    else:
        still_alive.append(p)

ev = {
    "externalVerdict": "PASS" if (host_alive and len(dead_verified) >= 1 and not still_alive) else "FAIL",
    "test": "A09_external_renderer_process_sigkill",
    "timestampUtc": datetime.datetime.utcnow().isoformat() + "Z",
    "killedFromExternalShell": True,
    "killSignal": "SIGKILL (kill -9 from external root shell)",
    "hostPid": int(host_pid),
    "hostPidUnchanged": host_alive,
    "killedRendererPids": r_pids,
    "killedRendererCount": len(dead_verified),
    "rendererPidsStillInProc": still_alive,
}
pathlib.Path("test-results/external-death-evidence/a09-external-kill.json").write_text(
    json.dumps(ev, indent=2), encoding="utf-8"
)
pathlib.Path("test-results/external-death-evidence/round2_renderer_kill_result.json").write_text(
    json.dumps(ev, indent=2), encoding="utf-8"
)
if ev["externalVerdict"] != "PASS":
    print("FAIL A09 external kill verification:", json.dumps(ev), file=sys.stderr)
    sys.exit(1)
PY

adb_cmd push test-results/external-death-evidence/round2_renderer_kill_result.json \
  "$DEVICE_REPORTS/round2_renderer_kill_result.json"
APP_UID="$(adb_cmd shell "stat -c %u /data/data/dev.m0browser" | tr -d '\r' || true)"
if [[ "$APP_UID" =~ ^[0-9]+$ ]]; then
  # Must be owned by the TARGET app (dev.m0browser), not the test package: App process reads this file.
  adb_cmd shell "chown $APP_UID:$APP_UID $DEVICE_REPORTS $DEVICE_REPORTS/round2_renderer_kill_result.json" || true
fi
adb_cmd shell "chmod 0775 $DEVICE_REPORTS" || true
adb_cmd shell "restorecon -R $DEVICE_REPORTS" >/dev/null 2>&1 || true
adb_cmd shell "chmod 0666 $DEVICE_REPORTS/round2_renderer_kill_result.json" || true

set +e
for _ in $(seq 1 60); do
  if ! kill -0 "$R_HOLD_PID" 2>/dev/null; then break; fi
  sleep 1
done
wait "$R_HOLD_PID"
R_HOLD_RC=$?
set -e
cat test-results/r2-renderer-hold.log
"$ADB_BIN" pull "$DEVICE_REPORTS/round2_renderer_live_verify_result.json" \
  test-results/device-info/round2_renderer_live_verify_result.json >/dev/null 2>&1 || true

if [ "$R_HOLD_RC" -ne 0 ] || ! grep -q "OK (round2_renderer_kill_isolated_from_host)" test-results/r2-renderer-hold.log; then
  echo "FAILED A09 in-host live verification after external renderer SIGKILL (exit=$R_HOLD_RC)" >&2
  exit 1
fi
echo "A09 external renderer SIGKILL isolated from host PASS"
