# Performance and compatibility validation

## Measured Linux cloud host

Python watcher process only; Linux x86_64 container. RSS sampled via /proc PID stat; process CPU seconds divided by wall-clock seconds (100% = one logical CPU). 1,000 synthetic rollout files, 100 recent, 20 active, one client. Fifteen seconds idle, then fifteen seconds with one public assistant message per second. Compare original 2s polling to the optimized version with 10s test heartbeat (production Android uses 25s).

| Metric | Original | Optimized |
|---|---:|---:|
| Idle CPU (% of one core) | 0.933 | 0.732 |
| Active CPU (% of one core) | 0.733 | 0.799 |
| Peak process RSS (MiB) | 19.25 | 19.50 |
| Idle response count | 8 | 1 |
| Idle response bytes | 96,800 | 78 |
| Active response count | 7 | 15 |
| Active response bytes | 84,361 | 2,987 |
| Active messages observed within test phase | 13/15 | 15/15 |
| Median observed message latency (seconds) | 1.836 | 0.878 |

Response bytes exclude request headers, TLS, TCP, and lower-layer overhead. Short timings are subject to phase alignment and normal OS variation; don't extrapolate into phone battery percentages.

Stress run: 5,000 synthetic files, 200 recent, 50 active. Peak RSS 26.34 MiB. Idle 2.198%, active 2.664% of one core; 15/15 synthetic updates observed. No user sessions accessed.

The original Python runtime is already lightweight; this change prioritizes fewer wakeups, network transfers, and notification/widget updates rather than a claimed RAM reduction. Host CPU during active updates isn't lower in this short trial (it processes more visible updates), while idle CPU and traffic improve.

## How to reproduce

```sh
python -m unittest discover -s tests -v
python benchmarks/host_benchmark.py --long-poll --seconds 15
python benchmarks/host_benchmark.py --long-poll --sessions 5000 --recent 200 --active 50 --seconds 15
```

Fourteen tests pass in the Linux workspace and on the native Windows GitHub Actions runner, including native Windows-style home resolution and rollouts, index names, read/appending, rotation, partial records, delta history, long-poll wakeup, and read-only API access. Windows-specific shared handle code was exercised successfully on GitHub Actions Windows. The same 1,000-file workload on that runner measured 26.44 MiB peak working set, 0.493% idle and 0.688% active CPU (one core), median 0.485s update latency, 13/13 generated updates observed. These are synthetic runner measurements, not an actual desktop-app integration test.

### Windows desktop

OpenAI's [Windows desktop documentation](https://learn.chatgpt.com/docs/app/windows) confirms native app and native CLI share %USERPROFILE%/.codex; WSL's separate home is not automatically shared. This implementation uses that location, supports CODEX_HOME override, and opens Windows files with shared read/write/delete access so the writer can continue or rotate. No actual Windows desktop Codex app is installed in the cloud workspace; verify against a new disposable test chat on the PC before claiming end-to-end compatibility.

### Android

The local Linux workspace does not have Android SDK, ADB, KVM or an attached phone. The GitHub Actions Android 16 emulator run passed: the normal APK installed/launched and was independently verified with apksigner, while the benchmark APK (same monitor implementation, isolated synthetic TLS endpoint) delivered all ten generated updates with UI closed and posted an ongoing notification. An Android emulator workflow is provided in .github/workflows/performance.yml, using a separate benchmark-only APK and ephemeral TLS CA. It starts the monitor with ten synthetic sessions, presses Home, measures Android process CPU ticks/PSS (or dumpsys CPU sample if process ticks unavailable), confirms new assistant previews arrive, and checks the monitor posts a notification. It does not benchmark the launcher's process or OPPO firmware.

| Android 16 AOSP emulator (10 synthetic sessions) | Idle | Active |
|---|---:|---:|
| CPU (% of one core, process ticks) | 1.015 | 0.893 |
| Peak process PSS (MiB) | 31.49 | 25.96 |
| Duration (seconds) | 31.53 | 30.24 |
| Verified generated messages | — | 10/10 |
| Median delivery latency (seconds) | — | 0.962 |

[Successful Android/Windows/Linux benchmark run](https://github.com/devadethanr/codex-live-monitor/actions/runs/49715517477), tested code commit 0c9cf7e7d16c7282b780d8e48d187c03cc79cae5. Real OPPO battery use, launcher/widget overhead and status-chip promotion still need physical-device validation. Never install the benchmark APK on a personal phone.

To run on an isolated cloud emulator:

```sh
python benchmarks/prepare_android_tls.py
gradle -p android :app:assembleBenchmark
python benchmarks/android_benchmark.py
```

The last command refuses physical devices, uses a local synthetic HTTPS endpoint and writes benchmarks/android-result.json. Use standard debug APK for normal use (no test CA). The workflow outputs benchmark metrics as a separate action artifact.

The ordinary app uses no continuous foreground UI refresh, wake lock, accessibility overlay, polling timer when long-poll is available, or third-party telemetry. Actual phone CPU, PSS and battery impact need a real-device measurement. Android's [Live Update APIs](https://developer.android.com/develop/ui/views/notifications/live-update) request a promoted ongoing notification with short critical text and expanded preview; ColorOS decides whether to show a compact chip and which styles are eligible. Live Alert permission is distinct from whether promotion is granted.
