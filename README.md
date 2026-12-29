# Android IP Camera

A private, self-hosted Android IP camera with a dark web control console, two-way compressed voice audio, local HTTPS (for browser microphone Push-To-Talk), Tailscale/LAN support, adaptive video quality presets, idle-only auto-shutdown, and Termux bash scripts for headless control.

No cloud relay is required — video and audio stream directly from your phone over home Wi-Fi or your Tailscale mesh network.

---

## Screenshots

### Browser Control Console (PC over Tailscale)
Captured from the PC browser connected directly to a **Redmi Y3** over Tailscale (`http://<tailscale-ip>:4444/`), showing `Auto (Tailscale)` adapting down to `Eco 240p` at `23 KB/s`, live HUD telemetry, Two-Way Audio (`IMA-ADPCM`), System Status (`Idle Timer: Paused`), and the active session row.

![Browser Web Panel over Tailscale](docs/screenshots/browser_web_panel.png)

### Android Companion App (Redmi Y3 · Android 12)

| Stopped State | Live Streaming (Tailscale + HTTPS) | Security, Preferences & Clients |
| :---: | :---: | :---: |
| ![Android App Stopped](docs/screenshots/android_app_stopped.png) | ![Android App Live](docs/screenshots/android_app_live.png) | ![Android App Settings](docs/screenshots/android_app_settings.png) |

---

## Features

- **Browser Live Console (HTTP + HTTPS)**
  - Dual servers running side by side: plain **HTTP (`4444`)** for instant viewing with zero certificate warnings, and **HTTPS (`4443`)** with an on-device self-signed X.509v3 certificate (RSA-2048, TLS 1.2/1.3, SANs for LAN IP, Tailscale IP, `127.0.0.1`, and `localhost`) so browsers allow **`getUserMedia()` Push-To-Talk** over LAN and Tailscale.
  - Low-latency binary framed JPEG streaming (`/video/stream`) rendered to `<canvas>` with `createImageBitmap` and automatic stale-frame dropping (falls back automatically to `/video/mjpeg` if unsupported).
  - Live `fps · KB/s` telemetry badge, lens toggle, one-click snapshot download, fullscreen mode, **Pause Video (audio-only)** toggle, session management table, and toast feedback.
- **Front Camera Default & Live Switching**
  - Starts on the **front camera** by default and switches seamlessly between **Front** and **Main (Back)** from the browser, the Android app, or Termux.
- **Internet / Tailscale-Efficient Video Presets**
  - **Auto (Tailscale)** *(default in browser)*: automatically steps between `Eco`, `Balanced`, and `Smooth` based on measured FPS with zero camera rebind flicker.
  - **Eco 240p**: `320×240`, 8 fps, JPEG Q42 (lowest data).
  - **Balanced 360p** *(default on app)*: `480×360`, 12 fps, JPEG Q52.
  - **Smooth 480p**: `640×480`, 18 fps, JPEG Q58.
  - **HD 720p**: `1280×720`, 15 fps, JPEG Q64.
  - Reusable NV21/JPEG buffers, pre-encode FPS throttling, zero encoding when no video viewer is connected, `TCP_NODELAY`, and bounded 24 KB stream pipes prevent bufferbloat.
- **Low-Bandwidth Two-Way Audio (`IMA-ADPCM`)**
  - Self-contained framed 4-bit **IMA-ADPCM** codec (`~65 kbps` at 16 kHz voice, `~33 kbps` at 8 kHz data saver — 4×–8× smaller than raw 16 kHz PCM16). Every packet carries its own header (`predictor` + `stepIndex`) so dropped packets never cause static or desync.
  - **Phone Mic → Browser (Listen)**: `AudioRecord` captures only while a browser is listening (`Start Listening`). The browser decodes into a continuous 2-second circular ring buffer with a **320 ms jitter cushion**, linear resampling, underrun fade-out, volume slider, and live level meter. Works over both HTTP and HTTPS.
  - **Browser Mic → Phone Speaker (Push-To-Talk)**: downsamples, batches 128 ms ADPCM packets, uploads strictly sequentially (guaranteed in-order playback), ducks incoming phone-mic audio while talking to prevent feedback, and flushes trailing speech on release.
