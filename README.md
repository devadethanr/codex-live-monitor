# Agent Watch — Codex Live Monitor

An **unofficial, independent, read-only** Android home-screen widget for observing locally persisted Codex session updates. It has no ability to send prompts, stop or resume threads, run commands, or edit any Codex file.

## What it does

- Local Python service scans recent rollout JSONL files in CODEX_HOME/sessions (defaults to ~/.codex/sessions) and reads the session title index when available.
- Reads only documented/observed assistant-message and task lifecycle records for previews. No user prompt, tool output, private reasoning, API credential, project file, or raw transcript is intentionally exposed. Assistant text itself can contain sensitive material.
- Scrollable Android widget, explicit connection/last-check state, status and latest assistant preview for each recent session (first 100 rows; the app shows all returned sessions).
- A user-started foreground service uses authenticated HTTPS long polling (25-second idle heartbeat, immediate changed-row deltas). Host checks recent files about once/second, discovers new files about every five seconds, and rechecks old files every 15 seconds so resumed conversations reappear. Android refreshes widgets only on visible changes or a 60-second heartbeat; no wake lock, overlay or notification-listener permission.
- One updating notification shows the latest available preview and session status. Requests Android 16+ Live Update promotion with compact active-session text while work is reported active. The app opens the official promotion-permission settings, with standard app notification settings fallback. OEMs, including ColorOS, may deny promotion or suspend updates; there is no guaranteed proprietary OPPO Dynamic Island integration.
- No modification to Codex, no interaction with any running thread, no OpenAI API key, no analytics.

## Install the PC monitor

Requires Python 3.10+ and a locally running Codex app/CLI with rollout files. Clone the repository or download the source ZIP.

Windows PowerShell, from the repo. The native ChatGPT desktop Codex app shares the Windows Codex home at [`%USERPROFILE%\.codex`](https://learn.chatgpt.com/docs/app/windows). The watcher defaults there explicitly on Windows (unless `CODEX_HOME` is set), reads desktop and CLI rollouts without filtering by source, uses Windows shared-read/write/delete handles, and never opens a log for writing. No app restart is needed. A separate WSL Codex runtime may store its logs inside the Linux home; run the watcher where those rollouts exist or explicitly pass the accessible home.

```powershell
powershell -File .\scripts\install-windows.ps1
```

Linux/macOS:

```sh
sh scripts/install-unix.sh
```

Or without installation: `python3 host/monitor.py` (Windows: `python host/monitor.py`). Keep the terminal running. The service listens **only on 127.0.0.1:8765**; change the port with `--port` if needed. The app generates a random pairing token on first run, stored under ~/.codex-live-monitor/token. Copy it privately into the Android setup screen. Do not publish or send it anywhere else.

To display only generic titles/statuses and no assistant preview, use `--hide-previews` (Windows installer: `-HidePreviews`). To use an alternate host-side Codex home, pass `--codex-home PATH` to the Python script (Windows installer: `-CodexHome PATH`). An SSH-hosted Codex runtime generally needs the watcher on the machine that actually stores the rollouts.

### Connect securely

A private Tailscale tailnet with HTTPS Serve is recommended (install Tailscale on both PC and phone separately). Sign into the same tailnet; restrict tailnet access to your phone/user. **Do not use Funnel or port-forwarding.** Check `tailscale serve status` and choose an unused HTTPS port to avoid changing existing services. Example:

```sh
tailscale serve --bg --https=8443 http://127.0.0.1:8765
```

Use the private HTTPS origin printed by Serve, including its port, on the phone. Tailscale may require enabling HTTPS certificates. See [Serve documentation](https://tailscale.com/docs/reference/tailscale-cli/serve). TLS validation is not bypassed; HTTP endpoints are rejected. Pairing-token authentication protects the status endpoint even inside your tailnet.

Only the GET /v1/sessions endpoint exists. No workflow should expose the endpoint to the public internet. Pairing tokens and session titles/previews stay on your devices; the Android app stores its last snapshot privately in app storage and may display it on the home screen. Be mindful of people who can view your screen. Notification uses a redacted public version for lock screens; verify your OS settings. For no previews, use the host flag above.

## Android install and setup

- Android 12+ (API 31), targeting Android 16. Live Update promotion requires supporting Android versions and OEM settings.
- Build using Android Studio (open android/) with API 36 and Java 17, or with Gradle 8.13: `gradle -p android :app:assembleDebug`.
- GitHub Actions builds an installable **debug** APK as an artifact if CI succeeds. Debug APKs are for personal testing, not a store release; future CI runs may have different debug signing keys. For upgrades, sign your own release APK with a stable key.
- Install the APK on the phone, open Agent Watch once, paste the HTTPS origin and pairing token, grant notification permission, and press **Start monitoring**.
- Long press your home screen → Widgets → Agent Watch → resize as desired. The list scrolls. Open the notification to expand the newest update or tap the widget header for configuration.
- On ColorOS, allow background activity for Agent Watch and enable Live Alerts if available. Android's promotion and background delivery are not guaranteed. In Agent Watch use Enable Live Alerts / status chip to open the system permission page; also check ColorOS Live Alerts settings if the app is listed. No boot autostart is included; after reboot or force-stop, open Agent Watch and start monitoring again.
- Stop monitor stops only the independent Android service. Ctrl+C in the PC monitor terminal stops only the Python server.

## Status and known limitations

This is an early MVP. Working means a persisted start was observed without a subsequent known terminal event. Completed/failed/interrupted is shown only when recognized terminal records exist. Unknown is not treated as working; after 30 minutes with no observed file change, nonterminal statuses become stale. This is a best-effort observation rather than an authoritative agent connection. It doesn't stream individual tokens, and a running task may not write output immediately. On initial read only the last 512 KiB plus the first metadata line are parsed; long-running older tasks may have an unknown status. The default discovery window is 24 hours and can be enlarged with --recent-hours. Changes to Codex rollout schemas or platform storage locations may need adapter changes. Cloud-only threads on different machines aren't available unless the corresponding logs exist on this host. The current client pairs with one host at a time.

The widget and Live Alerts need real-device validation on your specific launcher and ColorOS version. No Android SDK is bundled. The host tests use entirely synthetic fixtures, including Windows-style desktop sessions. See [PERFORMANCE.md](PERFORMANCE.md) for cloud results and the separate native Windows / Android emulator CI workflow. Dev-only benchmark APK has an ephemeral test CA and must not be distributed. The foreground service is user-started and uses specialUse; publication on Google Play would require review. The running monitor consumes battery/network while enabled. There is no push broker or cloud storage.

## Development

```sh
python3 -m unittest discover -s tests -v
gradle -p android :app:assembleDebug :app:lintDebug
```

This project is not affiliated with OpenAI, OPPO or Tailscale. Codex is a product name used to describe compatibility.
