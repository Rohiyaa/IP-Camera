#!/usr/bin/env bash
set -euo pipefail

PACKAGE="com.rsos.ipcamera"
COMPONENT="${PACKAGE}/.ControlActivity"
INTERNAL_STATUS_FILE="/data/data/${PACKAGE}/files/status.json"
STATUS_FILE="/sdcard/ipcam/status.json"

CAMERA=""
QUALITY=""
TIMEOUT=""
AUDIO=""
WAIT_STATUS=true

usage() {
    cat <<'EOF'
Usage: ./start_ipcam.sh [options]

Starts the Android IP Camera foreground service on a rooted device (via su).
Works over SSH even when Termux is in the background or the screen is off.

Options:
  -c, --camera <front|back|main>         Camera lens (default: app default, front)
  -q, --quality <eco|balanced|smooth|hd> Video quality preset
  -t, --timeout <seconds>                Idle shutdown timeout in seconds (0 = unlimited)
  -a, --audio <true|false>               Enable or disable phone microphone capture
      --no-wait                          Do not wait to print status.json
  -h, --help                             Show this help message

Examples:
  ./start_ipcam.sh
  ./start_ipcam.sh --camera back --quality smooth --timeout 600
  ./start_ipcam.sh --camera front --quality eco --audio true --timeout 0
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

while [[ $# -gt 0 ]]; do
    case "$1" in
        -c|--camera)
            CAMERA="${2:?Missing value for $1}"
            shift 2
            ;;
        -q|--quality)
            QUALITY="${2:?Missing value for $1}"
            shift 2
            ;;
        -t|--timeout)
            TIMEOUT="${2:?Missing value for $1}"
            shift 2
            ;;
        -a|--audio)
            AUDIO="${2:?Missing value for $1}"
            shift 2
            ;;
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

ARGS=(start -n "$COMPONENT" --es action start)

if [[ -n "$CAMERA" ]]; then
    case "$CAMERA" in
        front|back|main) ARGS+=(--es camera "$CAMERA") ;;
        *) echo "Error: --camera must be front, back, or main." >&2; exit 1 ;;
    esac
fi

if [[ -n "$QUALITY" ]]; then
    case "$QUALITY" in
        eco|balanced|smooth|hd) ARGS+=(--es quality "$QUALITY") ;;
        *) echo "Error: --quality must be eco, balanced, smooth, or hd." >&2; exit 1 ;;
    esac
fi

if [[ -n "$TIMEOUT" ]]; then
    if ! [[ "$TIMEOUT" =~ ^[0-9]+$ ]]; then
        echo "Error: --timeout must be a non-negative integer (seconds)." >&2
        exit 1
    fi
    ARGS+=(--es timeout "$TIMEOUT")
fi

if [[ -n "$AUDIO" ]]; then
    case "$AUDIO" in
        true|false) ARGS+=(--ez audio "$AUDIO") ;;
        *) echo "Error: --audio must be true or false." >&2; exit 1 ;;
    esac
fi

echo "Starting IP Camera..."
run_am "${ARGS[@]}"

if [[ "$WAIT_STATUS" == true ]]; then
    sleep 2
    if status_json="$(read_app_json "$INTERNAL_STATUS_FILE" "$STATUS_FILE")"; then
        echo "Status:"
        printf '%s\n' "$status_json"
    else
        echo "Start intent sent. Open the app or check HTTP port 4444 / HTTPS port 4443."
    fi
else
    echo "Start intent sent."
fi
