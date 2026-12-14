# Syncthing Integration Test Harness (Host ↔ Android)

This test harness builds a local host Syncthing binary (`:syncthing:buildHost`), manages its lifecycle via a Gradle `BuildService` (`HostSyncthingService` implementing `AutoCloseable`), and connects it to the Android app completely offline.

## Directory Structure

```text
app/src/androidTest/
├── host-config/                 # Host (PC) config (copied to app/build/syncthing-host/)
│   ├── cert.pem
│   ├── key.pem
│   └── config.xml
└── assets/android-config/       # Android config (copied by tests to app filesDir)
    ├── cert.pem
    ├── key.pem
    └── config.xml
```

## Generating Keys & Device IDs

Build the host binary first, then generate both key pairs and extract their Device IDs:

```bash
./gradlew :syncthing:buildHost

# Generate configs and key pairs
./syncthing/build/syncthing-host-bin/syncthing generate --home=app/src/androidTest/host-config
./syncthing/build/syncthing-host-bin/syncthing generate --home=app/src/androidTest/assets/android-config

# Print Device IDs
./syncthing/build/syncthing-host-bin/syncthing device-id --home=app/src/androidTest/host-config
./syncthing/build/syncthing-host-bin/syncthing device-id --home=app/src/androidTest/assets/android-config
```

*(On Windows, use `syncthing.exe`. If any `.syncthing.tmp.*` atomic-write temp files remain from an interrupted run, delete them—only `cert.pem`, `key.pem`, and `config.xml` should be committed.)*

---

## Port & API Key Mapping

| Side          | REST API (GUI)    | Sync (BEP)        | API Key                |
|:--------------|:------------------|:------------------|:-----------------------|
| **Host (PC)** | `127.0.0.1:18384` | `127.0.0.1:22011` | `test-host-api-key`    |
| **Android**   | `127.0.0.1:18385` | `127.0.0.1:22012` | `test-android-api-key` |

*   **Why `22011` / `22012`:** Syncthing-Fork defaults to `22000` (release) and `22001` (`.debug`). Using `22011`/`22012` avoids `Address already in use` conflicts with `adb reverse` when the app is installed/running on the device.
*   **Connectivity:** USB devices connect to the host via `127.0.0.1:22011` (`adb reverse`); emulators connect via `10.0.2.2:22011`.

---

## Required `config.xml` Changes

### Common (Both Files)
1.  Remove the top-level `<folder id="default" ...>` element so tests do not touch real user directories. Keep the `<defaults>` block intact—it only holds templates for newly created folders/devices.
2.  Disable external network discovery and relays inside `<options>` for deterministic, offline tests:
    ```xml
    <globalAnnounceEnabled>false</globalAnnounceEnabled>
    <localAnnounceEnabled>false</localAnnounceEnabled>
    <relaysEnabled>false</relaysEnabled>
    <natEnabled>false</natEnabled>
    ```

### Host (`app/src/androidTest/host-config/config.xml`)
*   **`<gui>`** (plain HTTP so health checks and tests do not need self-signed cert handling):
    ```xml
    <gui enabled="true" tls="false">
        <address>127.0.0.1:18384</address>
        <apikey>test-host-api-key</apikey>
    </gui>
    ```
*   **`<options>`** (dedicated BEP port instead of `default`):
    ```xml
    <listenAddress>tcp://127.0.0.1:22011</listenAddress>
    ```
*   **`<device>`** (pair with the Android peer):
    ```xml
    <device id="ANDROID_DEVICE_ID" name="AndroidTest" compression="metadata" introducer="false">
        <address>dynamic</address>
    </device>
    ```

### Android (`app/src/androidTest/assets/android-config/config.xml`)
*   **`<gui>`**:
    ```xml
    <gui enabled="true" tls="false">
        <address>127.0.0.1:18385</address>
        <apikey>test-android-api-key</apikey>
    </gui>
    ```
*   **`<options>`**:
    ```xml
    <listenAddress>tcp://127.0.0.1:22012</listenAddress>
    ```
*   **`<device>`** (pair with the host peer via both USB `adb reverse` and emulator loopback):
    ```xml
    <device id="HOST_DEVICE_ID" name="HostTest" compression="metadata" introducer="false">
        <address>tcp://127.0.0.1:22011</address>
        <address>tcp://10.0.2.2:22011</address>
    </device>
    ```

---

## Disabled Flags & CLI Options Reference

### `config.xml` Flags

| Option                  | Value   | Purpose                                                                                   |
|:------------------------|:--------|:------------------------------------------------------------------------------------------|
| `globalAnnounceEnabled` | `false` | Keeps tests offline and avoids contacting public discovery servers.                       |
| `localAnnounceEnabled`  | `false` | Prevents multicast discovery of unrelated Syncthing instances on the local Wi-Fi network. |
| `relaysEnabled`         | `false` | Forces direct local connections (`127.0.0.1` / `10.0.2.2`) instead of public relays.      |
| `natEnabled`            | `false` | Skips UPnP/NAT-PMP router port mapping noise and startup delays.                          |
| `gui tls`               | `false` | Uses plain HTTP for local REST API calls and health checks.                               |

### `syncthing serve` CLI Flags (in `HostSyncthingService`)

| Flag           | Purpose                                                                                                                                                                       |
|:---------------|:------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `--no-browser` | Prevents opening the Web UI in a browser on every test run.                                                                                                                   |
| `--no-restart` | Disables Syncthing's internal monitor wrapper so `ProcessBuilder` holds the actual daemon PID and `destroyForcibly()` cleanly terminates it without leaving zombie processes. |
| `--no-upgrade` | Disables automatic binary self-updates during test execution.                                                                                                                 |

**When to re-enable:** Standard sync, conflict, Doze mode, and service lifecycle tests should keep all of the above disabled. Only re-enable `gui tls="true"` for dedicated HTTPS/certificate tests, or `localAnnounceEnabled="true"` for physical-device LAN discovery tests. Never remove `--no-browser`, `--no-restart`, or `--no-upgrade`.

---

## Verification

```bash
./gradlew :app:startHostSyncthing
```

This builds the host binary (if out of date), launches the daemon, polls `http://127.0.0.1:18384/rest/noauth/health` until `200 OK`, configures `adb reverse` (`tcp:22011` and `tcp:18384`), and automatically stops the daemon and cleans up port forwarding when the Gradle build finishes via `HostSyncthingService.close()`.