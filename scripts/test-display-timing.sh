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
test -s "$root/System/Library/Caches/idroid/registry.bin"
install -D -m 755 build/timing-client/mainpanel "$root/usr/local/bin/mainpanel"
install -m 755 "build/timing-client/$probe" "$root/usr/libexec/$probe"
mkdir -p "${report%/*}"

# Each test gets its own PID and network namespaces. Only the setup of
# these namespaces runs as root. The guest runs as the unprivileged runner.
isolated=(sudo unshare --pid --fork --mount-proc --net --kill-child
          setpriv --reuid="$(id -u)" --regid="$(id -g)" --clear-groups --no-new-privs
          env -i PATH=/usr/bin:/bin)
kernel=("$PWD/build/android/ikernel" --root "$root" --panel-port 0
        --phone-display 1200x2608@3 --refresh 120)

variants=(baseline timing step both)
if [[ ${DISPLAY_CLOCK:-} == true ]]; then
    grep -Fxq board=D93AP "$root/System/Library/Caches/idroid/identity"
    variants=(baseline paired)
fi
select_mode() {
    mode=0; step=0
    beat=120
    opts=()
    # The panel, IOKit, and the display link request stay at 120 Hz. The
    # D93 client reported two Core Animation ticks per frame. Check that
    # hypothesis only in a disposable guest, with the actual readback below.
    if [[ $1 == paired ]]; then beat=240; opts+=(--phone-paired-clock); fi
    if [[ $1 == timing || $1 == both ]]; then mode=1; opts+=(--phone-timing); fi
    if [[ $1 == step || $1 == both ]]; then step=1; opts+=(--phone-refresh-step); fi
}

# Check the guest framework independently of SpringBoard and CPU rendering.
failed=0
for variant in "${variants[@]}"; do
    select_mode "$variant"
    log="$RUNNER_TEMP/$variant-panel.log"
    echo "Panel timing: $variant"
    status=0
    "${isolated[@]}" timeout -k 5 45 "${kernel[@]}" "${opts[@]}" \
        /usr/local/bin/mainpanel 120 "$mode" "$step" >"$log" 2>&1 || status=$?
    if [[ $status != 0 ]] || ! grep -Fx "mode=$mode step=$step hz=120 ticks=200000" "$log"; then
        echo "::error::Guest display properties failed for $variant (exit $status)"
        grep -E '^(ikernel: |unshare: |setpriv: |Cannot |Invalid |Missing |TimingElements|display|Active:|PreciseSyncRate:|main display:)' "$log" | cut -c1-150 | tail -12 || :
        failed=1
    fi
done

for variant in "${variants[@]}"; do
    select_mode "$variant"
    log="$RUNNER_TEMP/$variant-boot.log"
    # Let ikernel re-evaluate cached display capabilities for each run.
    rm -f "$report" "$RUNNER_TEMP/display-mode"
    touch "${report%.log}.start"
    echo "Guest timing: $variant (120 Hz, 1200x2608@3)"
    trace=frames
    if [[ $variant == paired ]]; then trace=frames,availability; fi
    status=0
    "${isolated[@]}" bash -c '
        report=$1; profile=$2; shift 2
        "$@" &
        guest=$!
        for ((i=0; i<180; i++)); do
            if [[ -s $report ]] && grep -q "^request=peak " "$report"; then
                if [[ $profile != paired ]] || grep -q "^availability=done$" "$report"; then exit 0; fi
            fi
            if ! kill -0 "$guest" 2>/dev/null; then wait "$guest"; exit $?; fi
            sleep 1
        done
        exit 124
      ' _ "$report" "$variant" "${kernel[@]}" "${opts[@]}" --log "$trace" --system-env CA_DISABLE_ASYNCHRONOUS=1 \
      --only SpringBoard --guest-env IDROID_PROBE_PANEL_HZ=120 \
      --guest-env "IDROID_PROBE_PROFILE=$variant" \
      --guest-env "DYLD_INSERT_LIBRARIES=/usr/libexec/$probe" /sbin/launchd >"$log" 2>&1 || status=$?
    grep -oE 'display query: [A-Za-z0-9 ,]+' "$log" | sort -u || :
    if [[ $variant == paired ]]; then
        grep -E '^availability: (Preferences|coreauthd|biometrickitd|cameracaptured) [a-zA-Z0-9 +\-]+$' "$log" | head -24 || :
    fi
    if [[ -s $report ]]; then
        grep -E '^(ready$|heartbeat=|screen_max=|display_[A-Za-z]+=|request=)' "$report" | head -25 || :
        grep -E '^availability=' "$report" || :
    fi
    if [[ $status != 0 ]] || ! grep -qs "^heartbeat=$beat " "$report" || ! grep -qs '^screen_max=' "$report" ||
       ! grep -qs '^request=default ' "$report" || ! grep -qs '^request=peak ' "$report"; then
        echo "::error::Incomplete SpringBoard timing sample for $variant (exit $status)"
        grep -E '^(ikernel: |unshare: |setpriv: )' "$log" | cut -c1-150 | tail -12 || :
        failed=1
    elif [[ $variant == paired ]]; then
        if grep -qs '^availability=.* available=1 ' "$report"; then
            echo "::error::An authentication policy was unexpectedly available on an empty guest"
            failed=1
        fi
        for policy in biometric owner; do
            for probe in 1 2; do
                if ! grep -qE "^availability=$probe available=0 .* policy=$policy$" "$report"; then
                    echo "::error::Missing capability result for $policy, attempt $probe"
                    failed=1
                fi
            done
        done
        for expected in '^screen_max=120 ' '^display_currentMode=120$' '^display_preferredMode=120$' '^display_minimumFrameDuration=2$'; do
            if ! grep -qE "$expected" "$report"; then
                echo "::error::Missing paired-clock mode readback: $expected"
                failed=1
            fi
        done
    fi
done
exit "$failed"
