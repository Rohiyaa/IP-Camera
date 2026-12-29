#!/usr/bin/env bash
set -euo pipefail

COMPONENT="com.rsos.ipcamera/.ControlActivity"
ACTION_FILE="/sdcard/ipcam/last_action.json"

CURRENT_PASS=""
NEW_USER=""
NEW_PASS=""

usage() {
    cat <<'EOF'
Usage: ./set_credentials.sh [options]

Changes the IP Camera HTTP/HTTPS/RTSP username and/or password from Termux.
If flags are omitted, the script prompts interactively (passwords are hidden).

Options:
  -c, --current <password>   Current password (default on fresh install: admin)
  -u, --user <username>      New username (optional; keeps current if omitted)
  -p, --pass <password>      New password (optional; keeps current if omitted)
  -h, --help                 Show this help message

Examples:
  ./set_credentials.sh
  ./set_credentials.sh --current admin --user camera --pass 'MyStr0ng!Pass'
  ./set_credentials.sh --current admin --pass 'OnlyNewPassword'
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -c|--current)
            CURRENT_PASS="${2:?Missing value for $1}"
            shift 2
            ;;
        -u|--user)
            NEW_USER="${2:?Missing value for $1}"
            shift 2
            ;;
        -p|--pass)
            NEW_PASS="${2:?Missing value for $1}"
            shift 2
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

if [[ -z "$CURRENT_PASS" ]]; then
    read -r -s -p "Current password: " CURRENT_PASS
    echo
fi

if [[ -z "$CURRENT_PASS" ]]; then
    echo "Error: Current password is required." >&2
    exit 1
fi

if [[ -z "$NEW_USER" && -z "$NEW_PASS" ]]; then
    read -r -p "New username (leave blank to keep current): " NEW_USER
    read -r -s -p "New password (leave blank to keep current): " NEW_PASS
    echo
    if [[ -n "$NEW_PASS" ]]; then
        read -r -s -p "Confirm new password: " CONFIRM_PASS
        echo
        if [[ "$NEW_PASS" != "$CONFIRM_PASS" ]]; then
            echo "Error: Passwords do not match." >&2
            exit 1
        fi
    fi
fi

if [[ -z "$NEW_USER" && -z "$NEW_PASS" ]]; then
    echo "Nothing to update: specify a new username, a new password, or both." >&2
    exit 1
fi

ARGS=(start -n "$COMPONENT" --es action credentials --es current_password "$CURRENT_PASS")
if [[ -n "$NEW_USER" ]]; then
    ARGS+=(--es username "$NEW_USER")
fi
if [[ -n "$NEW_PASS" ]]; then
    ARGS+=(--es password "$NEW_PASS")
fi

am "${ARGS[@]}" >/dev/null
sleep 1

if [[ -r "$ACTION_FILE" ]]; then
    cat "$ACTION_FILE"
    echo
else
    echo "Credential update intent sent. Check the app toast/UI to confirm."
fi
