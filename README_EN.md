<div align="center">

<h1>LocationSpoofer</h1>

<p>Android system-level location spoofing and wireless environment simulation framework based on KernelSU + LSPosed</p>

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL%20v3-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-green.svg)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0%2B-purple.svg)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Jetpack-Compose-4285F4.svg)](https://developer.android.com/jetpack/compose)
[![KernelSU](https://img.shields.io/badge/Root-KernelSU-orange.svg)](https://kernelsu.org)
[![LSPosed](https://img.shields.io/badge/LSPosed-API%20102%2B-purple.svg)](https://github.com/LSPosed/LSPosed)

[简体中文](README.md) | [English](README_EN.md)

</div>

---

> This repository is a modified version of [HuangZhuoRui/LocationSpoofer](https://github.com/HuangZhuoRui/LocationSpoofer) 3.0.0 (now archived), released separately from 4.0.0 on.
> Main changes: map / route keys are now entered by the user, Baidu and Google route planning with walking / driving modes,
> multi-ROM family adapters (HyperOS / ColorOS 16 / OriginOS and more), and simplified settings and UI. Downloads are on the [Releases](https://github.com/hub66613/LocationSpoofer/releases) page.

---

## Introduction

In modern Android risk control and anti-cheating environments, standard developer options ("Mock Location") have long been classified as a critical risk factor by commercial positioning and fraud detection SDKs (such as AMap Security, Tencent Positioning, Baidu Maps SDK, NetEase EasyShield, and enterprise attendance verification systems). These detection frameworks do not merely check the `isFromMockProvider` / `isMock` API flags; they actively collect and cross-verify ambient physical signals:

*   **Nearby Wi-Fi access points and BSSID lists** (cross-checked against global Wi-Fi fingerprint databases)
*   **Cellular base stations** (GSM / WCDMA / LTE / 5G NR cell identifiers and carrier profiles)
*   **Local Bluetooth BLE beacons**
*   **Underlying GNSS satellite constellations and visible ephemeris matrices**
*   **Accelerometer and step-counter hardware sensor linkage**
*   Time-series coordinate analysis (FFT and variance checks) to detect artificial static coordinates or deterministic linear trajectories.

**LocationSpoofer** is a **system-level virtual positioning and wireless environment simulation framework** engineered specifically to counter deep anti-cheating detections.
Powered by **KernelSU / APatch / Magisk** for root privileges and **LSPosed (libxposed API 102+)** to hook target processes in the Zygote stage, LocationSpoofer intercepts and fakes all positioning, wireless networking, and motion sensor API responses with physical fidelity. This guarantees that target apps obtain self-consistent, realistic location and radio fingerprints without detecting virtualization.

---

## Features

```
┌─────────────────────────────────────────────────────────────────────────┐
│                             LocationSpoofer                             │
│        System-Level Location & Wireless Environment Simulation          │
└─────────────────────────────────────────────────────────────────────────┘
        │                            │                            │
        ▼                            ▼                            ▼
  【Spatial & Physics】        【Radio & Sensors】            【Anti-Detection】
  • Triple Map Engine          • Wi-Fi Scan & Connection      • Xposed Stack Frame Scrubbing
  • WGS-84/GCJ-02/BD-09 Auto   • 2G-5G NR Cell Towers         • ClassLoader Isolation
  • Deterministic GPS Jitter   • BLE Beacons Filtering        • isFromMockProvider Erased
  • Gait Noise & Drift         • WiGLE / OpenCellID Import    • AppOps OP_MOCK_LOCATION Masked
  • Real Road Snapping         • Spatial IDW Interpolation    • Settings.Secure Key Override
  • Floating Joystick          • Step Counter Sensor Linkage  • MultiDex Dynamic DEX Hooking
```

### 1. Multi-Map Engines & Coordinate Adaptation
* **Triple Engine Support**: Natively integrates AMap 3D, Baidu Maps, and Google Maps for flexible worldwide POI search and road-network routing.
* **Bring your own map keys**: No AMap, Baidu or Google key is built in. Enter your own keys under "Settings → Map Configuration"; the package name and signing SHA1 can be copied from the top of that page. "Auto" picks AMap or Baidu based on which keys are filled in.
* **Route planning**: AMap, Baidu and Google (Routes API) can all plan real road routes, for walking or driving. The Google key entered in the app is used for route planning and Places search; Google Maps rendering itself needs a key written in at build time via `GOOGLE_MAPS_API_KEY`.
* **Smart Automatic Coordinate Adaptation (Smart Auto)**:
  * Native Android framework APIs consistently output standard `WGS-84` physical coordinates and satellite metadata;
  * Third-party map SDKs (AMap, Tencent, Baidu) and rendering layers (e.g., BaiduMap `MyLocationData` blue dot) automatically map to their respective coordinate systems (`GCJ-02` / `BD-09`), eliminating shifts and `(0.0, 0.0)` fallback pulls;
  * Supports manual per-app coordinate system overrides (`WGS-84`, `GCJ-02`, or `BD-09`).
* **Zero-Latency Computation**: Coordinate transformations are pre-computed in memory and fetched directly inside Xposed hooks, avoiding repeated trigonometric calculations in high-frequency callback loops.

### 2. GPS Physics Jitter & Gait Simulation
Real GPS receivers naturally output coordinates with white-noise characteristics caused by ionospheric delays, multipath reflections, and receiver thermal noise.
* **Deterministic Jitter (rewritten in 4.0.1)**: the old build sampled one random walk per process — system_server, each hooked app, and the NMEA channel each drew different offsets, so channels disagreed by meters at the same instant. The new engine is a **deterministic function of absolute time** (analytic sine superposition, no random state):
  * Slow drift (40–200 s period, ≈2.0 m peak): the track visibly swings ±2 m around the planned route (the shape of a real GPS track);
  * Medium-frequency wander (8–22 s, ≈0.9 m): the main source of the "jitter feel", wandering over seconds;
  * High-frequency irregular jitter (1.8–4 s, ≈0.4 m): combined with the 400 ms (2.5 Hz) delivery cadence, the position marker hops 2–3 times per second within a small area;
  * Composite vector RMS ≈0.9 m, peak ≤3.3 m — same magnitude as the self-reported accuracy of 1.5–3.5 m (the offset never leaves the accuracy circle);
  * At any instant, every process and every channel on the device computes **exactly the same** offset (cross-process / cross-channel consistency);
  * With `enable_jitter=false` the offset is always 0 and accuracy fixed at 2.2, consuming no random state.

* **Altitude & Accuracy (GDOP) Drift**: horizontal accuracy and altitude fluctuate dynamically (configurable via `altitude_variation_m`) to simulate changing satellite geometries and tropospheric delays.

* **Session Start Anchoring (SessionStartAnchor)**: route mode starts counting when the hook side first reads a new `start_timestamp` (elapsed time resets to zero), eliminating the start offset caused by the 1–2 s config publication delay being amplified by route integration.

### 3. Anti-Detection & MultiDex Hooking
* **Deep Stack Trace Scrubbing**: Dynamically filters `Throwable.getStackTrace` and `Thread.getStackTrace` to expunge calling frames matching `de.robv.android.xposed`, `io.github.libxposed`, `org.lsposed`, preventing anti-cheat SDKs from discovering hook frameworks in exception traces.
* **ClassLoader Isolation**: Hooks `Class.forName` and `ClassLoader.loadClass` to return `ClassNotFoundException` upon probing for known Xposed classes.
* **MultiDex Dynamic Awareness**: Intercepts `ClassLoader.loadClass` to dynamically detect and install hooks for positioning components loaded from secondary Dex files (e.g., `classes16.dex`), locked to the process host package name via `/proc/self/cmdline` to prevent in-app WebViews or plugins from corrupting the state.
* **Mock Flag Eraser**:
  * Forces `Location.isFromMockProvider()` and `Location.isMock()` to permanently return `false`;
  * Reflectively overwrites private fields `mMock` and `mIsFromMockProvider` inside `Location` instances to `false` and scrubs `mockLocation` flags from Extra Bundles;
  * Intercepts `AppOpsManager`'s `OP_MOCK_LOCATION (58)` checks to return `MODE_IGNORED (1)`;
  * Intercepts `Settings.Secure` queries for `mock_location` and `allow_mock_location` to return `0`;
  * Replaces test/mock providers in `LocationManager` and presents them as native `gps` signals.

### 4. Wi-Fi, Cell Tower & Bluetooth Simulation
* **On-Site Environment Scanner**: Background sweep utility scans and logs physical Wi-Fi APs (SSID/BSSID/RSSI/frequency/channel/standard), Cell Towers (GSM, WCDMA, CDMA, LTE, 5G NR configurations with MCC/MNC/LAC/CID/TAC/PCI/NCI and dBm signals), and BLE Bluetooth beacons.
* **Spatial Inverse Distance Weighting (IDW)**: As coordinates move along a path, the engine retrieves recorded points within 50 meters from the Room database and applies inverse square distance weights:

  $$w_i = \frac{1}{d_i^2}$$

  to smoothly interpolate Wi-Fi RSSI and cell dBm levels, avoiding abrupt signal jumps.
* **Fine-Grained Radio Management & Manual Override**:
  * Manually select specific Wi-Fi APs, cell towers, or Bluetooth beacons in "Manage Collected Data";
  * Edit Wi-Fi SSID, BSSID, RSSI, channel/band, encryption type and cell tower records;
  * Lock a specific environment snapshot from the home map; beyond the set range the interpolation resumes automatically.
* **Full Wireless API Coverage**:
  * Hooks `WifiManager.getScanResults()`, `getConnectionInfo()`, `getConfiguredNetworks()`, `getDhcpInfo()`;
  * Hooks `TelephonyManager.getAllCellInfo()`, `getCellLocation()`, `getNetworkOperator()`, `getServiceState()`, `getSignalStrength()`, `PhoneStateListener`, `TelephonyCallback`;
  * Identifies Wi-Fi vendors (TP-Link, Huawei, Xiaomi, Cisco, etc.) from the BSSID prefix (OUI).
* **Cloud WiGLE & OpenCellID Integration**: After entering tokens under "Features → Environment data → Environment Data Source Tokens", pulls real Wi-Fi and cell tower records around a coordinate and stores them locally for offline replay.
  * WiGLE: enter **Encoded for use** from your account page (Account → Show my token); the API name or the 32-character API token on its own cannot authenticate;
  * OpenCellID: enter the API key from your account page (starts with `pk.`);
  * Saving checks each token online and shows whether it is valid;
  * Every lookup reports its result: how many records were found, none nearby, token rejected, quota used up, or network error. Nothing is made up when no data is found.
* **Massive Data Spatial Indexing**: spatial indexing and pagination for efficient retrieval and storage of thousands of local and cloud radio records, keeping the UI and background scans smooth.

### 5. Satellite Matrix & NMEA Generation
* **GnssStatus Matrix Injection**: Hooks `GnssStatus` with the satellite count taken from the `satellite_count` config (4–32), laid out as a **GPS / BeiDou / GLONASS / Galileo four-constellation rotation** (single-source `GnssConstellationTable` template) — GPS and BeiDou constellations are both non-empty under any config (previously the first 12 satellites were all BeiDou, so apps that only counted the GPS constellation judged "no GPS signal"). Injects PRNs, signal-to-noise ratios (CNR), azimuths, elevations, and correct `usedInFix` flags.
* **NMEA Stream Rewrite (NmeaRewrite)**: Beyond RMC/GGA/GLL, the GSA (PRN/DOP) and GSV (visible satellites) sentences are also rewritten to match the simulated constellation — previously GSA/GSV passed through the real chip's data, which could reverse-engineer the real position and contradicted the spoofed picture. Sentences beyond the simulated ephemeris are dropped. System-side heartbeats build GGA/GSA/GSV from `GnssConstellationTable`, so all three stay consistent.
* **System-level GNSS fan-out rewrite**: For uid=1000 internal components (such as the Oplus satellite panel) and apps outside the scope, ephemeris and NMEA are rewritten in batch at the `GnssManagerService` / `GnssNmeaProvider` fan-out points (`GNSS_STATUS_DISPATCH` / `GNSS_NMEA_DISPATCH` components). The system_server NMEA rewrite is fail-closed throughout: unknown sentence types or rewrite failures blank the whole sentence rather than leaking real chip data.
* **Satellite Metadata Keep-Alive**: When dispatching `Location` objects to map SDKs, injects the four keys `satellites` / `satellites_in_view` / `satellites_used_in_fix` / `satellites_visible` into `getExtras()` with the same value taken from `satellite_count` (`coerceIn(4, 32)`) — the same source as GnssStatus and NMEA. This prevents map SDKs from discarding GPS signals due to a missing satellite lock, and avoids contradictions when an app cross-checks extras against GnssStatus.

### 6. Step Sensor & Motion Simulation
* **In-process Step Linkage**: Hooks `SensorManager`, taking over `Sensor.TYPE_STEP_COUNTER` (cumulative steps) and `Sensor.TYPE_STEP_DETECTOR` (step pulses); accelerometer events are rewritten into a synthetic gait waveform (compatible with obfuscated SDKs that count steps themselves).
* **Speed-to-Cadence Translation**: In walking/running route modes, steps increase smoothly based on simulated distance and stride length (`~0.7m/step`); on arrival or pause the cadence follows the speed gate to zero — no more "location stopped but steps keep climbing".

### 7. Route Planning & Traffic Light Simulation
* **Real Road Snapping**: Multi-point routing algorithms snap trajectories to physical streets, preventing straight-line navigation through buildings.
* **Traffic Light Waits**: Automatically identifies intersections and pauses for 15 seconds at traffic light nodes before resuming smooth acceleration.
* **Compose Floating Joystick**: Overlay joystick with speed controls (0 ~ 10 m/s) and steering damping adjustments for live manual navigation.

### 8. User Interface
* Built with Jetpack Compose, featuring frosted glass translucency, inner shadows, and damped drag interactions with a decoupled modular architecture.

### 9. Background Keep-Alive (new 2026-11-17, driven by ColorOS 16 field testing)

ColorOS/MIUI kill cached background processes within ~1 second of leaving the app (observed: process recycled ~1 s after backgrounding, location delivery gap of 54 s):

* **Path A (prevention)**: hooks the onCreate of target candidate services (AMap `APSService`, `RunLocationService`, `DaemonService`, etc.); as soon as the business starts a service, a silent foreground state is layered on top (IMPORTANCE_MIN) — a process holding an FGS is not reclaimed as Cached by the OS
* **Path B (idle self-pull)**: while the process is alive but idle, it self-starts a candidate service in-process and promotes it (15 s backoff, circuit-break after 3 failures)
* **Path C (revive after kill)**: after the process is killed, system_server (uid 1000, exempt from BG-FGS start checks) pulls the process back up, and the injected hook immediately fulfils the startForeground obligation (10 s rate limit + 30 s double-strike circuit breaker)
* **Pooled heartbeat thread**: single-tick 150 ms budget + 2 s frame-age drop — one frozen target no longer drags down location refreshes for other targets
* See [docs/FIELD-FIXES-2026-11-17.md](docs/FIELD-FIXES-2026-11-17.md) for the full field-debugging writeup

### 10. Diagnostics (Hook Status page)

* Every system process writes "which adapter was selected, which class each component found at which layer, how many overloads of each method were hooked, deployment exceptions" into `/data/system/locationspoofer_status.json`; the in-app "Run mode and adaptation → Hook Status" page displays it directly — no more exporting logcat to troubleshoot adaptation issues
* The `load_kind` field distinguishes initial / hot-reload (the key signal for "installed but not working" issues: hot reload does not replace the old dex already running in a process; the framework needs a reboot)

### 11. Satellite & Cell Alignment Fixes (2026-11-17)

* **One NMEA picture end to end**: GSA (PRN/DOP) and GSV (visible satellites) are rewritten to match the simulated constellation; when sentence order exceeds the simulated ephemeris or a sentence type is unrecognized, a fail-closed fallback applies (GSV keeps its structure with satellite rows blanked, other sentence types fall back to a same-type synthetic sentence, and as a last resort the whole sentence is blanked) — no failure path ever leaks real chip data;
* **Third satellite-count source eliminated**: spoofed `Location` extras no longer hardcode 20/20/18; the count now comes from the `satellite_count` config (`coerceIn(4, 32)`), written identically into all four keys and consistent with GnssStatus, NMEA and heartbeat fallbacks — with `satellite_count=10`, cross-checking extras, GnssStatus and NMEA yields the same number;
* **MIUI approximate-location outlets aligned with the main path**: the approximate location / approximate cell outlets for MIUI "approximate location" apps now gate on the caller — target apps always receive spoofed data (with mock_cell=false cells are suppressed to empty instead of leaking real cells), while non-target apps and system-internal components pass through real data, eliminating the contradiction of a target app covered by spoofed GPS while real cells expose the real city.

---

## System Architecture

Built on modern **MVVM + Clean Architecture**, split into 6 Gradle modules by responsibility:

| Module | Type | Responsibility |
|---|---|---|
| `app` | Android App | The host shell: `Application` / `MainActivity`, signing & packaging config, aggregates every module's Koin DI; only bundles the `xposed` module's artifact (the `LocationHooker` class and `META-INF/xposed/*` metadata) into the final APK for LSPosed to scan — it never calls that code directly |
| `app-ui` | Android Library | All Jetpack Compose UI: screens, dialogs, the custom "liquid glass" widget kit (`ui/liquid`), and the ViewModel layer |
| `service` | Android Library | The foreground service `SpoofingService`, the floating joystick `FloatingJoystickService`, boot-completed receivers, and other background/service-layer code |
| `xposed` | Android Library | The LSPosed/Xposed injection module itself: the `LocationHooker` entry point plus the hook implementations under `hooks/` and `hooks/network/` |
| `core-data` | Android Library | The data/domain layer shared by `app`, `app-ui`, and `service`: the Room database, repositories, and core utilities such as `ConfigManager`, `RootManager`, `EnvironmentScanner` |
| `core-geo` | Pure Kotlin/JVM | The only module in the project with no Android dependency: coordinate conversion, route geometry and the motion realism engine, plus the system detection rules shared by the hooks and the app (`vendor/`) |

Configuration is delivered as JSON through libxposed remote configuration; hooks read an in-memory snapshot:

```
┌─────────────────────────────────────────────────────────────────────────┐
│       LocationSpoofer Host Process (app/app-ui/service/core-data)       │
│  ┌─────────────────────────┐  ┌──────────────────────────────────────┐  │
│  │     Triple Map Engine   │  │          RouteStateMachine           │  │
│  │ (AMap / Baidu / Google) │  │     (IDLE / READY / RUN / PAUSE)     │  │
│  └────────────┬────────────┘  └──────────────────┬───────────────────┘  │
│               │                                  │                      │
│  ┌────────────▼──────────────────────────────────▼───────────────────┐  │
│  │                     ConfigManager (core-data)                     │  │
│  │     Serializes config + coord mappings, publishes via framework      │  │
│  └──────────────────────────────────┬────────────────────────────────┘  │
│  ┌──────────────────────────────────▼────────────────────────────────┐  │
│  │                     SpoofingService (service)                     │  │
│  │ Foreground service, floating joystick controller, gait/route calc │  │
│  └───────────────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────┬───────────────────────────────────┘
                                      │ (ConfigManager publishes remote preferences / remote files)
                                      ▼
              ┌─────────────────────────────────────────────────┐
              │ Framework-managed remote preferences / files │
              └────────────────────────┬────────────────────────┘
                                      │ (Framework notification -> background decode -> memory snapshot)
                                      ▼ LSPosed / libxposed (API 102+) Injection
┌─────────────────────────────────────────────────────────────────────────┐
│                           Target App Process                            │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                          LocationHooker                           │  │
│  │  - Location/GNSS: BaseLocationHooker, GnssStatusHooker, etc.      │  │
│  │  - Map SDKs: AMapHooker / BaiduMapHooker / TencentMapHooker       │  │
│  │  - hooks/network/: Wifi* / Cellular* / Bluetooth*Hooker etc.      │  │
│  │  - SensorStepHooker (steps) / AntiDetectionHooker (anti-detect)   │  │
│  └───────────────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────────────┘
```

> [!NOTE]
> **IPC Design Decision**:
> `ConfigManager` publishes complete JSON snapshots with `XposedService.getRemotePreferences()`. UTF-8 payloads larger than 128 KiB are written to immutable framework-managed remote files before their pointers are atomically published. No SELinux patches or public temporary configuration files are needed.
> Hooks load the initial snapshot during module initialization and subscribe to preference changes. Background decoding and normalization replace the memory cache; hook calls only read that cache. A background check of the preference snapshot retries early initialization failures every second. Motion delivery and service discovery retain a separate timer.
> Private app preferences retain the latest desired state. Failed publications retry automatically, and framework reconnection republishes that state, including the latest stop or pause. Successful framework publication triggers cleanup of legacy config files, probes, and scripts. The framework persists its own configuration; this is not an entirely disk-free design.
> The framework must implement remote configuration. Hook Status should show `libxposed:remote-preferences` or `libxposed:remote-file` with matching publication times across system processes.

### System Adaptation

The app hooks system services directly, and their internals differ between vendors and system versions, so each system needs to be adapted:

* [ADAPTATION_PROGRESS.md](ADAPTATION_PROGRESS.md): real-device verification status for each system and device (the in-app "Run mode and adaptation → Full adaptation progress" page shows this file);
* [vendor/README.md](xposed/src/main/java/com/vincenthzr/locationspoofer/xposed/hooks/vendor/README.md): the adaptation framework and the **complete checklist for adding a new system**;
* [xposed/ADAPTATION_GUIDE.md](xposed/ADAPTATION_GUIDE.md): how to locate internal system classes and methods on a real device, and how to troubleshoot with the in-app "Hook Status" page.

---

## Requirements

* **OS Version**: Android 8.0 (API 26) or higher.
* **Root Manager** (not needed in no-root mode): Root access is required (recommended: [**KernelSU**](https://kernelsu.org) / **APatch** / **Magisk**).
* **Xposed Framework** (not needed in no-root mode): Installed and enabled **LSPosed (API 102+)** or a compatible libxposed API 102+ environment.

---

## Quick Start

### 1. Install

Download the `arm64-v8a` (most phones) or `armeabi-v7a` (older 32-bit phones) APK from [Releases](https://github.com/hub66613/LocationSpoofer/releases).

Or build it yourself:

```bash
# 1. Clone the repository
git clone https://github.com/hub66613/LocationSpoofer.git

# 2. Build and install Debug APK
./gradlew installDebug

# Build a distributable APK only (use gradlew.bat on Windows)
./gradlew assembleDebug
```

This fork signs Debug / Release builds with the repo-local `local.keystore` (excluded by
`.gitignore`, so it does not ship with the source; a clean clone falls back to Gradle's
default debug signing, or configure your own via `keystore.properties`). AMap, Baidu and
Google Maps keys still need to be entered in the app under "Settings → Map Configuration"
(package name `com.lili679280.locationspoofer`).
Adaptation coverage and unverified items follow [ADAPTATION_PROGRESS.md](ADAPTATION_PROGRESS.md).

### 2. Activation
1. Open **KernelSU / APatch / Magisk** and grant Root permissions to LocationSpoofer.
2. Open **LSPosed Manager**, find **LocationSpoofer**, and **enable it**.
3. In the module's scope, check **System Framework, Phone and Bluetooth** (spoofing happens in system services, so individual apps don't need to be checked).
4. **Reboot** so the system services load the module. A reboot is only needed the first time (or after uninstalling and reinstalling); later in-place updates hot-reload automatically.
5. In the app, go to "Features → System-level spoofing" to spoof all apps or only selected apps. Step and accelerometer spoofing additionally require the fitness apps to be checked in the scope.

> [!NOTE]
> **Scope of spoofing**: this app itself, phone / emergency services and apps outside the list always get the real GPS. However, for Google Maps to work, Google Play services must be spoofed too,
> and it computes Android's "network" and "fused" locations — so an app outside the list that asks Google for its location still gets the spoofed position.
> (The native Android adapter removes the GMS exemption to cover the above scenario; whether vendor systems with their own location-fusion services do the same is decided per-vendor adapter — see the verified records in [ADAPTATION_PROGRESS.md](ADAPTATION_PROGRESS.md).)

### No-root mode
When the LSPosed module is not active, the app automatically uses no-root mode, which works through the system mock location API in Developer options. You can also force it under "Settings → Run mode and adaptation".

1. Enable Developer options (Settings → About phone, tap "Build number" 7 times).
2. In Developer options, tap "Select mock location app" and choose LocationSpoofer.
3. Return to the app and start fixed-point or route spoofing as usual.

Limits compared with Root mode:

* The system marks locations as mock, so apps that check it (DingTalk, WeCom, etc.) can tell;
* Every app receives the spoofed location; it cannot be limited to chosen apps;
* Wi-Fi, cell, Bluetooth, satellites and steps are not spoofed, and per-app coordinate systems have no effect;
* Phones such as vivo pause background apps, so AMap returns to the real location after a few seconds; allow high background power use for this app in the system battery settings;
* WeChat uses Tencent location and may not follow in no-root mode.

As in Root mode, stopping finds the real location through Baidu and spoofs there for a few seconds so Google Maps returns to it (needs a Baidu key).

### 3. Usage Scenarios

#### Fixed-Point Simulation & Environment Locking
1. Launch LocationSpoofer, pick a target location on the map.
2. In the bottom drawer, enable spoofing toggles: **Mock Wi-Fi**, **Mock Cell Tower**, **Mock Bluetooth**, **Mock Steps**, and **Enable Jitter**.
3. Tap "Start Simulation" to take over system GPS feeds.
4. To lock to a specific physical radio snapshot, tap the snapshot in "Manage Data".

#### Route Simulation
1. Switch to "Route Planning", mark waypoints on the road.
2. Select navigation mode (Loop / Round-trip / One-way) and speed class.
3. Turn on **"Use Real Route Planning"** (snaps to physical streets and inserts traffic light stops).
4. Tap "Start Simulation". You can toggle the floating joystick to fine-tune coordinates on-the-fly.

#### 🕵️‍♂️ Street Scanning & Custom Radio Fingerprints
1. Toggle **"Environment Map & Street Scan"** in Settings. Walk outdoors while the app silently records Wi-Fi, cell towers, and BLE signals.
2. Open "Manage Collected Data" to review, edit, or **manually customize** Wi-Fi (SSID, BSSID, RSSI) or cell records.
3. Export collected fingerprints as **JSON files** for backup or sharing.

#### 📍 Per-App Coordinate System Adaptation
* If an app experiences coordinate offsets:
  * Go to Settings -> Tap **"Configure App Coordinate System"**;
  * Add the target app's package name;
  * Set the coordinate system to `WGS-84`, `GCJ-02`, or `BD-09`. Hooks will translate coordinates automatically.

### 4. Automation (Tasker / MacroDroid)

Spoofing can be started or stopped with broadcasts sent to the app's package `com.lili679280.locationspoofer`:

| Action | Extra | Effect |
|---|---|---|
| `com.vincenthzr.locationspoofer.START` | int `favorite`: index in the favourites list, starting at 0 | Start fixed-point spoofing at that favourite |
| `com.vincenthzr.locationspoofer.STOP` | none | Stop spoofing, same as the notification's "Stop" |

> [!WARNING]
> These two broadcasts are protected by the custom signature-level permission `com.vincenthzr.locationspoofer.permission.CONTROL_SPOOFING`: the sender must hold that permission or the system silently drops the broadcast. Regular third-party apps cannot forge the signature, so spoofing can no longer be toggled imperceptibly; senders can only target your saved favourites, never arbitrary coordinates.

**Authorizing external automation apps**: a signature-level permission is granted only to apps signed with the same signing key as this project. If you need Tasker / MacroDroid or similar tools to keep controlling spoofing, sign your automation app with the same keystore configured in `keystore.properties` + `local.keystore`, or fork this project and reuse the `com.vincenthzr.locationspoofer.START` / `STOP` broadcasts in your automation app. Note: `adb shell pm grant` can only grant runtime permissions, never signature-level ones, so there is no command-line way to bypass the signature check.

---

## 🛠️ Tech Stack

* **Language**: 100% Kotlin
* **Module layout**: 6 Gradle modules — `app` / `app-ui` / `service` / `xposed` / `core-data` / `core-geo` (see [System Architecture](#system-architecture))
* **UI**: Jetpack Compose & Material Design 3, layered with the third-party [Miuix](https://github.com/miuix-kmp/miuix) library (`top.yukonga.miuix.kmp`) for its backdrop-blur primitives, on top of which a custom `ui/liquid` package (adapted from the open-source AndroidLiquidGlass / ILoveWork projects, Apache-2.0) implements the Liquid Glass floating bottom bar, lens/vibrancy effects, and damped-drag interactions
* **Dependency Injection**: Koin, split per module into `coreDataModule` / `serviceModule` / `viewModelModule`, aggregated by `appModules` in the `app` module
* **Local Storage**: Room Database (SQLite) + Spatial Indexing (in `core-data`)
* **Networking & Serialization**: OkHttp 4 + Kotlinx Serialization
* **Map SDKs**: AMap 3DMap SDK / BaiduMap SDK / Google Maps & Places SDK
* **Xposed Hooking**: LSPosed API 102+ / libxposed (Service mode); hook implementations live under `xposed`'s `hooks/` and `hooks/network/` packages

---

## ⚠️ Disclaimer

This program is intended **solely for educational, academic, and developer testing purposes** (such as debugging coordinate-dependent apps).
Do not use this tool for any illegal activities or violations of third-party agreements (including fake attendance checks, exam cheating, commercial fraud, etc.).
The author is not responsible for any banned accounts, data losses, legal issues, or other direct/indirect damages arising from the use of this software.

---

## 📜 License

This project is licensed under the [GNU General Public License v3.0](LICENSE).

```
Copyright (C) 2026 SuseOAA
Modifications Copyright (C) 2026 Lili679280
```
