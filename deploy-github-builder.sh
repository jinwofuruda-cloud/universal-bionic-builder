#!/usr/bin/env bash
# =============================================================================
# All-in-One GitHub Cloud Builder Deployer
# Satu perintah: Input Token GitHub -> Buat Repo -> Push -> Trigger Build
# -> Upload & Publish Hasil ke GitHub Releases (siap diunduh).
# =============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_NAME="universal-bionic-builder"
TARGET_PACKAGE="com.hiweny.geminiagent"
TARGET_ARCHS="aarch64"
BUILD_TIER="full"
RELEASE_TAG="repo-latest"
VISIBILITY="public"
GITHUB_TOKEN="${GITHUB_TOKEN:-}"
BRANCH="main"

usage() {
  cat <<EOF
Usage: bash $(basename "$0") [OPTIONS]

Options:
  --token <ghp_xxx>     GitHub Personal Access Token (scopes: repo, workflow)
  --repo <name>         Nama repo GitHub yang akan dibuat/dipakai (default: universal-bionic-builder)
  --package <pkg>       Target Android applicationId (default: com.hiweny.geminiagent)
  --arch <archs>        Arsitektur: aarch64 atau aarch64,arm (default: aarch64)
  --tier <minimal|full> Tier build (default: full)
  --tag <tag>           Tag GitHub Release hasil unduhan (default: repo-latest)
  --private             Buat repo sebagai private (default: public)
  -h, --help            Tampilkan bantuan ini
EOF
}

INTERACTIVE="auto"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --token) GITHUB_TOKEN="$2"; shift 2 ;;
    --repo) REPO_NAME="$2"; INTERACTIVE="false"; shift 2 ;;
    --package) TARGET_PACKAGE="$2"; INTERACTIVE="false"; shift 2 ;;
    --arch) TARGET_ARCHS="$2"; INTERACTIVE="false"; shift 2 ;;
    --tier) BUILD_TIER="$2"; INTERACTIVE="false"; shift 2 ;;
    --tag) RELEASE_TAG="$2"; INTERACTIVE="false"; shift 2 ;;
    --private) VISIBILITY="private"; shift ;;
    --no-wizard) INTERACTIVE="false"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "[x] Opsi tidak dikenal: $1" >&2; usage; exit 1 ;;
  esac
done

# Interactive Console Menu Wizard (aktif jika dijalankan tanpa flag konfigurasi)
if [[ "$INTERACTIVE" == "auto" && -t 0 ]]; then
  echo "============================================================"
  echo "   UNIVERSAL BIONIC BUILDER — INTERACTIVE SETUP WIZARD"
  echo "============================================================"
  echo ""

  # 1. Target Package Name
  while true; do
    read -r -p "1) Masukkan nama package Android [${TARGET_PACKAGE}]: " input_pkg
    input_pkg="${input_pkg:-$TARGET_PACKAGE}"
    if [[ "$input_pkg" =~ ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$ ]]; then
      TARGET_PACKAGE="$input_pkg"
      break
    fi
    echo "   [!] Format package tidak valid (contoh: com.nama.aplikasi)"
  done

  # 2. Target ABI Selection
  echo ""
  echo "2) Pilih target ABI Android:"
  echo "   1) arm64-v8a (aarch64)            [Recommended — HP modern 64-bit, paling cepat]"
  echo "   2) armeabi-v7a (arm)              [HP lama 32-bit]"
  echo "   3) Mobile Universal (aarch64,arm) [64-bit + 32-bit untuk semua HP Android]"
  echo "   4) x86_64                         [Emulator Android Studio]"
  echo "   5) ALL Universal ABI              [aarch64,arm,x86_64,i686 — paling lama]"
  read -r -p "   Pilihan [1-5, default 1]: " abi_choice
  case "${abi_choice:-1}" in
    1) TARGET_ARCHS="aarch64" ;;
    2) TARGET_ARCHS="arm" ;;
    3) TARGET_ARCHS="aarch64,arm" ;;
    4) TARGET_ARCHS="x86_64" ;;
    5) TARGET_ARCHS="aarch64,arm,x86_64,i686" ;;
    *) TARGET_ARCHS="aarch64" ;;
  esac

  # 3. Package Tier Selection
  echo ""
  echo "3) Pilih Tier / Paket Build:"
  echo "   1) minimal     [Core bootstrap: bash, curl, git, apt, dpkg, coreutils, dll.]"
  echo "   2) full        [All-in-One: + JDK 17/21, Gradle, Kotlin, aapt2, Node, Python, PHP, FFmpeg, Clang]"
  read -r -p "   Pilihan [1-2, default 2]: " tier_choice
  case "${tier_choice:-2}" in
    1) BUILD_TIER="minimal" ;;
    2) BUILD_TIER="full" ;;
    *) BUILD_TIER="full" ;;
  esac

  # 4. Repository Name
  echo ""
  read -r -p "4) Nama repository GitHub [${REPO_NAME}]: " input_repo
  REPO_NAME="${input_repo:-$REPO_NAME}"

  # 5. Repository Visibility
  echo ""
  echo "5) Visibilitas repository GitHub:"
  echo "   1) public  [Unduhan Release langsung tanpa login]"
  echo "   2) private [Hanya akun kamu yang bisa akses]"
  read -r -p "   Pilihan [1-2, default 1]: " vis_choice
  case "${vis_choice:-1}" in
    2) VISIBILITY="private" ;;
    *) VISIBILITY="public" ;;
  esac

  # 6. Release Tag
  echo ""
  read -r -p "6) Tag GitHub Release hasil unduhan [${RELEASE_TAG}]: " input_tag
  RELEASE_TAG="${input_tag:-$RELEASE_TAG}"

  # Summary Confirmation
  echo ""
  echo "------------------------------------------------------------"
  echo " RINGKASAN KONFIGURASI BUILD:"
  echo "   Package Target : ${TARGET_PACKAGE}"
  echo "   ABI / Arsitek. : ${TARGET_ARCHS}"
  echo "   Tier Paket     : ${BUILD_TIER}"
  echo "   Repo GitHub    : ${REPO_NAME} (${VISIBILITY})"
  echo "   Release Tag    : ${RELEASE_TAG}"
  echo "------------------------------------------------------------"
  read -r -p "Lanjutkan deploy & build ke GitHub Actions? [Y/n]: " confirm
  case "${confirm:-Y}" in
    [Yy]*|"") ;;
    *) echo "Dibatalkan oleh user."; exit 0 ;;
  esac
