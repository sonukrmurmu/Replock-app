#!/usr/bin/env bash
# One-command RepLock update: build the signed release APK with the EXISTING key,
# install it in place (keeps data, Device Owner and permissions), then verify.
#
# Usage: ./push-update.sh
# Passwords: taken from keystore.properties or REPLOCK_STORE_PASSWORD / REPLOCK_KEY_PASSWORD;
# otherwise asked for here (hidden input, never saved).
set -euo pipefail
cd "$(dirname "$0")"

PKG="com.sonukrmurmu.app"
ADMIN="$PKG/com.replock.app.service.RepLockDeviceAdminReceiver"
APK="app/build/outputs/apk/release/app-release.apk"
EXPECTED_CERT="0782b33734a328dcba619bcbfc82fb2fa4b0cf52a0df5acb3ce34aa6818e5df0"
APKSIGNER="$(ls -d "$HOME"/Android/Sdk/build-tools/*/ | sort -V | tail -1)apksigner"

if [[ ! -f keystore.properties && -z "${REPLOCK_STORE_PASSWORD:-}" ]]; then
  read -r -s -p "Keystore password: " REPLOCK_STORE_PASSWORD; echo
  read -r -s -p "Key password (Enter = same): " REPLOCK_KEY_PASSWORD; echo
  export REPLOCK_STORE_PASSWORD
  export REPLOCK_KEY_PASSWORD="${REPLOCK_KEY_PASSWORD:-$REPLOCK_STORE_PASSWORD}"
fi

echo "==> Building signed release"
./gradlew assembleRelease --console=plain -q
[[ -f "$APK" ]] || { echo "FAIL: $APK not found (signing not configured?)"; exit 1; }

CERT="$("$APKSIGNER" verify --print-certs "$APK" 2>/dev/null | grep -m1 'SHA-256' | awk '{print $NF}')"
if [[ "$CERT" != "$EXPECTED_CERT" ]]; then
  echo "FAIL: APK signed with $CERT, expected $EXPECTED_CERT. Not installing."
  exit 1
fi
echo "    signature OK"

echo "==> Installing in place"
adb get-state >/dev/null
adb install -r "$APK"

echo "==> Triggering policy sync (launch RepLock)"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
sleep 4

echo "==> Verifying"
FAILS=0
report() { if [[ "$1" == ok ]]; then echo "PASS  $2"; else echo "FAIL  $2"; FAILS=$((FAILS+1)); fi; }

DP="$(adb shell dumpsys device_policy)"
PKGDUMP="$(adb shell dumpsys package "$PKG")"
USERDUMP="$(adb shell dumpsys user)"
EFFECTIVE="$(echo "$USERDUMP" | sed -n '/Effective restrictions:/,/Can have profile/p')"

echo "$DP" | grep -A3 "Device Owner:" | grep -q "package=$PKG" && report ok "Device Owner active" || report no "Device Owner active"
FLAGS="$(echo "$PKGDUMP" | grep -m1 pkgFlags)"
[[ "$FLAGS" != *TEST_ONLY* && "$FLAGS" != *DEBUGGABLE* ]] && report ok "Release flags clean" || report no "Release flags: $FLAGS"
echo "$PKGDUMP" | grep -q "WRITE_SECURE_SETTINGS: granted=true" && report ok "WRITE_SECURE_SETTINGS granted" || report no "WRITE_SECURE_SETTINGS granted"
adb shell appops get "$PKG" GET_USAGE_STATS | grep -q allow && report ok "GET_USAGE_STATS allowed" || report no "GET_USAGE_STATS allowed"
adb shell dumpsys deviceidle whitelist | grep -q "$PKG" && report ok "Battery whitelist" || report no "Battery whitelist"
echo "$EFFECTIVE" | grep -q no_config_date_time && report ok "Date & time locked" || report no "Date & time locked"
echo "$EFFECTIVE" | grep -q no_add_user && report ok "Add user blocked" || report no "Add user blocked"
echo "$EFFECTIVE" | grep -q no_safe_boot && report no "Safe Mode must stay open" || report ok "Safe Mode open"
echo "$EFFECTIVE" | grep -q no_debugging_features && report no "Debugging must stay allowed" || report ok "Debugging allowed"
echo "$DP" | grep -A4 userControlDisabledPackages | grep -q "$PKG" && report ok "Force stop / clear data blocked" || report no "Force stop / clear data blocked"
[[ "$(adb shell settings get global auto_time | tr -d '\r')" == 1 ]] && report ok "Automatic time on" || report no "Automatic time on"

echo
[[ $FAILS -eq 0 ]] && echo "All checks passed." || echo "$FAILS check(s) failed."
