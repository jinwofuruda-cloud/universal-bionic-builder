deb_extract_data() {
    local deb="$1" target="$2" strip="${3:-6}"
    mkdir -p "$target"
    if command -v dpkg-deb >/dev/null 2>&1; then
        dpkg-deb --fsys-tarfile "$deb" \
            | tar --no-same-owner --no-same-permissions \
                  --strip-components="$strip" -xf - -C "$target"
        return $?
    fi
    local work="$PREFIX/tmp/deb_extract_$$"
    rm -rf "$work"
    mkdir -p "$work"
    (
        cd "$work"
        command -v ar >/dev/null 2>&1 || die "neither dpkg-deb nor ar available to extract $deb"
        ar x "$deb"
        local data_tar=""
        for cand in data.tar.xz data.tar.gz data.tar.zst data.tar.bz2 data.tar; do
            if [ -f "$cand" ]; then data_tar="$cand"; break; fi
        done
        [ -n "$data_tar" ] || die "no data.tar.* inside $deb"
        case "$data_tar" in
            *.xz)  xz -dc "$data_tar" | tar --no-same-owner --no-same-permissions --strip-components="$strip" -xf - -C "$target" ;;
            *.gz)  gzip -dc "$data_tar" | tar --no-same-owner --no-same-permissions --strip-components="$strip" -xf - -C "$target" ;;
            *.bz2) bzip2 -dc "$data_tar" | tar --no-same-owner --no-same-permissions --strip-components="$strip" -xf - -C "$target" ;;
            *.tar) tar --no-same-owner --no-same-permissions --strip-components="$strip" -xf "$data_tar" -C "$target" ;;
            *)     die "unsupported data archive: $data_tar" ;;
        esac
    )
    local rc=$?
    rm -rf "$work"
    return $rc
}
deb_files() {
    local deb="$1"
    if command -v dpkg-deb >/dev/null 2>&1; then
        dpkg-deb --fsys-tarfile "$deb" 2>/dev/null \
            | tar -tf - 2>/dev/null \
            | sed -E 's|^\./||; s|^data/data/[^/]+/files/usr/||' \
            | grep -v '^$' | grep -v '/$' || true
        return 0
    fi
    local work="$PREFIX/tmp/deb_list_$$"
    rm -rf "$work"
    mkdir -p "$work"
    (
        cd "$work"
        if command -v ar >/dev/null 2>&1; then
            ar x "$deb" 2>/dev/null || exit 0
            local data_tar=""
            for cand in data.tar.xz data.tar.gz data.tar.bz2 data.tar; do
                if [ -f "$cand" ]; then data_tar="$cand"; break; fi
            done
            [ -n "$data_tar" ] || exit 0
            case "$data_tar" in
                *.xz)  xz -dc "$data_tar" | tar -tf - ;;
                *.gz)  gzip -dc "$data_tar" | tar -tf - ;;
                *.bz2) bzip2 -dc "$data_tar" | tar -tf - ;;
                *.tar) tar -tf "$data_tar" ;;
            esac | sed -E 's|^\./||; s|^data/data/[^/]+/files/usr/||' | grep -v '^$' | grep -v '/$' || true
        fi
    )
    rm -rf "$work"
}
deb_field() {
    local deb="$1" field="$2"
    if command -v dpkg-deb >/dev/null 2>&1; then
        dpkg-deb -f "$deb" "$field" 2>/dev/null || true
    fi
}
deb_vercmp() {
    local a="$1" b="$2"
    [ "$a" = "$b" ] && { printf '0\n'; return 0; }
    local top
    top="$(printf '%s\n%s\n' "$a" "$b" | sort -V | tail -n 1)"
    if [ "$top" = "$a" ]; then printf '1\n'; else printf -- '-1\n'; fi
}
