#!/usr/bin/env bash
set -euo pipefail

COMPONENT="com.rsos.ipcamera/.ControlActivity"
STATUS_FILE="/sdcard/ipcam/status.json"
ACTION_FILE="/sdcard/ipcam/last_action.json"

CAMERA=""
QUALITY=""
AUDIO=""
MUTE=""
LAN_ONLY=""
DEFAULT_TIMEOUT=""
UNBAN_ALL=""
UNBAN_IP=""
BAN_IP=""
TERMUX_ENABLED=""
SHOW_STATUS=false
AUTH=""
BASE_URL="http://127.0.0.1:4444"

usage() {
    cat <<'EOF'
Usage: ./ipcam_settings.sh [options]

Tweaks IP Camera settings directly from Termux via Android intents.
Run with no flags to open an interactive settings menu.

Options:
  -c, --camera <front|back|main|switch>  Set or toggle camera lens
  -q, --quality <eco|balanced|smooth|hd> Set video quality preset
  -a, --audio <true|false>               Enable/disable phone microphone streaming
  -m, --mute <true|false>                Mute/unmute phone speaker (Push-To-Talk output)
  -l, --lan-only <true|false>            Toggle LAN-only isolation flag
  -t, --default-timeout <minutes>        Default idle timeout in minutes (0 = unlimited)
      --unban-all                        Clear all banned client IPs
      --unban-ip <ip>                    Unban a specific client IP
      --ban-ip <ip>                      Ban a specific client IP
      --termux-enabled <true|false>      Allow/disallow Termux triggers (WARNING: false locks out scripts!)
  -s, --status                           Export and print current status JSON
      --auth <user:pass>                 Optional Basic Auth for live HTTP /api/status fallback
      --url <http://ip:port>             Base URL for HTTP fallback (default: http://127.0.0.1:4444)
  -h, --help                             Show this help message

Examples:
  ./ipcam_settings.sh --camera back --quality eco
  ./ipcam_settings.sh --mute true --default-timeout 10
  ./ipcam_settings.sh --unban-all
  ./ipcam_settings.sh --status --auth admin:admin
EOF
}

validate_bool() {
    local name="$1"
    local val="$2"
    case "$val" in
        true|false) ;;
        *) echo "Error: $name must be true or false." >&2; exit 1 ;;
    esac
}

print_status() {
    am start -n "$COMPONENT" --es action status >/dev/null
    sleep 1
    if [[ -r "$STATUS_FILE" ]]; then
        cat "$STATUS_FILE"
        echo
        return 0
    fi
    if [[ -n "$AUTH" ]] && command -v curl >/dev/null 2>&1; then
        curl -fsS -u "$AUTH" "${BASE_URL}/api/status"
        echo
        return 0
    fi
    echo "Status export intent sent. Scoped storage may restrict $STATUS_FILE on Android 11+."
    echo "Tip: Pass --auth user:pass (while streaming) to query ${BASE_URL}/api/status."
}

interactive_menu() {
    cat <<'EOF'
=== IP Camera Settings ===
  1) Switch camera (Front <-> Main)
  2) Set camera to Front
  3) Set camera to Main (Back)
  4) Quality: Eco 240p (8 fps, lowest data)
  5) Quality: Balanced 360p (12 fps)
  6) Quality: Smooth 480p (18 fps)
  7) Quality: HD 720p (15 fps)
  8) Mute phone speaker
  9) Unmute phone speaker
 10) Enable phone microphone
 11) Disable phone microphone
 12) Enable LAN-only flag
 13) Disable LAN-only flag
 14) Set default idle timeout (minutes, 0 = unlimited)
 15) Unban all client IPs
 16) Show status
  0) Exit
EOF
    read -r -p "Choose an option: " choice
    case "$choice" in
        1) CAMERA="switch" ;;
        2) CAMERA="front" ;;
        3) CAMERA="back" ;;
        4) QUALITY="eco" ;;
        5) QUALITY="balanced" ;;
        6) QUALITY="smooth" ;;
        7) QUALITY="hd" ;;
        8) MUTE="true" ;;
        9) MUTE="false" ;;
        10) AUDIO="true" ;;
        11) AUDIO="false" ;;
        12) LAN_ONLY="true" ;;
        13) LAN_ONLY="false" ;;
        14) read -r -p "Default idle timeout in minutes (0 = unlimited): " DEFAULT_TIMEOUT ;;
        15) UNBAN_ALL="true" ;;
        16) SHOW_STATUS=true ;;
        0) exit 0 ;;
        *) echo "Invalid choice." >&2; exit 1 ;;
    esac
}

