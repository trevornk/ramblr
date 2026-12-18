#!/bin/bash
set -euo pipefail

# The owner stages the debug APKs, mic permission and offline model on this AVD.
adb=(adb -s emulator-5576)
avd=$("${adb[@]}" emu avd name | tr -d '\r' | sed -n '1p')
[[ "$avd" == Ramblr429_ISOLATED ]] || { echo "Unexpected AVD: $avd" >&2; exit 1; }
airplane=$("${adb[@]}" shell settings get global airplane_mode_on | tr -d '\r')
wifi=$("${adb[@]}" shell cmd wifi status)
connectivity=$("${adb[@]}" shell dumpsys connectivity)
routes4=$("${adb[@]}" shell ip route show table all)
routes6=$("${adb[@]}" shell ip -6 route show table all)
[[ "$airplane" == 1 && "$wifi" == *"Wifi is disabled"* ]] ||
    { echo "Airplane mode and disabled Wi-Fi are required" >&2; exit 1; }
[[ "$connectivity" == *"Active default network: none"* ]] ||
    { echo "Could not verify that the AVD has no active default network" >&2; exit 1; }
# Android installs a sink route on dummy0 even when no transport is active.
routable_defaults=$(printf '%s\n%s\n' "$routes4" "$routes6" |
    awk '$1 == "default" && ($2 != "dev" || $3 != "dummy0")')
[[ -z "$routable_defaults" ]] || { echo "AVD has a routable default route" >&2; exit 1; }
echo "emulator-5576 $avd: airplane mode on, Wi-Fi disabled, no routable default network"

[[ "${1:-}" != --check ]] || exit 0
test=com.trevornk.ramblr.SelectionVoiceDeviceTest
if [[ "${1:-}" == --fixture ]]; then
    args=(-e class "$test#realAsrPreviewCancelAndApply" -e feedMic true)
else
    args=(-e class "$test")
fi
results=$(mktemp)
trap 'rm -f "$results"' EXIT
"${adb[@]}" shell am instrument -w -r "${args[@]}" \
    com.trevornk.ramblr.test/androidx.test.runner.AndroidJUnitRunner | tee "$results"
rg -q 'OK \([1-9][0-9]* tests?\)' "$results"