fi

for tool in curl git python3; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "[x] Tool wajib tidak ditemukan: $tool (install via pkg install $tool)" >&2
    exit 1
  fi
done

for req_file in build-universal-bionic.sh scripts/universal-pkg scripts/properties.sh; do
  if [[ ! -f "${SCRIPT_DIR}/${req_file}" ]]; then
    echo "[x] File wajib tidak ditemukan di ${SCRIPT_DIR}: ${req_file}" >&2
    echo "    Salin dulu dari /storage/emulated/0/MIUI/bionic-builder/termux-packages/${req_file}" >&2
    exit 1
  fi
done

if [[ -z "$GITHUB_TOKEN" ]]; then
  read -r -s -p "Masukkan GitHub Personal Access Token (scopes: repo, workflow): " GITHUB_TOKEN
  echo ""
fi
[[ -n "$GITHUB_TOKEN" ]] || { echo "[x] Token GitHub tidak boleh kosong." >&2; exit 1; }

api() {
  local method="$1"
  local url="$2"
  local data="${3:-}"
  if [[ -n "$data" ]]; then
    curl -sS -X "$method" \
      -H "Authorization: Bearer ${GITHUB_TOKEN}" \
      -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" \
      -d "$data" "$url"
  else
    curl -sS -X "$method" \
      -H "Authorization: Bearer ${GITHUB_TOKEN}" \
      -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" \
      "$url"
  fi
}

echo "==> [1/4] Memverifikasi token GitHub..."
USER_JSON="$(api GET "https://api.github.com/user")"
GH_USER="$(printf '%s' "$USER_JSON" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d.get("login",""))')"
if [[ -z "$GH_USER" ]]; then
  echo "[x] Token GitHub tidak valid atau gagal membaca akun." >&2
  printf '%s\n' "$USER_JSON" | head -c 300 >&2
  exit 1
fi
echo "    Login sebagai: ${GH_USER}"

echo "==> [2/4] Mengecek / membuat repository ${GH_USER}/${REPO_NAME} (${VISIBILITY})..."
IS_PRIVATE="false"
[[ "$VISIBILITY" == "private" ]] && IS_PRIVATE="true"
REPO_CHECK="$(api GET "https://api.github.com/repos/${GH_USER}/${REPO_NAME}")"
EXISTS="$(printf '%s' "$REPO_CHECK" | python3 -c 'import sys,json; d=json.load(sys.stdin); print("yes" if d.get("full_name") else "no")')"

if [[ "$EXISTS" == "no" ]]; then
  CREATE_PAYLOAD="$(printf '{"name":"%s","private":%s,"auto_init":false,"description":"Universal Bionic Android Builder (automated GitHub Actions pipeline)"}' "$REPO_NAME" "$IS_PRIVATE")"
  CREATE_RES="$(api POST "https://api.github.com/user/repos" "$CREATE_PAYLOAD")"
  CREATED_NAME="$(printf '%s' "$CREATE_RES" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d.get("full_name",""))')"
  if [[ -z "$CREATED_NAME" ]]; then
    echo "[x] Gagal membuat repo ${GH_USER}/${REPO_NAME}:" >&2
    printf '%s\n' "$CREATE_RES" | head -c 400 >&2
    exit 1
  fi
  echo "    Repo berhasil dibuat: https://github.com/${CREATED_NAME}"
