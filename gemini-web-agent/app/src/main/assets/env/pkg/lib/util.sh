PREFIX="${PREFIX:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)}"
PKG_ROOT="$PREFIX"
PKG_ETC="$PREFIX/etc/pkg"
PKG_VAR="$PREFIX/var/lib/pkg"
PKG_INDEX="$PKG_VAR/index"
PKG_DB="$PKG_VAR/db"
PKG_CACHE="$PREFIX/var/cache/pkg"
PKG_CERT="$PREFIX/etc/tls/cert.pem"
PKG_DEB_STRIP=6

log()  { printf '%s\n' "$*"; }
warn() { printf 'W: %s\n' "$*" >&2; }
die()  { printf 'E: %s\n' "$*" >&2; exit 1; }

ensure_dirs() {
  mkdir -p "$PKG_ETC" "$PKG_INDEX" "$PKG_DB" "$PKG_CACHE" "$PREFIX/tmp"
}

detect_arch() {
  case "$(uname -m)" in
    aarch64|arm64) printf 'aarch64\n' ;;
    armv7*|armv8l) printf 'arm\n' ;;
    x86_64|amd64)  printf 'x86_64\n' ;;
    i*86)          printf 'i686\n' ;;
    *)             printf 'aarch64\n' ;;
  esac
}

load_conf() {
  PKG_ARCH="${PKG_ARCH:-$(detect_arch)}"
  PKG_CHANNEL="${PKG_CHANNEL:-stable}"
  PKG_COMPONENT="${PKG_COMPONENT:-main}"
  PKG_REPOS=(
    "https://packages-cf.termux.dev/apt/termux-main"
    "https://packages.termux.dev/apt/termux-main"
    "https://mirror.fcix.net/termux/termux-main"
  )
  if [ -f "$PKG_ETC/repo.conf" ]; then
    . "$PKG_ETC/repo.conf"
  fi
}

human_size() {
  local b="${1:-0}"
  if [ "$b" -ge 1048576 ]; then
    awk -v b="$b" 'BEGIN { printf "%.1f MB", b/1048576 }'
  elif [ "$b" -ge 1024 ]; then
    awk -v b="$b" 'BEGIN { printf "%.1f kB", b/1024 }'
  else
    printf '%s B' "$b"
  fi
}

rewrite_prefix() {
  local old_termux="/data/data/com.termux/files/usr"
  local old_agy="/data/data/com.agy/files/usr"
  if [ "$#" -gt 0 ] && [ -d "$1" ]; then
    find "$1" -maxdepth 4 \( -type f -o -type l \) -size -512k 2>/dev/null | while IFS= read -r f; do
      _rewrite_one "$f" "$old_termux" "$old_agy"
    done
  else
    while IFS= read -r f; do
      { [ -f "$f" ] || [ -L "$f" ]; } && _rewrite_one "$f" "$old_termux" "$old_agy"
    done
  fi
}

_rewrite_one() {
  local f="$1" o1="$2" o2="$3"
  if [ -L "$f" ]; then
    local tgt new
    tgt="$(readlink "$f" 2>/dev/null || true)"
    if [ -n "$tgt" ] && { printf '%s' "$tgt" | grep -qF "$o1" || printf '%s' "$tgt" | grep -qF "$o2"; }; then
      new="$(printf '%s' "$tgt" | sed "s|$o1|$PREFIX|g; s|$o2|$PREFIX|g")"
      ln -sfn "$new" "$f" 2>/dev/null || true
    fi
    return 0
  fi
  local magic
  magic="$(head -c 4 "$f" 2>/dev/null | od -An -tx1 | tr -d ' \n')"
  [ "$magic" = "7f454c46" ] && return 0
  if grep -qF "$o1" "$f" 2>/dev/null || grep -qF "$o2" "$f" 2>/dev/null; then
    sed -i "s|$o1|$PREFIX|g; s|$o2|$PREFIX|g" "$f" 2>/dev/null || true
  fi
}
