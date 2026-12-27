fetch() {
  local url="$1" sha="$2" dest="$3" sz="${4:-}" idx="${5:-1}"
  if [ -f "$dest" ] && [ -n "$sha" ]; then
    local cur_sha
    cur_sha="$(sha256sum "$dest" 2>/dev/null | awk '{print $1}')"
    if [ "$cur_sha" = "$sha" ]; then
      return 0
    fi
    rm -f "$dest"
  fi
  printf 'Get:%s %s\n' "$idx" "$url"
  # Use -C - to resume large .deb downloads (e.g. openjdk-17, ffmpeg) instead of
  # restarting from 0 bytes, and abort only when genuinely stalled (<5KB/s for 30s).
  if ! curl -sS -fL -C - --retry 3 --retry-delay 2 --connect-timeout 15 \
    --speed-limit 5120 --speed-time 30 --cacert "$PKG_CERT" \
    -o "$dest.part" "$url"; then
    # Retry once cleanly from scratch in case server rejected partial range
    rm -f "$dest.part"
    curl -sS -fL --retry 2 --retry-delay 2 --connect-timeout 15 \
      --speed-limit 5120 --speed-time 30 --cacert "$PKG_CERT" \
      -o "$dest.part" "$url" || die "failed to download: $url"
  fi
  if [ -n "$sha" ]; then
    local got_sha
    got_sha="$(sha256sum "$dest.part" 2>/dev/null | awk '{print $1}')"
    if [ "$got_sha" != "$sha" ]; then
      rm -f "$dest.part"
      die "SHA256 mismatch for $(basename "$dest"): expected $sha, got $got_sha"
    fi
  fi
  mv -f "$dest.part" "$dest"
}
