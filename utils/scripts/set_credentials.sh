#!/usr/bin/env bash
set -euo pipefail

PACKAGE="com.rsos.ipcamera"
COMPONENT="${PACKAGE}/.ControlActivity"
INTERNAL_ACTION_FILE="/data/data/${PACKAGE}/files/last_action.json"
ACTION_FILE="/sdcard/ipcam/last_action.json"

CURRENT_PASS=""
NEW_USER=""
NEW_PASS=""

usage() {
    cat <<'EOF'
Usage: ./set_credentials.sh [options]

Changes the IP Camera HTTP/HTTPS/RTSP username and/or password on a rooted device (via su).
Works over SSH even when Termux is in the background or the screen is off.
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

require_root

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

run_am "${ARGS[@]}"
sleep 1

if action_json="$(read_app_json "$INTERNAL_ACTION_FILE" "$ACTION_FILE")"; then
    printf '%s\n' "$action_json"
else
    echo "Credential update intent sent. Check the app toast/UI to confirm."
fi
