index_tsvs() {
  ls "$PKG_INDEX"/repo.*.tsv 2>/dev/null || true
}

index_parse() {
  local pkg_file="$1"
  awk '
    BEGIN { RS=""; FS="\n" }
    {
      pkg=""; ver=""; arch=""; ess=""; dep=""; pre=""; prov=""; conf=""; fn=""; sz=""; sha=""
      for (i=1; i<=NF; i++) {
        line = $i
        if      (line ~ /^Package: /)     { sub(/^Package: /, "", line);     pkg=line  }
        else if (line ~ /^Version: /)     { sub(/^Version: /, "", line);     ver=line  }
        else if (line ~ /^Architecture: /){ sub(/^Architecture: /, "", line);arch=line }
        else if (line ~ /^Essential: /)   { sub(/^Essential: /, "", line);    ess=line  }
        else if (line ~ /^Depends: /)     { sub(/^Depends: /, "", line);      dep=line  }
        else if (line ~ /^Pre-Depends: /) { sub(/^Pre-Depends: /, "", line);  pre=line  }
        else if (line ~ /^Provides: /)    { sub(/^Provides: /, "", line);     prov=line }
        else if (line ~ /^Conflicts: /)   { sub(/^Conflicts: /, "", line);    conf=line }
        else if (line ~ /^Filename: /)    { sub(/^Filename: /, "", line);     fn=line   }
        else if (line ~ /^Size: /)        { sub(/^Size: /, "", line);         sz=line   }
        else if (line ~ /^SHA256: /)      { sub(/^SHA256: /, "", line);       sha=line  }
      }
      if (pkg != "") {
        printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n",
          pkg, ver, arch, ess, dep, pre, prov, conf, fn, sz, sha
      }
    }
  ' "$pkg_file"
}

index_rebuild_all() {
  ensure_dirs
  local f base
  for f in "$PKG_INDEX"/repo.*.Packages; do
    [ -f "$f" ] || continue
    base="$(basename "$f" .Packages)"
    if [ ! -f "$PKG_INDEX/$base.tsv" ] || [ "$f" -nt "$PKG_INDEX/$base.tsv" ]; then
      index_parse "$f" > "$PKG_INDEX/$base.tsv"
    fi
  done
}

index_lookup() {
  local name="$1" tsv base hit
  for tsv in $(index_tsvs); do
    hit="$(awk -F'\t' -v n="$name" '$1 == n { print; exit }' "$tsv")"
    if [ -n "$hit" ]; then
      base="$(basename "$tsv" .tsv)"
      printf '%s\t%s\n' "$base" "$hit"
      return 0
    fi
  done
  return 0
}

index_provider() {
  local virt="$1" tsv hit
  for tsv in $(index_tsvs); do
    hit="$(awk -F'\t' -v v="$virt" '$7 ~ ("(^|, )" v "([ ,]|$)") { print $1; exit }' "$tsv")"
    if [ -n "$hit" ]; then
      printf '%s\n' "$hit"
      return 0
    fi
  done
  return 0
}