if ! command -v am >/dev/null 2>&1; then
    echo "Error: 'am' command not found. Run this script inside Termux on Android." >&2
    exit 1
fi

if [[ $# -eq 0 ]]; then
    interactive_menu
fi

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
        -a|--audio)
            AUDIO="${2:?Missing value for $1}"
            shift 2
            ;;
        -m|--mute)
            MUTE="${2:?Missing value for $1}"
            shift 2
            ;;
        -l|--lan-only)
            LAN_ONLY="${2:?Missing value for $1}"
            shift 2
            ;;
        -t|--default-timeout)
            DEFAULT_TIMEOUT="${2:?Missing value for $1}"
            shift 2
            ;;
        --unban-all)
            UNBAN_ALL="true"
            shift
            ;;
        --unban-ip)
            UNBAN_IP="${2:?Missing value for $1}"
            shift 2
            ;;
        --ban-ip)
            BAN_IP="${2:?Missing value for $1}"
            shift 2
            ;;
        --termux-enabled)
            TERMUX_ENABLED="${2:?Missing value for $1}"
            shift 2
            ;;
        -s|--status)
            SHOW_STATUS=true
            shift
            ;;
        --auth)
            AUTH="${2:?Missing value for $1}"
            shift 2
            ;;
        --url)
            BASE_URL="${2:?Missing value for $1}"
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

ARGS=(start -n "$COMPONENT" --es action settings)
HAS_SETTING=false

if [[ -n "$CAMERA" ]]; then
    case "$CAMERA" in
        front|back|main|switch) ARGS+=(--es camera "$CAMERA"); HAS_SETTING=true ;;
        *) echo "Error: --camera must be front, back, main, or switch." >&2; exit 1 ;;
    esac
fi

if [[ -n "$QUALITY" ]]; then
    case "$QUALITY" in
        eco|balanced|smooth|hd) ARGS+=(--es quality "$QUALITY"); HAS_SETTING=true ;;
        *) echo "Error: --quality must be eco, balanced, smooth, or hd." >&2; exit 1 ;;
    esac
fi

if [[ -n "$AUDIO" ]]; then
    validate_bool "--audio" "$AUDIO"
    ARGS+=(--ez audio "$AUDIO")
    HAS_SETTING=true
fi

if [[ -n "$MUTE" ]]; then
    validate_bool "--mute" "$MUTE"
    ARGS+=(--ez mute "$MUTE")
    HAS_SETTING=true
fi

if [[ -n "$LAN_ONLY" ]]; then
    validate_bool "--lan-only" "$LAN_ONLY"
    ARGS+=(--ez lan_only "$LAN_ONLY")
    HAS_SETTING=true
fi

if [[ -n "$DEFAULT_TIMEOUT" ]]; then
    if ! [[ "$DEFAULT_TIMEOUT" =~ ^[0-9]+$ ]]; then
        echo "Error: --default-timeout must be a non-negative integer (minutes)." >&2
        exit 1
    fi
    ARGS+=(--ei default_timeout "$DEFAULT_TIMEOUT")
    HAS_SETTING=true
fi

if [[ -n "$UNBAN_ALL" ]]; then
    ARGS+=(--ez unban_all true)
    HAS_SETTING=true
fi

if [[ -n "$UNBAN_IP" ]]; then
    ARGS+=(--es unban_ip "$UNBAN_IP")
    HAS_SETTING=true
fi

if [[ -n "$BAN_IP" ]]; then
    ARGS+=(--es ban_ip "$BAN_IP")
    HAS_SETTING=true
fi

if [[ -n "$TERMUX_ENABLED" ]]; then
    validate_bool "--termux-enabled" "$TERMUX_ENABLED"
    if [[ "$TERMUX_ENABLED" == "false" ]]; then
        echo "Warning: disabling Termux triggers prevents these scripts from working until re-enabled in the app."
    fi
    ARGS+=(--ez termux_enabled "$TERMUX_ENABLED")
    HAS_SETTING=true
fi

if [[ "$HAS_SETTING" == true ]]; then
    am "${ARGS[@]}" >/dev/null
    sleep 1
    if [[ -r "$ACTION_FILE" ]]; then
        cat "$ACTION_FILE"
        echo
    else
        echo "Settings intent sent."
    fi
fi

if [[ "$SHOW_STATUS" == true ]]; then
    print_status
fi
