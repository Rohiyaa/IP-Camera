#!/usr/bin/env bash
set -euo pipefail

COMPONENT="com.rsos.ipcamera/.ControlActivity"
STATUS_FILE="/sdcard/ipcam/status.json"

CAMERA=""
QUALITY=""
TIMEOUT=""
AUDIO=""
WAIT_STATUS=true

usage() {
    cat <<'EOF'
Usage: ./start_ipcam.sh [options]

Starts the Android IP Camera foreground service from Termux.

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

if ! command -v am >/dev/null 2>&1; then
    echo "Error: 'am' command not found. Run this script inside Termux on Android." >&2
    exit 1
fi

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
am "${ARGS[@]}" >/dev/null

if [[ "$WAIT_STATUS" == true ]]; then
    sleep 2
    if [[ -r "$STATUS_FILE" ]]; then
        echo "Status ($STATUS_FILE):"
        cat "$STATUS_FILE"
        echo
    else
        echo "Start intent sent. Open the app or check HTTP port 4444 / HTTPS port 4443."
        echo "Tip: On Android 11+, scoped storage may block writing $STATUS_FILE."
    fi
else
    echo "Start intent sent."
fi
