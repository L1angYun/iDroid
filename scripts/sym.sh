#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Symbolizes guest addresses against the firmware's shared cache: scripts/sym.sh ADDR...
fw="$(dirname "$0")/../work/fw"
case "${IDROID_DEVICE:-}" in
    iPhone17,1) image=24C101-iPhone17,1 ;;
    iPhone19,3) image=24C101-iPhone19,3 ;;
    iPhone14,7) image=24B156-iPhone14,7 ;;
    '') image='24C101-iPhone17,1 24C101-iPhone19,3 24B156-iPhone14,7' ;;
    *) echo "Unsupported phone: $IDROID_DEVICE" >&2; exit 1 ;;
esac
for profile in $image; do
    cache=dyld_shared_cache_arm64e
    [ "$profile" = 24C101-iPhone19,3 ] && cache=dyld_shared_cache_arm64e_x1
    C="$fw/$profile/${profile%-*}__${profile#*-}/$cache"
    [ ! -f "$C" ] || break
done
[ -f "$C" ] || { echo "No shared cache for $image" >&2; exit 1; }
status=0
for a in "$@"; do
    if symbols=$(ipsw dyld a2s "$C" "$a"); then
        printf '%s ' "$a"
        printf '%s\n' "$symbols" | tail -n 1
    else
        status=1
    fi
done
exit "$status"