- **5-Minute Idle-Only Auto-Shutdown**
  - The countdown timer stays **paused and reset** while any HTTP/HTTPS viewer, active video/audio stream, or authenticated RTSP client is connected. It only counts down once zero devices are connected (configurable default in minutes; `0` = unlimited).
- **Security & Access Control**
  - Unified HTTP Basic Auth across HTTP, HTTPS, and RTSP (default: `admin` / `admin` — change immediately).
  - Missing `Authorization` headers do not penalize login attempts, while repeated invalid credentials ban the offending IP (clearable from the app via **Unban All IPs** or via Termux).
  - Dedicated **Allow Termux Trigger** switch gates all `ControlActivity` intents.
- **Auxiliary Local Discovery**
  - Basic RTSP listener on port `8554` (`rtsp://<ip>:8554/live`) and ONVIF WS-Discovery responder on UDP `3702`.

---

## Network Ports

| Protocol | Port | Purpose |
| :--- | :--- | :--- |
| HTTP | `4444` (TCP) | Web panel, framed video, MJPEG, snapshot, phone mic audio, API |
| HTTPS | `4443` (TCP) | Same web panel & API over local self-signed TLS (required for browser mic) |
| RTSP | `8554` (TCP) | RTSP control endpoint (`rtsp://<ip>:8554/live`) |
| ONVIF WS-Discovery | `3702` (UDP) | LAN multicast device discovery |

---

## Quick Start

### 1. Build & Install
Requires Android Studio or JDK 25 + Android SDK (`minSdk = 29`, `targetSdk = 37`).

```powershell
# Windows PowerShell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-25'
.\gradlew.bat testDebugUnitTest assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### 2. Grant Permissions & Start Streaming
1. Open **IP Camera** on the phone and grant **Camera** and **Microphone** permissions (plus Notifications on Android 13+).
2. Optionally choose a starting lens (**Front Camera** / **Main Camera**) and quality preset (**Eco**, **360p**, **480p**, **HD**).
3. Tap **START CAMERA STREAM**. The **Access Endpoints** box displays your active URLs:
   - `HTTP` / `HTTPS`: Local Wi-Fi / hotspot IPv4 addresses.
   - `TS` / `TS TLS`: Detected Tailscale IPv4 (`100.64.0.0/10` on `tun*` / `tailscale*` / `wg*` interfaces).
   - `Login`: Current username and password (default: `admin` / `admin`).
   - Tap **Copy URL** to copy the preferred reachable URL.

### 3. Open in Browser
- Navigate to `http://<phone-ip>:4444` (or `http://<tailscale-ip>:4444`).
- Enter your username and password in the browser's Basic Auth prompt.
  > **Note:** Avoid putting `user:pass@` directly in the address bar — modern browsers block relative `fetch()` requests from credentialed URLs.
- For **Push-To-Talk (browser microphone)**, click **Open HTTPS (...:4443)** inside the Talk panel and accept the locally generated self-signed certificate warning once (**Advanced → Proceed** in Chrome/Edge, or **Accept the Risk and Continue** in Firefox).

### Bandwidth & Tailscale Tips
- Use **Auto (Tailscale)** (default) or **Eco 240p + Data Saver 8 kHz (~33 kbps)** on weak mobile connections or Tailscale DERP relays.
- Click **Pause** on the video toolbar to drop into **audio-only** mode (~4–8 KB/s).

---

## Termux Bash Scripts (`utils/scripts/`)

Four ready-to-use scripts live under [`utils/scripts/`](utils/scripts/):

