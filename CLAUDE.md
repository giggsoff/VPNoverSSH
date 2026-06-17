# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Overview

VPN over SSH is an Android app (Java, package `ru.anton2319.vpnoverssh`) that provides a system-wide proxy without any extra server setup. It is the GUI equivalent of `ssh user@host -D 1080`: it opens an SSH dynamic port forward (a local SOCKS5 proxy) and then captures all device traffic into that proxy via the Android VPN Service API. Only TCP is tunneled — there is no UDP support without extra server-side setup (see README).

## Build & Test

```sh
./gradlew assembleDebug          # build debug APK
./gradlew assembleRelease        # build release APK (minify disabled, see app/build.gradle)
./gradlew installDebug           # build + install on a connected device/emulator
./gradlew test                   # JVM unit tests (app/src/test)
./gradlew connectedAndroidTest   # instrumented tests (needs device/emulator, app/src/androidTest)
./gradlew lint                   # Android lint
```

Toolchain constraints (must be present locally):
- Java 17 (`sourceCompatibility`/`targetCompatibility` = 17).
- Gradle 8.9 (wrapper), Android Gradle Plugin 8.7.3.
- `compileSdk`/`targetSdk` 35, `minSdk` 26.
- No NDK needed to build the app — `tun2socks.aar` ships prebuilt `.so` files. The NDK is only required to *rebuild* the AAR (see `tun2socks-aar/`), where r27+ is needed for 16 KB page alignment.

Because `targetSdk` is 35 (Android 15), the OS would force edge-to-edge layout; the app opts out via `android:windowOptOutEdgeToEdgeEnforcement=true` in both `res/values/themes.xml` and `res/values-night/themes.xml` (the layouts don't handle system-bar insets). Revisit if targeting SDK 36+, where that opt-out is removed.

The test files under `app/src/test` and `app/src/androidTest` are still the generated `ExampleUnitTest`/`ExampleInstrumentedTest` stubs — there is no real test coverage yet.

## Dependencies of note

- **tun2socks** (`app/libs/tun2socks.aar`, flatDir repo) — the native TCP/IP-stack ↔ SOCKS5 bridge. Exposes the `engine.Engine` / `engine.Key` Java API used in `SocksProxyService`. This is a vendored binary, not a Maven artifact, but it is **reproducible**: `tun2socks-aar/build.sh` regenerates it via `gomobile bind` of the `github.com/xjasonlyu/tun2socks/v2/engine` package (version pinned in `tun2socks-aar/go.mod`). The build passes `-extldflags=-Wl,-z,max-page-size=16384` so the native libs have 16 KB-aligned LOAD segments (required by Android 15+/16 KB-page devices; without it the OS shows a PageSizeMismatch warning). Needs Go, an NDK r27+, and `gomobile`/`gobind` (auto-installed by the script). The bound API only needs to keep the subset of `engine.Key` setters that `SocksProxyService` calls.
- **org.connectbot:sshlib** (`com.trilead.ssh2.*`) — the SSH client that creates the dynamic port forwarder.
- AmazingSpinner is pulled from JitPack; profile (de)serialization uses Gson.

## Architecture

The connect flow involves two **separate Android services** plus three singletons that hold shared runtime state across the activity/service boundary (Android services can't easily share object references otherwise).

### Connect/disconnect flow (driven by `MainActivity.startVpn`)
1. `VpnService.prepare()` — if consent is needed, launches the system dialog and returns early.
2. **`SshService`** (a plain `Service`) is started with connection details as Intent extras. On a background thread it connects via `com.trilead.ssh2.Connection`, authenticates (private key and/or password, see `initiateSSH`), and calls `createDynamicPortForwarder(<forwarder_port>)` to open a local SOCKS5 server (default port 1080, from the `forwarder_port` preference).
3. **`SocksProxyService`** (a `VpnService`) is started. It builds the TUN interface, then configures tun2socks (`engine.Key` → `engine.Engine.insert`/`start`) to forward all captured traffic to `socks5://127.0.0.1:<forwarder_port>`.
4. Disconnect interrupts the VPN thread; `SocksProxyService.onDestroy` also stops `SshService`. The whole lifecycle keys off `StatusInfo.isActive()`.

Both services run their work in a `Thread` that loops on `Thread.interrupted()`; **interrupting that thread is how a service is told to shut down** (see `newSshThread` / `newVpnThread`). Threads, connections, and the VPN file descriptor are stashed in singletons so the stopping code (often in a different component) can reach them.

### Singletons (`data/singleton/`) — shared mutable runtime state
- `StatusInfo` — `active` flag (source of truth for connected state) + the two service `Intent`s.
- `PortForward` — the SSH `Thread`, `Connection`, and `DynamicPortForwarder`.
- `SocksPersistent` — the VPN `Thread` and the `ParcelFileDescriptor` for the TUN interface.

### VPN routing & app filtering (`SocksProxyService`)
- **App selection**: if the `included_apps` preference set is non-empty, only those packages are routed (`addAllowedApplication`); otherwise everything except this app is routed (`addDisallowedApplication`) and a DNS server is added.
- **DNS exclusion**: the configured DNS resolver IP (`dns_resolver_ip`, default `1.1.1.1`) is excluded from the tunnel. On SDK 33+ this uses `excludeRoute`; on SDK 26–32 that API doesn't exist, so `addRoutesExcluding` manually computes a minimal set of CIDR routes covering the whole IPv4 space *except* the excluded IPs. The `ipATON`/`ipNTOA`/`getMaximumMask`/`subnetSize` helpers implement that subnet math — edit carefully, as bugs here silently break routing on older devices.

### Profiles & UI
- `SSHConnectionProfile` (`data/`) is the persisted connection model; `SSHConnectionProfileManager` (`data/utils/`) stores a list of them as `ssh_profiles.json` in app-private storage via Gson.
- Gson deserializes JSON into `LinkedTreeMap` rather than typed objects in several places; `SSHConnectionProfile.fromLinkedTreeMap` round-trips through JSON to recover a typed object. This pattern is intentional (see the candid comment in `SSHConnectionProfileManager`).
- `MainActivity` = profile spinner + connect button; `NewConnectionActivity` = add/edit a profile; `SettingsActivity` = preference screens defined in `res/xml/*_preferences.xml` (`forwarder_port`, `dns_resolver_ip`, `included_apps`, etc.). `AppInfoExtractor` / `AppInfoAdapter` build the installed-app picker for per-app routing.

### `src/main/java/javax/management/`
`MBeanException` and `ReflectionException` are hand-stubbed because BouncyCastle references `javax.management` classes that aren't part of the Android runtime. Don't delete them.
