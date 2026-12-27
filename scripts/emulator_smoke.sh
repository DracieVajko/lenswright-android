#!/usr/bin/env bash
# emulator_smoke.sh <apk folder> <screenshot folder>
# Installs the app in the running emulator, opens every screen in both themes,
# starts the server and fails on any crash.
set -euo pipefail
APKS="$1"; OUT="$2"; PKG=eu.odysseus.diffusion; MAIN=eu.dracievajko.lenswright.MainActivity
mkdir -p "$OUT"
# Keep the states that make a fresh emulator flaky for later diagnosis.
dump_on_failure() {
  rc=$?
  if [ "$rc" -ne 0 ]; then
    adb exec-out screencap -p > "$OUT/failure.png" || true
    adb shell dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | tee "$OUT/focus.txt" || true
    adb logcat -d -t 3000 > "$OUT/logcat.txt" 2>/dev/null || true
    adb shell run-as "$PKG" cat files/console.jsonl > "$OUT/console.jsonl" 2>/dev/null || true
  fi
  exit "$rc"
}
trap dump_on_failure EXIT

adb install -r "$(find "$APKS" -name app-debug.apk)"
adb install -r "$(find "$APKS" -name app-debug-androidTest.apk)"
# Otherwise the permission question covers the app and the test cannot reach it.
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
# A freshly booted emulator can show crash/ANR dialogs or stay on the keyguard;
# either takes window focus from the app while it is still being drawn. Hide
# those dialogs, wake the screen, dismiss the keyguard and let the launcher
# settle before the first activity starts. Crashes and freezes of our own app
# are still caught: the end of this script reads them from the log.
adb shell settings put global hide_error_dialogs 1 || true
adb shell settings put secure anr_show_background 0 || true
adb shell svc power stayon true || true
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell input keyevent KEYCODE_HOME || true
for _ in $(seq 20); do
  if adb shell dumpsys window 2>/dev/null | grep -qi 'mCurrentFocus=.*Launcher'; then break; fi
  sleep 1
done
adb logcat -c

adb shell am instrument -w "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tee "$OUT/instrument.txt"
grep -q "^OK (" "$OUT/instrument.txt"

# Wait until the requested screen has really been drawn. A fixed sleep once
# saved the previous screen (Files) as screen 10 on a fresh emulator, because
# the Models page was still being built. Take frames until the picture differs
# from the previous screen and two frames in a row are identical (settled).
# Prints the hash of the saved picture; returns 1 when no new screen appeared.
settled_screen() {
  local out="$1" prev_screen="$2" prev="" cur="" n=0 tmp="$OUT/.frame.png"
  while [ "$n" -lt 24 ]; do
    adb exec-out screencap -p > "$tmp"
    cur="$(md5sum "$tmp" | cut -d' ' -f1)"
    if [ -n "$prev" ] && [ "$cur" != "$prev_screen" ] && [ "$cur" = "$prev" ]; then
      mv "$tmp" "$out"
      echo "$cur"
      return 0
    fi
    prev="$cur"
    n=$((n + 1))
    sleep 0.5
  done
  mv "$tmp" "$out" 2>/dev/null || true
  echo "$cur"
  return 1
}

for theme in no yes; do
  adb shell cmd uimode night "$theme" > /dev/null
  prev=""
  for screen in 0 1 2 3 4 5 6 7 8 9 10 11 12; do
    adb shell am start -W -n "$PKG/$MAIN" --ei screen "$screen" > /dev/null
    if ! shot="$(settled_screen "$OUT/night-$theme-$screen.png" "$prev")"; then
      # One retry: a cold first draw can outlast the wait on a fresh emulator.
      echo "screen $screen ($theme) did not draw in time, retrying" >&2
      adb shell am start -W -n "$PKG/$MAIN" --ei screen "$screen" > /dev/null
      shot="$(settled_screen "$OUT/night-$theme-$screen.png" "$prev")" || true
    fi
    prev="$shot"
  done
  # Every screen must really open: 13 different pictures.
  unique="$(md5sum "$OUT"/night-"$theme"-*.png | cut -d' ' -f1 | sort -u | wc -l)"
  if [ "$unique" -ne 13 ]; then
    echo "theme $theme: expected 13 different screens, got $unique" >&2
    md5sum "$OUT"/night-"$theme"-*.png | sort >&2
    exit 1
  fi
done

# start_server is accepted by debug builds only.
adb shell am start -W -n "$PKG/$MAIN" --ei screen 0 --ez start_server true > /dev/null
adb forward tcp:18101 tcp:8101
for _ in $(seq 30); do
  if curl -fsS http://127.0.0.1:18101/health -o "$OUT/health.json"; then break; fi
  sleep 1
done
cat "$OUT/health.json"
# A web page that points its own name at the phone must be refused.
test "$(curl -s -o /dev/null -w '%{http_code}' -H 'Host: evil.example' http://127.0.0.1:18101/v1/models)" = 403
sleep 1
adb exec-out screencap -p > "$OUT/server-running.png"

adb logcat -d -b crash > "$OUT/crash.txt"
if grep -q "$PKG\|lenswright" "$OUT/crash.txt"; then cat "$OUT/crash.txt"; exit 1; fi
adb logcat -d > "$OUT/logcat.txt"
if grep "ANR in $PKG" "$OUT/logcat.txt"; then exit 1; fi