| Script | Description |
| :--- | :--- |
| [`start_ipcam.sh`](utils/scripts/start_ipcam.sh) | Start the IP Camera service with optional lens, quality, timeout, and audio flags |
| [`stop_ipcam.sh`](utils/scripts/stop_ipcam.sh) | Stop the IP Camera foreground service |
| [`set_credentials.sh`](utils/scripts/set_credentials.sh) | Change the username and/or password (hidden interactive prompts or flags) |
| [`ipcam_settings.sh`](utils/scripts/ipcam_settings.sh) | Tweak settings via flags or an interactive 16-option menu, and inspect status |

> Make sure **Allow Termux Trigger (am start)** is enabled in the app's **Preferences** card (enabled by default).

### Setup in Termux
Copy `utils/scripts/` onto the phone (e.g., `~/ipcam-scripts/`) and make the scripts executable:

```bash
chmod +x utils/scripts/*.sh
```

### 1. Start the IP Camera (`start_ipcam.sh`)
```bash
# Start with app defaults (front camera, balanced 360p, 5-min idle timeout)
./utils/scripts/start_ipcam.sh

# Start on main (back) camera, smooth 480p, 10-minute idle timeout
./utils/scripts/start_ipcam.sh --camera back --quality smooth --timeout 600

# Unlimited runtime (no idle shutdown), eco 240p, mic enabled
./utils/scripts/start_ipcam.sh --camera front --quality eco --audio true --timeout 0
```

Options: `-c/--camera <front|back|main>`, `-q/--quality <eco|balanced|smooth|hd>`, `-t/--timeout <seconds>`, `-a/--audio <true|false>`, `--no-wait`.

### 2. Stop the IP Camera (`stop_ipcam.sh`)
```bash
./utils/scripts/stop_ipcam.sh
```

Options: `--no-wait`.

### 3. Set / Change Username & Password (`set_credentials.sh`)
```bash
# Interactive (passwords are hidden while typing)
./utils/scripts/set_credentials.sh

# Non-interactive: change both username and password
./utils/scripts/set_credentials.sh --current admin --user mycam --pass 'Str0ng!Pass'

# Change password only (keeps existing username)
./utils/scripts/set_credentials.sh --current admin --pass 'NewPassword123'
```

Options: `-c/--current <password>`, `-u/--user <username>`, `-p/--pass <password>`.

### 4. Tweak Settings (`ipcam_settings.sh`)
```bash
# Open interactive menu
./utils/scripts/ipcam_settings.sh

# Switch lens and set Eco quality live
./utils/scripts/ipcam_settings.sh --camera switch --quality eco

# Mute phone speaker and set default idle timeout to 10 minutes (0 = unlimited)
./utils/scripts/ipcam_settings.sh --mute true --default-timeout 10

# Clear all banned IPs or unban/ban a single IP
./utils/scripts/ipcam_settings.sh --unban-all
./utils/scripts/ipcam_settings.sh --unban-ip <client-ip>
./utils/scripts/ipcam_settings.sh --ban-ip 192.168.1.99

# Toggle microphone capture or LAN-only flag
./utils/scripts/ipcam_settings.sh --audio false
./utils/scripts/ipcam_settings.sh --lan-only true

# Export status (pass --auth to query live HTTP /api/status on Android 11+)
./utils/scripts/ipcam_settings.sh --status --auth admin:admin
```

> **Android 11+ Scoped Storage note:** On Android 11+ (including LineageOS Android 12 on the Redmi Y3), scoped storage may prevent writing `/sdcard/ipcam/status.json` and `/sdcard/ipcam/last_action.json`. The scripts still apply all intents cleanly and support `--auth user:pass` on `ipcam_settings.sh --status` to read live JSON directly from `http://127.0.0.1:4444/api/status`.

> **Warning:** Passing `--termux-enabled false` disables all Termux scripts until you turn **Allow Termux Trigger** back on inside the Android app.

---

## HTTP / HTTPS API Reference

All endpoints except `/favicon.ico` require HTTP Basic Auth.