else
  echo "    Repo sudah ada: https://github.com/${GH_USER}/${REPO_NAME}"
fi

echo "==> [3/4] Push source & GitHub Actions workflow ke ${GH_USER}/${REPO_NAME}..."
cd "$SCRIPT_DIR"
export GIT_CONFIG_NOSYSTEM=1
git config --global --add safe.directory "$SCRIPT_DIR" || true
if [[ ! -d .git ]]; then
  git init -b "$BRANCH"
fi
git config user.name "${GH_USER}"
git config user.email "${GH_USER}@users.noreply.github.com"

# Pastikan workflow GitHub Actions ada (self-contained jika file belum ikut tersalin)
if [[ ! -f ".github/workflows/universal-bionic-build.yml" ]]; then
  echo "    Membuat .github/workflows/universal-bionic-build.yml otomatis..."
  mkdir -p ".github/workflows"
  cat > ".github/workflows/universal-bionic-build.yml" <<'WFEOF'
name: Universal Bionic Builder (All-in-One)

on:
  workflow_dispatch:
    inputs:
      target_package:
        description: "Target Android applicationId (e.g. com.hiweny.geminiagent)"
        required: true
        default: "com.hiweny.geminiagent"
      target_archs:
        description: "Comma-separated architectures (aarch64 or aarch64,arm)"
        required: true
        default: "aarch64"
      build_tier:
        description: "Build tier (minimal or full)"
        required: true
        type: choice
        options:
          - minimal
          - full
        default: "full"
      release_tag:
        description: "GitHub Release tag for downloadable artifacts"
        required: true
        default: "repo-latest"

permissions:
  contents: write

