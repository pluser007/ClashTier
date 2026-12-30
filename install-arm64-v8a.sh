#!/usr/bin/env bash
# ClashTier arm64-v8a one-click install script
#
# Usage:
#   ./install-arm64-v8a.sh                 # install and launch
#   ./install-arm64-v8a.sh -s <serial>     # select target when multiple devices are connected
#   ./install-arm64-v8a.sh -u              # uninstall the old package first (for signature conflicts)
#   ./install-arm64-v8a.sh -n              # install only, do not launch
#   ./install-arm64-v8a.sh -l              # list adb devices only
#
# Environment variables: ADB=/path/to/adb  APK=/path/to/file.apk  SKIP_ABI_CHECK=1
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK="${APK:-$SCRIPT_DIR/dist/ClashTier-1.0.1-release-arm64-v8a.apk}"
PKG="io.clashtier.app"
ACTIVITY="$PKG/.MainActivity"

SERIAL="${ANDROID_SERIAL:-}"
DO_UNINSTALL=0
DO_LAUNCH=1
LIST_ONLY=0

if [ -t 1 ]; then
  C_BLUE=$'\033[1;34m'; C_YELLOW=$'\033[1;33m'; C_RED=$'\033[1;31m'; C_RESET=$'\033[0m'
else
  C_BLUE=''; C_YELLOW=''; C_RED=''; C_RESET=''
fi
info() { printf '%s[ClashTier]%s %s\n' "$C_BLUE" "$C_RESET" "$*"; }
warn() { printf '%s[WARN]%s %s\n' "$C_YELLOW" "$C_RESET" "$*" >&2; }
die()  { printf '%s[ERROR]%s %s\n' "$C_RED" "$C_RESET" "$*" >&2; exit 1; }

usage() {
  awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"
}

while [ $# -gt 0 ]; do
  case "$1" in
    -s|--serial)
      [ $# -ge 2 ] || die "-s requires a device serial"
      SERIAL="$2"; shift 2 ;;
    -u|--uninstall) DO_UNINSTALL=1; shift ;;
    -n|--no-launch) DO_LAUNCH=0; shift ;;
    -l|--list)      LIST_ONLY=1; shift ;;
    -h|--help)      usage; exit 0 ;;
    *) die "Unknown option: $1 (use -h for help)" ;;
  esac
done

find_adb() {
  if [ -n "${ADB:-}" ] && [ -x "${ADB}" ]; then printf '%s\n' "$ADB"; return 0; fi
  local c
  for c in \
    "${ANDROID_HOME:+$ANDROID_HOME/platform-tools/adb}" \
    "${ANDROID_SDK_ROOT:+$ANDROID_SDK_ROOT/platform-tools/adb}" \
    "$HOME/Android/Sdk/platform-tools/adb" \
    "$(command -v adb 2>/dev/null || true)"; do
    if [ -n "$c" ] && [ -x "$c" ]; then printf '%s\n' "$c"; return 0; fi
  done
  return 1
}

ADB_BIN="${ADB:-$(find_adb || true)}"
if [ -z "$ADB_BIN" ] || [ ! -x "$ADB_BIN" ]; then
  die "adb not found. Install Android SDK platform-tools, or set ADB=/path/to/adb."
fi

DEV_OUT="$("$ADB_BIN" devices 2>/dev/null | tr -d '\r' || true)"

if [ "$LIST_ONLY" = 1 ]; then
  printf '%s\n' "$DEV_OUT"
  exit 0
fi

# ---- Select and check device ----
if [ -n "$SERIAL" ]; then
  STATE="$(printf '%s\n' "$DEV_OUT" | awk -v s="$SERIAL" '$1==s {print $2; exit}')"
  if [ -z "$STATE" ]; then
    printf '%s\n' "$DEV_OUT" >&2
    die "Device with serial $SERIAL not found (use -l to list connected devices)."
  fi
else
  READY_STR="$(printf '%s\n' "$DEV_OUT" | awk 'NR>1 && NF>=2 && $2=="device" {print $1}')"
  READY=()
  while IFS= read -r line; do
    [ -n "$line" ] && READY+=("$line")
  done <<<"$READY_STR"
  if [ "${#READY[@]}" -eq 0 ]; then
    printf '%s\n' "$DEV_OUT" >&2
    STATES="$(printf '%s\n' "$DEV_OUT" | awk 'NR>1 && NF>=2 {printf "%s(%s) ", $1, $2}')"
    if printf '%s\n' "$DEV_OUT" | grep -q 'unauthorized'; then
      die "Device unauthorized: unlock the phone, accept the 'Allow USB debugging?' prompt, then retry."
    elif printf '%s\n' "$DEV_OUT" | grep -q 'offline'; then
      die "Device offline: reconnect the USB cable, or run '$ADB_BIN kill-server' and retry."
    elif [ -n "$STATES" ]; then
      die "No ready device, current states: $STATES"
    else
      die "adb found no devices. Check: 1) USB debugging enabled; 2) data-capable cable; 3) debug prompt accepted; 4) USB access permission ('$ADB_BIN kill-server' may help)."
    fi
  elif [ "${#READY[@]}" -gt 1 ]; then
    die "Multiple devices found: ${READY[*]}. Use -s <serial> or set ANDROID_SERIAL."
  else
    SERIAL="${READY[0]}"
  fi
