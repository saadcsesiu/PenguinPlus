#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

CANONICAL_APK="app/build/outputs/apk/debug/app-debug.apk"
CANONICAL_REPORT="app/build/outputs/apk/debug/build-identity.json"
STAGED_APK=".build-outputs/app-debug.apk"
APP_ID="com.aistudio.penguinplus.dwnldr"
MAIN_ACTIVITY="com.example.MainActivity"

CHECK_ONLY=false
FORCE_CLEAN=false
REINSTALL=false

for arg in "$@"; do
  case "$arg" in
    --check-only) CHECK_ONLY=true ;;
    --clean) FORCE_CLEAN=true ;;
    --reinstall) REINSTALL=true ;;
    *)
      echo "Unknown option: $arg" >&2
      echo "Usage: $0 [--check-only] [--clean] [--reinstall]" >&2
      exit 2
      ;;
  esac
done

echo "=== 1. Workspace Source Identity ==="
SOURCE_JSON="$(gradle :app:printSourceBuildIdentity -q)"
echo "$SOURCE_JSON"

extract_json_field() {
  python3 -c '
import json, sys
data = json.loads(sys.argv[1])
print(data.get(sys.argv[2], ""))
' "$1" "$2"
}

SRC_REV="$(extract_json_field "$SOURCE_JSON" "sourceRevision")"
SRC_BUILD_ID="$(extract_json_field "$SOURCE_JSON" "uniqueBuildId")"
SRC_VER_CODE="$(extract_json_field "$SOURCE_JSON" "versionCode")"

if [ "$CHECK_ONLY" = false ]; then
  echo ""
  echo "=== 2. Deterministic Build & APK Identity Verification ==="
  if [ "$FORCE_CLEAN" = true ]; then
    gradle :app:clean :app:assembleDebug :app:verifyDebugPreview --no-build-cache --console=plain
  else
    if ! gradle :app:assembleDebug :app:verifyDebugPreview --console=plain; then
      echo "WARNING: Incremental build or verification failed; retrying with clean rebuild fallback..."
      gradle :app:clean :app:assembleDebug :app:verifyDebugPreview --no-build-cache --console=plain
    fi
  fi
fi

if [ ! -f "$CANONICAL_APK" ]; then
  echo "ERROR: Canonical debug APK missing at $CANONICAL_APK" >&2
  exit 1
fi

APK_IDENTITY_JSON="$(python3 -c '
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "r") as zf:
    print(zf.read("assets/build_identity.json").decode("utf-8"))
' "$CANONICAL_APK")"

APK_REV="$(extract_json_field "$APK_IDENTITY_JSON" "sourceRevision")"
APK_BUILD_ID="$(extract_json_field "$APK_IDENTITY_JSON" "uniqueBuildId")"
APK_SHA256="$(sha256sum "$CANONICAL_APK" | awk '{print $1}')"

echo ""
echo "=== 3. Canonical vs Staged APK Identity ==="
echo "Canonical APK : $CANONICAL_APK (sha256=$APK_SHA256)"
echo "APK Build ID  : $APK_BUILD_ID"
echo "APK Revision  : $APK_REV"

if [ "$APK_REV" != "$SRC_REV" ] || [ "$APK_BUILD_ID" != "$SRC_BUILD_ID" ]; then
  echo "MISMATCH: Canonical APK ($APK_BUILD_ID / $APK_REV) does NOT match current source ($SRC_BUILD_ID / $SRC_REV)." >&2
  exit 1
fi

if [ -f "$STAGED_APK" ]; then
  STAGED_SHA256="$(sha256sum "$STAGED_APK" | awk '{print $1}')"
  if [ "$STAGED_SHA256" != "$APK_SHA256" ]; then
    echo "MISMATCH: Staged preview APK ($STAGED_APK) sha256=$STAGED_SHA256 differs from canonical APK sha256=$APK_SHA256." >&2
    exit 1
  fi
  echo "Staged APK    : $STAGED_APK (sha256 MATCHED)"
fi

echo ""
echo "=== 4. Emulator / Device Synchronization ==="
ADB_DEVICES="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')"
if [ -z "$ADB_DEVICES" ]; then
  echo "EMULATOR_STATUS=UNAVAILABLE_IN_CONTAINER"
  echo "No ADB device/emulator attached in this execution environment."
  echo "The verified canonical APK at $CANONICAL_APK matches the current source ($SRC_BUILD_ID)."
  exit 0
fi

for SERIAL in $ADB_DEVICES; do
  echo "Inspecting attached device: $SERIAL"
  INSTALLED_CODE="$(adb -s "$SERIAL" shell dumpsys package "$APP_ID" 2>/dev/null | awk -F= '/versionCode=/{print $2}' | awk '{print $1}' | head -n1 || true)"
  REMOTE_APK_PATH="$(adb -s "$SERIAL" shell pm path "$APP_ID" 2>/dev/null | sed 's/^package://' | tr -d '\r' | head -n1 || true)"
  REMOTE_SHA256=""
  if [ -n "$REMOTE_APK_PATH" ]; then
    REMOTE_SHA256="$(adb -s "$SERIAL" shell sha256sum "$REMOTE_APK_PATH" 2>/dev/null | awk '{print $1}' | tr -d '\r' || true)"
  fi

  echo "  Installed versionCode: ${INSTALLED_CODE:-NOT_INSTALLED}"
  echo "  Installed APK sha256 : ${REMOTE_SHA256:-UNREADABLE}"

  if [ "$CHECK_ONLY" = true ]; then
    if [ "$INSTALLED_CODE" != "$SRC_VER_CODE" ] || { [ -n "$REMOTE_SHA256" ] && [ "$REMOTE_SHA256" != "$APK_SHA256" ]; }; then
      echo "  MISMATCH: Device $SERIAL is running a stale or missing APK!" >&2
      exit 1
    fi
  else
    if [ "$REINSTALL" = true ] || [ "$INSTALLED_CODE" != "$SRC_VER_CODE" ] || [ "$REMOTE_SHA256" != "$APK_SHA256" ]; then
      echo "  Installing latest verified APK to $SERIAL (preserving user data)..."
      adb -s "$SERIAL" install -r -d "$CANONICAL_APK"
      adb -s "$SERIAL" shell am start -n "$APP_ID/$MAIN_ACTIVITY"
      VERIFY_SHA256="$(adb -s "$SERIAL" shell pm path "$APP_ID" 2>/dev/null | sed 's/^package://' | tr -d '\r' | head -n1 | xargs -I{} adb -s "$SERIAL" shell sha256sum "{}" 2>/dev/null | awk '{print $1}' | tr -d '\r' || true)"
      if [ -n "$VERIFY_SHA256" ] && [ "$VERIFY_SHA256" != "$APK_SHA256" ]; then
        echo "  ERROR: Installed APK sha256 ($VERIFY_SHA256) still does not match canonical APK ($APK_SHA256)!" >&2
        exit 1
      fi
      echo "  Device $SERIAL verified with latest build $APK_BUILD_ID."
    else
      echo "  Device $SERIAL already matches latest build $APK_BUILD_ID."
    fi
  fi
done