jobs:
  build-universal-bionic:
    runs-on: ubuntu-latest
    timeout-minutes: 360

    steps:
      - name: Maximize runner free disk space
        run: |
          sudo rm -rf /usr/share/dotnet /usr/local/lib/android /opt/ghc /opt/hostedtoolcache/CodeQL || true
          sudo docker system prune -af || true
          df -h

      - name: Checkout repository
        uses: actions/checkout@v4
        with:
          fetch-depth: 1

      - name: Install host packaging tools
        run: |
          sudo apt-get update -qq
          sudo apt-get install -y -qq dpkg-dev apt-utils patchelf jq tar gzip xz-utils

      - name: Pull official Termux Docker builder image
        run: |
          docker pull ghcr.io/termux/package-builder

      - name: Run Universal Bionic build pipeline
        env:
          TARGET_PACKAGE: ${{ inputs.target_package }}
          TARGET_ARCHS: ${{ inputs.target_archs }}
          BUILD_TIER: ${{ inputs.build_tier }}
          REPO_URL: "https://github.com/${{ github.repository }}/releases/download/${{ inputs.release_tag }}"
        run: |
          chmod +x build-universal-bionic.sh scripts/universal-pkg || true
          bash ./build-universal-bionic.sh \
            --package "$TARGET_PACKAGE" \
            --arch "$TARGET_ARCHS" \
            --tier "$BUILD_TIER" \
            --repo-url "$REPO_URL"

      - name: Archive dist bundles for download
        env:
          TARGET_PACKAGE: ${{ inputs.target_package }}
        run: |
          mkdir -p release-assets
          DIST_DIR="dist/${TARGET_PACKAGE}"
          ls -la "$DIST_DIR" || true
          if [ -d "${DIST_DIR}/assets" ]; then
            cp -f "${DIST_DIR}/assets/"* release-assets/ || true
          fi
          if [ -d "${DIST_DIR}/jniLibs" ]; then
            tar -czf "release-assets/jniLibs-${TARGET_PACKAGE}.tar.gz" -C "${DIST_DIR}" jniLibs
          fi
          if [ -d "${DIST_DIR}/local-repo" ]; then
            tar -czf "release-assets/local-repo-${TARGET_PACKAGE}.tar.gz" -C "${DIST_DIR}" local-repo
            cp -f "${DIST_DIR}/local-repo/bundle-"*.tar release-assets/ 2>/dev/null || true
          fi
          if [ -d "${DIST_DIR}/android-module" ]; then
            tar -czf "release-assets/android-module-${TARGET_PACKAGE}.tar.gz" -C "${DIST_DIR}" android-module
          fi
          ls -lh release-assets/

      - name: Upload GitHub Actions Artifacts
        uses: actions/upload-artifact@v4
        with:
          name: universal-bionic-${{ inputs.target_package }}-${{ inputs.build_tier }}
          path: release-assets/*
          if-no-files-found: warn
          retention-days: 30

      - name: Publish GitHub Release with downloadable bundles
        uses: softprops/action-gh-release@v2
        with:
          tag_name: ${{ inputs.release_tag }}
          name: "Universal Bionic (${{ inputs.target_package }} - ${{ inputs.build_tier }})"
          body: |
            Automated Universal Bionic build produced by GitHub Actions.
            - **Package:** `${{ inputs.target_package }}`
            - **Archs:** `${{ inputs.target_archs }}`
            - **Tier:** `${{ inputs.build_tier }}`
          files: release-assets/*
          draft: false
          prerelease: false
          make_latest: "true"
        env:
          GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
WFEOF
fi

# Atasi error shallow clone ("did not receive expected object") dengan branch orphan bersih
PUSH_BRANCH="$BRANCH"
IS_SHALLOW="$(git rev-parse --is-shallow-repository 2>/dev/null || echo false)"
if [[ "$IS_SHALLOW" == "true" ]]; then
  echo "    Terdeteksi shallow clone — membuat snapshot commit bersih agar push ke GitHub sukses..."
  PUSH_BRANCH="ci-deploy-$(date +%s)"
  git checkout --orphan "$PUSH_BRANCH"
  git add -A
  git commit -m "Universal Bionic Builder & GitHub Actions pipeline (${TARGET_PACKAGE})"
else
  for p in \
    build-universal-bionic.sh \
    deploy-github-builder.sh \
    .github/workflows/universal-bionic-build.yml \
    scripts/properties.sh \
    scripts/universal-pkg \
    packages/apt/build.sh \
    packages/gradle/build.sh \
    packages/kotlin/build.sh \
    packages/apksigner/build.sh \
    dist/; do
    [[ -e "$p" ]] && git add "$p" || true
  done
  if ! git diff --cached --quiet; then
    git commit -m "Universal Bionic Builder & GitHub Actions pipeline (${TARGET_PACKAGE})"
  fi
fi

# Push menggunakan header Authorization tanpa menyimpan token ke .git/config
AUTH_B64="$(printf 'x-access-token:%s' "$GITHUB_TOKEN" | base64 | tr -d '\n')"
git -c http.extraheader="AUTHORIZATION: basic ${AUTH_B64}" push -u "https://github.com/${GH_USER}/${REPO_NAME}.git" "${PUSH_BRANCH}:${BRANCH}" --force

if [[ "$PUSH_BRANCH" != "$BRANCH" ]]; then
  git checkout -f "$BRANCH" >/dev/null 2>&1 || true
  git branch -D "$PUSH_BRANCH" >/dev/null 2>&1 || true
fi

echo "==> [4/4] Memicu GitHub Actions workflow universal-bionic-build.yml..."
sleep 3
DISPATCH_PAYLOAD="$(python3 -c '
import json, sys
print(json.dumps({
  "ref": sys.argv[1],
  "inputs": {
    "target_package": sys.argv[2],
    "target_archs": sys.argv[3],
    "build_tier": sys.argv[4],
    "release_tag": sys.argv[5],
  }
}))
' "$BRANCH" "$TARGET_PACKAGE" "$TARGET_ARCHS" "$BUILD_TIER" "$RELEASE_TAG")"

RESP_FILE="$(mktemp 2>/dev/null || echo "${PREFIX:-$SCRIPT_DIR}/tmp_gh_dispatch_out.txt")"
HTTP_CODE="$(curl -sS -o "$RESP_FILE" -w "%{http_code}" -X POST \
  -H "Authorization: Bearer ${GITHUB_TOKEN}" \
  -H "Accept: application/vnd.github+json" \
  -H "X-GitHub-Api-Version: 2022-11-28" \
  -d "$DISPATCH_PAYLOAD" \
  "https://api.github.com/repos/${GH_USER}/${REPO_NAME}/actions/workflows/universal-bionic-build.yml/dispatches" || echo "000")"

if [[ "$HTTP_CODE" == "204" ]]; then
  echo "    [OK] Workflow berhasil dipicu!"
else
  echo "    [WARN] Response dispatch HTTP ${HTTP_CODE}:"
  cat "$RESP_FILE" 2>/dev/null || true
  echo ""
fi
rm -f "$RESP_FILE"

echo ""
echo "============================================================"
echo " SEMUA SELESAI! Build sedang berjalan di GitHub Actions Cloud"
echo " Repo      : https://github.com/${GH_USER}/${REPO_NAME}"
echo " Actions   : https://github.com/${GH_USER}/${REPO_NAME}/actions"
echo " Unduhan   : https://github.com/${GH_USER}/${REPO_NAME}/releases/tag/${RELEASE_TAG}"
echo "============================================================"
