resolve() {
  local visited="" ordered=""

  _resolve_dfs() {
    local pkg="$1"
    pkg="${pkg%% }"
    pkg="${pkg%%:}"
    [ -z "$pkg" ] && return 0
    case " $visited " in
      *" $pkg "*) return 0 ;;
    esac
    visited="$visited $pkg"

    if db_exists "$pkg"; then
      return 0
    fi

    local entry
    entry="$(index_lookup "$pkg")"
    if [ -z "$entry" ]; then
      local prov
      prov="$(index_provider "$pkg")"
      if [ -n "$prov" ]; then
        _resolve_dfs "$prov"
        return $?
      fi
      warn "missing dependency: $pkg"
      return 1
    fi

    local line deps pre_deps raw_deps
    line="${entry#*	}"
    deps="$(printf '%s' "$line" | cut -f5)"
    pre_deps="$(printf '%s' "$line" | cut -f6)"
    raw_deps="$pre_deps,$deps"

    local old_ifs="$IFS"
    IFS=','
    for group in $raw_deps; do
      group="$(printf '%s' "$group" | sed 's/^ *//; s/ *$//')"
      [ -z "$group" ] && continue
      local alt resolved_alt=0
      IFS='|'
      for alt in $group; do
        alt="$(printf '%s' "$alt" | sed 's/^ *//; s/ ([^)]*)//g; s/:any//g; s/ *$//')"
        [ -z "$alt" ] && continue
        if db_exists "$alt" || [ -n "$(index_lookup "$alt")" ] || [ -n "$(index_provider "$alt")" ]; then
          if _resolve_dfs "$alt"; then
            resolved_alt=1
            break
          fi
        fi
      done
      IFS=','
      if [ "$resolved_alt" -eq 0 ]; then
        IFS="$old_ifs"
        return 1
      fi
    done
    IFS="$old_ifs"
    ordered="$ordered$pkg"$'\n'
  }

  local root
  for root in "$@"; do
    _resolve_dfs "$root" || return 1
  done
  printf '%s' "$ordered"
}
