db_sync_dpkg() {
  ensure_dirs
  local status="$PREFIX/var/lib/dpkg/status"
  [ -f "$status" ] || return 0
  awk -v db="$PKG_DB" '
    BEGIN { RS=""; FS="\n" }
    {
      pkg=""; ver=""; arch="aarch64"; ok=0
      for (i=1; i<=NF; i++) {
        if      ($i ~ /^Package: /)      { pkg=$i;  sub(/^Package: /, "", pkg) }
        else if ($i ~ /^Version: /)      { ver=$i;  sub(/^Version: /, "", ver) }
        else if ($i ~ /^Architecture: /) { arch=$i; sub(/^Architecture: /, "", arch) }
        else if ($i ~ /^Status: .* installed$/) { ok=1 }
      }
      if (ok && pkg != "") {
        meta = db "/" pkg ".meta"
        if (system("test -f \"" meta "\"") != 0) {
          print "version=" ver > meta
          print "arch=" arch  >> meta
          close(meta)
        }
      }
    }
  ' "$status"
}

db_exists() { [ -f "$PKG_DB/$1.meta" ]; }

db_get() {
  local meta="$PKG_DB/$1.meta" key="$2"
  [ -f "$meta" ] || return 0
  awk -F'=' -v k="$key" '$1 == k { print $2; exit }' "$meta"
}

db_put() {
  local name="$1" ver="$2" arch="$3"
  ensure_dirs
  printf 'version=%s\narch=%s\n' "$ver" "$arch" > "$PKG_DB/$name.meta"
  cat > "$PKG_DB/$name.list"
}

db_remove() { rm -f "$PKG_DB/$1.meta" "$PKG_DB/$1.list"; }

db_list() {
  local f name
  for f in "$PKG_DB"/*.meta; do
    [ -f "$f" ] || continue
    name="$(basename "$f" .meta)"
    printf '%-24s %s\n' "$name" "$(db_get "$name" version)"
  done
}

db_files() { [ -f "$PKG_DB/$1.list" ] && cat "$PKG_DB/$1.list" || true; }

db_owner() {
  local query="$1" f
  query="${query#$PREFIX/}"
  for f in "$PKG_DB"/*.list; do
    [ -f "$f" ] || continue
    if grep -Fxq "$query" "$f" 2>/dev/null; then
      basename "$f" .list
    fi
  done
}
