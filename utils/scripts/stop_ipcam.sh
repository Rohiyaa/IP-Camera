#!/usr/bin/env bash
set -euo pipefail

COMPONENT="com.rsos.ipcamera/.ControlActivity"
STATUS_FILE="/sdcard/ipcam/status.json"

usage() {
    cat <<'EOF'
Usage: ./stop_ipcam.sh [options]

Stops the Android IP Camera foreground service from Termux.

Options:
      --no-wait   Do not wait to print status.json
  -h, --help      Show this help message
EOF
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

if ! command -v am >/dev/null 2>&1; then
    echo "Error: 'am' command not found. Run this script inside Termux on Android." >&2
    exit 1
fi

echo "Stopping IP Camera..."
am start -n "$COMPONENT" --es action stop >/dev/null

if [[ "$WAIT_STATUS" == true ]]; then
    sleep 1
    if [[ -r "$STATUS_FILE" ]]; then
        echo "Status ($STATUS_FILE):"
        cat "$STATUS_FILE"
        echo
    else
        echo "Stop intent sent."
    fi
else
    echo "Stop intent sent."
fi
