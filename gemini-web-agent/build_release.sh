#!/usr/bin/env bash
# Cross-platform release builder (Linux / macOS / Termux / Git Bash on Windows)
# - auto-detect Android SDK & build-tools
# - auto-detect zipalign & apksigner (supports `java -jar apksigner.jar`)
# - auto-create keystore if missing (keytool required only then)
# - works even when ./gradlew shebang is broken (uses `bash ./gradlew`)
# - safe GRADLE_USER_HOME fallback when $HOME is not writable
set -euo pipefail

log()  { printf '\033[1;36m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[!]\033[0m %s\n' "$*"; }
die()  { printf '\033[1;31m[x]\033[0m %s\n' "$*"; exit 1; }

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

APP_NAME="gemini-web-agent"
KEYSTORE_DEFAULT="$ROOT/release-auto.jks"
KEY_ALIAS_DEFAULT="geminiagent_release"
STORE_PASS_DEFAULT="geminiagent123456"

# ---------- read keystore.properties ----------
KS_FILE="$ROOT/keystore.properties"
KEYSTORE="$KEYSTORE_DEFAULT"
KEY_ALIAS="$KEY_ALIAS_DEFAULT"
STORE_PASS="$STORE_PASS_DEFAULT"
KEY_PASS=""

if [ -f "$KS_FILE" ]; then
  while IFS='=' read -r k v; do
    k="$(printf '%s' "$k" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
    v="$(printf '%s' "$v" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
    case "$k" in
      storeFile)     [ -n "$v" ] && KEYSTORE="$v" ;;
      storePassword) [ -n "$v" ] && STORE_PASS="$v" ;;
      keyAlias)      [ -n "$v" ] && KEY_ALIAS="$v" ;;
      keyPassword)   [ -n "$v" ] && KEY_PASS="$v" ;;
    esac
  done < "$KS_FILE"
fi
[ -n "$KEY_PASS" ] || KEY_PASS="$STORE_PASS"