fi

ADB=("$ADB_BIN" -s "$SERIAL")

IFS='|' read -r MODEL ANDROID_REL SDK ABI_LIST <<<"$("$ADB_BIN" -s "$SERIAL" shell 'echo "$(getprop ro.product.model)|$(getprop ro.build.version.release)|$(getprop ro.build.version.sdk)|$(getprop ro.product.cpu.abilist)"' 2>/dev/null | tr -d '\r')"
[ -n "${SDK:-}" ] && [ "$SDK" -lt 26 ] 2>/dev/null && die "Device Android API $SDK is too low; ClashTier requires Android 8.0 (API 26)+."
info "Target: ${MODEL:-unknown} (Android ${ANDROID_REL:-?} / API ${SDK:-?}, ABI: ${ABI_LIST:-?}, serial $SERIAL)"

case ",${ABI_LIST}," in
  *,arm64-v8a,*) ;;
  *)
    if [ "${SKIP_ABI_CHECK:-0}" = 1 ]; then
      warn "Device ABI list does not include arm64-v8a (${ABI_LIST:-empty}), continuing due to SKIP_ABI_CHECK=1."
    else
      die "Device is not 64-bit ARM (arm64-v8a); cannot install the V8A package (ABI: ${ABI_LIST:-unknown})."
    fi ;;
esac

# ---- Check APK ----
[ -f "$APK" ] || die "APK not found: $APK"
APK_SIZE="$(du -h "$APK" | awk '{print $1}')"
APK_SHA="$(sha256sum "$APK" | awk '{print $1}')"
info "APK: $(basename "$APK") ($APK_SIZE, arm64-v8a)"
info "SHA-256: $APK_SHA"

# ---- Optional uninstall ----
if [ "$DO_UNINSTALL" = 1 ]; then
  if "${ADB[@]}" uninstall "$PKG" >/dev/null 2>&1; then
    info "Uninstalled old $PKG (app data cleared)"
  else
    info "$PKG not installed, skipping uninstall"
  fi
fi

# ---- Install ----
info "Installing ($APK_SIZE, may take a while)..."
set +e
INSTALL_OUT="$("${ADB[@]}" install -r "$APK" 2>&1)"
RC=$?
set -e
printf '%s\n' "$INSTALL_OUT" | sed 's/^/    /'

if [ "$RC" -ne 0 ] || ! printf '%s' "$INSTALL_OUT" | grep -q 'Success'; then
  case "$INSTALL_OUT" in
    *INSTALL_FAILED_UPDATE_INCOMPATIBLE*|*INSTALL_FAILED_VERSION_DOWNGRADE*|*signature*|*Signature*)
      die "Install failed: signature/version conflict. Run '$0 -u' to uninstall the old package first." ;;
    *INSTALL_FAILED_INSUFFICIENT_STORAGE*)
      die "Install failed: insufficient storage (APK is $APK_SIZE, allow ~200 MB free)." ;;
    *INSTALL_CANCELED_BY_USER*|*INSTALL_FAILED_USER_RESTRICTED*|*INSTALL_FAILED_ABORTED*)
      die "Install failed: rejected on device. Unlock the screen and accept the install prompt." ;;
    *INSTALL_PARSE_FAILED_NO_CERTIFICATES*|*INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES*)
      die "Install failed: APK cannot be parsed or signature mismatch; rebuild the APK." ;;
    *)
      die "Install failed (adb exit code $RC); see output above." ;;
  esac
fi
info "Installed: $PKG"

VER="$("${ADB[@]}" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | awk -F= '/versionName=/{print $2; exit}')"
info "Installed version: ${VER:-unknown}"

if [ "$DO_LAUNCH" = 1 ]; then
  if "${ADB[@]}" shell am start -n "$ACTIVITY" >/dev/null 2>&1; then
    info "Launched ClashTier. Configure a Clash profile and a ZeroTier network in the app, then tap Connect and grant VPN permission."
  else
    warn "Installed, but auto-launch failed; open ClashTier from the launcher."
  fi
fi