| Method & Path | Query Params / Body | Response |
| :--- | :--- | :--- |
| `GET /` or `/index.html` | — | Dark web control console HTML |
| `GET /video/stream` | — | Binary stream: `[uint32 BE len][JPEG bytes]` (drops stale frames) |
| `GET /video/mjpeg` | — | Standard `multipart/x-mixed-replace` MJPEG stream |
| `GET /video/snapshot.jpg` | — | Latest JPEG frame (`503` with `Retry-After: 1` while warming up) |
| `GET /audio/stream` | `codec=adpcm\|pcm`, `rate=16000\|8000` | Framed IMA-ADPCM packets (default) or raw PCM16 mono |
| `POST /audio/upload` | `codec=adpcm` or `samplerate=<Hz>` + binary body | Plays audio on phone speaker |
| `POST /api/camera/switch` | optional `facing=front\|back\|main` | `{"camera":"front"\|"back"}` |
| `POST /api/quality` | `preset=auto\|eco\|balanced\|smooth\|hd` | Active preset JSON (`preset`, `label`, `target_fps`, etc.) |
| `POST /api/mute` | `state=true\|false` | `{"muted":true\|false}` |
| `GET /api/status` | — | Live status, camera, quality, Tailscale IP, ports, mic, timer |
| `GET /api/sessions` | — | List of active client sessions (`ip`, `protocol`, `duration`) |
| `POST /api/sessions/disconnect` | `ip=<client-ip>` | Disconnects session and closes active video/audio streams |

---

## Project Structure

```text
app/src/main/java/com/rsos/ipcamera/
├── MainActivity.java              # Android dark console UI & controls
├── ControlActivity.java           # Exported Termux intent handler
├── audio/
│   ├── AudioMicEngine.java        # On-demand AudioRecord capture + ADPCM fan-out
│   ├── AudioSpeakerEngine.java    # AudioTrack playback for Push-To-Talk
│   └── ImaAdpcmCodec.java         # Framed 4-bit IMA-ADPCM codec + 2:1 downsampler
├── camera/
│   └── CameraManager.java         # CameraX front/back, presets, NV21 conversion/scaling
├── security/
│   ├── AuthManager.java           # Credentials, Basic Auth, IP ban tracking
│   └── LocalTlsCertificate.java   # On-device X.509v3 cert + PKCS12 keystore (LAN + TS SANs)
├── server/
│   ├── HttpWebServer.java         # Dual HTTP/HTTPS NanoHTTPD server + SessionRegistry
│   ├── ClientSession.java         # Session timestamps & protocol tracking
│   ├── RtspServer.java            # RTSP listener & active client counter
│   └── OnvifServer.java           # ONVIF WS-Discovery responder
├── service/
│   └── IpCameraService.java       # Foreground service, Tailscale detection, idle timer
└── status/
    └── StatusExporter.java        # JSON status & last_action exporter
app/src/main/res/raw/
└── web_panel.html                 # Self-contained browser control console
utils/scripts/
├── start_ipcam.sh                 # Start IP Camera from Termux
├── stop_ipcam.sh                  # Stop IP Camera from Termux
├── set_credentials.sh             # Change username/password from Termux
└── ipcam_settings.sh              # Tweak settings & inspect status from Termux
docs/screenshots/                  # Captured Redmi Y3 & browser screenshots
```

---

## Security Notes

- **Change the default credentials (`admin` / `admin`)** immediately via the app or `./utils/scripts/set_credentials.sh`.
- **Keep ports local or inside Tailscale**: do not forward ports `4444`, `4443`, or `8554` to the public internet, and disable router UPnP.
- **Passwords are never exported** to `status.json`, `last_action.json`, or `/api/status`.

---

## Tests

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-25'
.\gradlew.bat testDebugUnitTest --no-daemon --offline --console=plain
```

Unit tests in [`BrowserAccessUnitTest.java`](app/src/test/java/com/rsos/ipcamera/BrowserAccessUnitTest.java) cover IP normalization, padded/semi-planar YUV-to-NV21 conversion, aspect-preserving downscaling, IMA-ADPCM compression/SNR, Tailscale IP detection, idle countdown behavior, session pruning, X.509v3 SAN certificate generation, and a live NanoHTTPD TLS handshake.
