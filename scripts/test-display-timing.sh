#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Disposable CI root only. No Android compositor is present here. Inspect the
# guest's timing policy, never use this job as a measurement of screen FPS.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && -n ${RUNNER_TEMP:-} ]]
root="$RUNNER_TEMP/root"
report="$root/private/var/idroid/display-probe.log"
probe=idroid-display-probe.dylib
test -s "$root/sbin/launchd"
install -m 755 "build/timing-client/$probe" "$root/usr/libexec/$probe"
mkdir -p "${report%/*}"

for variant in baseline timing; do
    opts=()
    if [[ $variant == timing ]]; then opts+=(--phone-timing); fi
    log="$RUNNER_TEMP/$variant-boot.log"
    rm -f "$report"
    touch "${report%.log}.start"
    echo "Guest timing: $variant (120 Hz, 1200x2608@3)"
    # Keep both runs off the network. A dedicated PID namespace stops all
    # guest processes with its supervisor, without targeting any host process.
    sudo unshare --pid --fork --mount-proc --net --kill-child \
      setpriv --reuid="$(id -u)" --regid="$(id -g)" --clear-groups --no-new-privs \
      env -i PATH=/usr/bin:/bin bash -c '
        report=$1; shift
        "$@" &
        guest=$!
        for ((i=0; i<180; i++)); do
            if [[ -s $report ]] && grep -q "^request=peak " "$report"; then exit 0; fi
            kill -0 "$guest" 2>/dev/null || break
            sleep 1
        done
        exit 0
      ' _ "$report" "$PWD/build/android/ikernel" --root "$root" --panel-port 0 \
      --phone-display 1200x2608@3 --refresh 120 "${opts[@]}" --system-env CA_DISABLE_ASYNCHRONOUS=1 \
      --only SpringBoard --guest-env "DYLD_INSERT_LIBRARIES=/usr/libexec/$probe" /sbin/launchd >"$log" 2>&1
    if [[ -s $report ]]; then
        grep -E '^(ready$|heartbeat=|screen_max=|display_[A-Za-z]+=|request=)' "$report" | head -25
    fi
    if ! grep -qs '^screen_max=' "$report"; then
        echo "::warning::No SpringBoard timing sample for $variant on the CPU-only runner"
        grep -E '^(ikernel: |unshare: |setpriv: )' "$log" | cut -c1-150 | tail -12 || :
    fi
done
