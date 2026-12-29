#!/usr/bin/env bash
set -euo pipefail

PACKAGE="com.rsos.ipcamera"
COMPONENT="${PACKAGE}/.ControlActivity"
INTERNAL_STATUS_FILE="/data/data/${PACKAGE}/files/status.json"
STATUS_FILE="/sdcard/ipcam/status.json"

usage() {
    cat <<'EOF'
Usage: ./stop_ipcam.sh [options]

Stops the Android IP Camera foreground service on a rooted device (via su).
Works over SSH even when Termux is in the background or the screen is off.

Options:
      --no-wait   Do not wait to print status.json
  -h, --help      Show this help message
EOF
}

shell_quote() {
    local s="$1"
    printf "'%s'" "${s//\'/\'\\\'\'}"
}

require_root() {
    if [[ "$(id -u)" -ne 0 ]] && ! command -v su >/dev/null 2>&1; then
        echo "Error: root ('su') is required. Run this script as root or install su." >&2
        exit 1
    fi
}

run_root_cmd() {
    local cmd="$1"
    if [[ "$(id -u)" -eq 0 ]]; then
        /system/bin/sh -c "$cmd"
    else
        su -c "$cmd"
    fi
}

run_am() {
    local cmd='if [ -x /system/bin/am ]; then AM=/system/bin/am; else AM=am; fi; "$AM"'
    local arg
    for arg in "$@"; do
        cmd+=" $(shell_quote "$arg")"
    done

    local output
    if ! output="$(run_root_cmd "$cmd" 2>&1)"; then
        echo "Error: am command failed:" >&2
        echo "$output" >&2
        exit 1
    fi
    if [[ "$output" == *"Error:"* || "$output" == *"Error type"* || "$output" == *"Exception"* ]]; then
        echo "Error: am reported a failure:" >&2
        echo "$output" >&2
        exit 1
    fi
}

read_app_json() {
    local internal_file="$1"
    local fallback_file="$2"
    local q_internal
    q_internal="$(shell_quote "$internal_file")"
    if run_root_cmd "cat $q_internal" 2>/dev/null; then
        echo
        return 0
    fi
    if [[ -r "$fallback_file" ]]; then
        cat "$fallback_file"
        echo
        return 0
    fi
    local q_fallback
    q_fallback="$(shell_quote "$fallback_file")"
    if run_root_cmd "cat $q_fallback" 2>/dev/null; then
        echo
        return 0
    fi
    return 1
}

WAIT_STATUS=true

while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-wait)
            WAIT_STATUS=false
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
done

require_root

echo "Stopping IP Camera..."
run_am start -n "$COMPONENT" --es action stop

if [[ "$WAIT_STATUS" == true ]]; then
    sleep 1
    if status_json="$(read_app_json "$INTERNAL_STATUS_FILE" "$STATUS_FILE")"; then
        echo "Status:"
        printf '%s\n' "$status_json"
    else
        echo "Stop intent sent."
    fi
else
    echo "Stop intent sent."
fi