case "$KEYSTORE" in
  /*|[A-Za-z]:[\\/]*) : ;;
  *) KEYSTORE="$ROOT/$KEYSTORE" ;;
esac

KEYSTORE="${KEYSTORE_OVERRIDE:-$KEYSTORE}"
KEY_ALIAS="${KEY_ALIAS_OVERRIDE:-$KEY_ALIAS}"
STORE_PASS="${STORE_PASS_OVERRIDE:-$STORE_PASS}"
KEY_PASS="${KEY_PASS_OVERRIDE:-$KEY_PASS}"

# ---------- detect SDK ----------
SDK_DIR=""
for cand in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
  [ -n "$cand" ] && [ -d "$cand" ] && SDK_DIR="$cand" && break
done

if [ -z "$SDK_DIR" ] && [ -f "$ROOT/local.properties" ]; then
  sdk_line="$(grep -E '^sdk\.dir=' "$ROOT/local.properties" | head -n1 | cut -d= -f2- | tr -d '\r' || true)"
  sdk_line="$(printf '%s' "$sdk_line" | sed -e 's/\\\\/\\/g' -e 's/\\:/:/g' -e 's/\\ / /g')"
  [ -n "$sdk_line" ] && [ -d "$sdk_line" ] && SDK_DIR="$sdk_line"
fi

if [ -z "$SDK_DIR" ]; then
  for cand in \
    "$HOME/Android/Sdk" \
    "$HOME/Library/Android/sdk" \
    "$HOME/opt/android-sdk" \
    "/opt/android-sdk" \
    "/usr/lib/android-sdk" \
    "${PREFIX:-}/opt/android-sdk" \
    "${LOCALAPPDATA:-}/Android/Sdk" ; do
    [ -n "$cand" ] && [ -d "$cand" ] && SDK_DIR="$cand" && break
  done
fi
[ -n "$SDK_DIR" ] || die "Android SDK tidak ditemukan. Set ANDROID_HOME atau tulis sdk.dir di local.properties."
log "SDK: $SDK_DIR"

# ---------- detect build-tools ----------
BT=""
if [ -d "$SDK_DIR/build-tools" ]; then
  BT="$(ls -1 "$SDK_DIR/build-tools" 2>/dev/null | grep -v -- '-rc' | sort -V | tail -n1 || true)"
  [ -n "$BT" ] || BT="$(ls -1 "$SDK_DIR/build-tools" 2>/dev/null | sort -V | tail -n1 || true)"
  [ -n "$BT" ] && BT="$SDK_DIR/build-tools/$BT"
fi
[ -n "$BT" ] && [ -d "$BT" ] || die "build-tools tidak ditemukan di $SDK_DIR/build-tools"
log "build-tools: $BT"

# ---------- java ----------
if [ -z "${JAVA_HOME:-}" ] && ! command -v java >/dev/null 2>&1; then
  for jvm in \
    "${PREFIX:-}/lib/jvm/java-17-openjdk" \
    "${PREFIX:-}/lib/jvm/java-21-openjdk" \
    "/usr/lib/jvm/java-17-openjdk" \
    "/usr/lib/jvm/java-21-openjdk" ; do
    if [ -n "$jvm" ] && [ -x "$jvm/bin/java" ]; then
      export JAVA_HOME="$jvm"
      export PATH="$JAVA_HOME/bin:$PATH"
      break
    fi
  done
fi
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
command -v "$JAVA_BIN" >/dev/null 2>&1 || JAVA_BIN="$(command -v java || true)"
[ -n "$JAVA_BIN" ] || die "java tidak ditemukan di PATH maupun JAVA_HOME."
log "java: $($JAVA_BIN -version 2>&1 | head -n1)"

# ---------- zipalign ----------
ZIPALIGN=""
if [ -x "$BT/zipalign" ]; then ZIPALIGN="$BT/zipalign"; fi
if [ -z "$ZIPALIGN" ] && [ -x "$BT/zipalign.exe" ]; then ZIPALIGN="$BT/zipalign.exe"; fi
if [ -z "$ZIPALIGN" ] && command -v zipalign >/dev/null 2>&1; then ZIPALIGN="$(command -v zipalign)"; fi
[ -n "$ZIPALIGN" ] || warn "zipalign tidak ditemukan — lanjut tanpa zipalign."

# ---------- apksigner ----------
APKSIGNER_JAR=""
APKSIGNER_BIN=""
if [ -f "$BT/lib/apksigner.jar" ]; then APKSIGNER_JAR="$BT/lib/apksigner.jar"; fi
if [ -z "$APKSIGNER_JAR" ] && [ -f "$BT/apksigner.jar" ]; then APKSIGNER_JAR="$BT/apksigner.jar"; fi

if [ -n "$APKSIGNER_JAR" ]; then
  log "apksigner: java -jar $APKSIGNER_JAR"
else
  if [ -x "$BT/apksigner" ]; then APKSIGNER_BIN="$BT/apksigner"; fi
  if [ -z "$APKSIGNER_BIN" ] && [ -x "$BT/apksigner.bat" ]; then APKSIGNER_BIN="$BT/apksigner.bat"; fi
  if [ -z "$APKSIGNER_BIN" ] && command -v apksigner >/dev/null 2>&1; then APKSIGNER_BIN="$(command -v apksigner)"; fi
  [ -n "$APKSIGNER_BIN" ] || die "apksigner tidak ditemukan (jar maupun binary)."
  log "apksigner: $APKSIGNER_BIN"
fi

apksigner_run() {
  if [ -n "$APKSIGNER_JAR" ]; then
    "$JAVA_BIN" -jar "$APKSIGNER_JAR" "$@"
  else
    "$APKSIGNER_BIN" "$@"
  fi
}

# ---------- 1) keystore ----------
log "[1/5] Cek keystore: $KEYSTORE"
if [ ! -f "$KEYSTORE" ]; then
  KEYTOOL_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
  command -v "$KEYTOOL_BIN" >/dev/null 2>&1 || KEYTOOL_BIN="$(command -v keytool || true)"
  [ -n "$KEYTOOL_BIN" ] || die "keystore belum ada dan keytool tidak ditemukan. Install JDK atau sediakan release-auto.jks."
  log "Membuat keystore baru..."
  mkdir -p "$(dirname "$KEYSTORE")"
  "$KEYTOOL_BIN" -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -dname "CN=Gemini Agent, OU=Dev, O=Local, L=Malang, ST=East Java, C=ID"
else
  log "Keystore sudah ada."
fi

# ---------- 2) gradle ----------
log "[2/5] Build release APK (Gradle)"
GRADLE_HOME_EFF="${GRADLE_USER_HOME:-$HOME/.gradle}"
if ! mkdir -p "$GRADLE_HOME_EFF/wrapper" 2>/dev/null || ! touch "$GRADLE_HOME_EFF/.writetest" 2>/dev/null; then
  GRADLE_HOME_EFF="$ROOT/.gradle-home"
  mkdir -p "$GRADLE_HOME_EFF/wrapper" 2>/dev/null || true
fi
rm -f "$GRADLE_HOME_EFF/.writetest" 2>/dev/null || true
export GRADLE_USER_HOME="$GRADLE_HOME_EFF"
log "GRADLE_USER_HOME: $GRADLE_USER_HOME"

GRADLE_CMD=()
if command -v bash >/dev/null 2>&1 && [ -f "$ROOT/gradlew" ]; then
  GRADLE_CMD=(bash "$ROOT/gradlew")
elif [ -f "$ROOT/gradlew" ]; then
  GRADLE_CMD=("$ROOT/gradlew")
elif [ -f "$ROOT/gradlew.bat" ]; then
  GRADLE_CMD=("$ROOT/gradlew.bat")
else
  die "gradlew tidak ditemukan."
fi

"${GRADLE_CMD[@]}" assembleRelease -x lintVitalRelease --no-watch-fs

# ---------- 3) locate APK ----------
OUT_DIR="$ROOT/app/build/outputs/apk/release"
APK_IN=""
for cand in \
  "$OUT_DIR/app-release-unsigned.apk" \
  "$OUT_DIR/app-release.apk" \
  "$OUT_DIR/app-release-signed.apk" ; do
  [ -f "$cand" ] && APK_IN="$cand" && break
done
[ -n "$APK_IN" ] || die "APK release tidak ditemukan di $OUT_DIR"
log "APK input: $APK_IN"

VER_NAME="$(grep -E 'versionName' "$ROOT/app/build.gradle" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/' || true)"
[ -n "$VER_NAME" ] || VER_NAME="release"

ALIGNED_APK="$OUT_DIR/app-release-aligned.apk"
SIGNED_APK="$OUT_DIR/${APP_NAME}-v${VER_NAME}-release-signed.apk"

# ---------- 4) zipalign ----------
log "[3/5] Zipalign"
TARGET_APK="$APK_IN"
if [ -n "$ZIPALIGN" ]; then
  rm -f "$ALIGNED_APK"
  if "$ZIPALIGN" -f -p 4 "$APK_IN" "$ALIGNED_APK"; then
    TARGET_APK="$ALIGNED_APK"
    log "Aligned: $ALIGNED_APK"
  else
    warn "zipalign gagal — lanjut tanpa zipalign."
  fi
else
  warn "Lewati zipalign."
fi

# ---------- 5) sign + verify ----------
log "[4/5] Signing APK"
rm -f "$SIGNED_APK"
apksigner_run sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$SIGNED_APK" \
  "$TARGET_APK"

log "[5/5] Verifikasi signature"
apksigner_run verify --verbose "$SIGNED_APK" | sed -n '1,20p'

cp -f "$SIGNED_APK" "$ROOT/${APP_NAME}-v${VER_NAME}-release-signed.apk"

for dst in "/storage/emulated/0" "/sdcard"; do
  if [ -d "$dst" ] && cp -f "$SIGNED_APK" "$dst/${APP_NAME}-v${VER_NAME}-release-signed.apk" 2>/dev/null; then
    log "Disalin ke $dst/${APP_NAME}-v${VER_NAME}-release-signed.apk"
    break
  fi
done

echo
log "BERHASIL. APK siap dipasang:"
ls -lh "$SIGNED_APK" "$ROOT/${APP_NAME}-v${VER_NAME}-release-signed.apk"
