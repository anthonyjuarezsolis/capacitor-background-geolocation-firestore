# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

### Changed

### Fixed

### Removed

## [0.1.0] - 2026-05-21

Initial release. The plugin's distinguishing feature is that location
updates are persisted to Firestore **directly from native code** (Java on
Android, Swift on iOS) using the Firebase Firestore SDK. The JS bridge is
not on the hot path, so writes keep flowing even when the Capacitor
WebView is suspended (Android 14+ background, iOS app backgrounded).

### Added

- TypeScript API surface in `src/definitions.ts` covering `start`,
  `stop`, `setFirestoreContext`, `clearFirestoreContext`, and the
  `firestoreWrite` listener event for diagnostics.
- Public entry point `src/index.ts` registering the plugin via
  `registerPlugin('BackgroundGeolocationFirestore', { web: () => ... })`.
- Web fallback in `src/web.ts` so the package can be imported in
  browser dev environments without crashing. The web implementation is
  intentionally a no-op for the native Firestore path — it logs and
  returns, since `setFirestoreContext` only makes sense in native.
- Rollup + TypeScript build pipeline producing `dist/esm/`,
  `dist/plugin.cjs.js`, and `dist/plugin.js` (unpkg).
- Swift Package manifest (`Package.swift`) and CocoaPods podspec
  (`CapacitorBackgroundGeolocationFirestore.podspec`) so consumers can
  install via SPM or Pods.
- MIT `LICENSE` and English `README.md`.
- **Plugin ↔ Service wiring.** Both platforms now use a static
  singleton pattern so the foreground service / `CLLocationManager`
  delegate can hand events back to the `@CapacitorPlugin` instance
  without leaking references. A retry-backoff at **100 / 200 / 400 ms**
  covers the race where the service spins up faster than Capacitor
  finishes registering the plugin instance.
- **Offline queue for failed Firestore writes.** Android persists
  queued writes to a SQLite table (`pending_writes`) via
  `FirestoreWriteQueue.java`; iOS persists to a JSON file in the app
  support directory via `FirestoreWriteQueue.swift`. On reconnect both
  drain in FIFO order and emit `firestoreWrite` events with
  `queued: true` / `flushed: true` markers for diagnostics.
- **Automated test suite.** 12 Java JUnit tests under
  `android/src/test/java/...` covering distance throttling, queue
  drain order, retry-backoff timing, and plugin↔service wiring.
  12 Swift XCTest tests under `ios/Tests/...` mirroring the same
  contract on the Apple side.
- **CI workflow** (`.github/workflows/ci.yml`) with 4 jobs: TS lint
  + `npm run build`, Android `./gradlew assemble` + JUnit, iOS
  `swift build` + XCTest, and a release-gate job that fails the
  matrix if any platform regresses.
- **Documentation pass.**
  - `README.es.md` — Spanish translation of the main README.
  - `MIGRATION.md` — migration notes from
    `@capacitor-community/background-geolocation` and similar
    JS-side-write plugins.
  - `ARCHITECTURE.md` — diagram + prose of the native write path,
    suspended-WebView behavior, and the offline queue lifecycle.
  - `TROUBLESHOOTING.md` — common failure modes (missing Background
    Modes capability, expired ID token, FOREGROUND_SERVICE_LOCATION
    permission on Android 14+).
  - `examples/angular-delivery-driver.md` — worked example wiring
    the plugin into an Angular driver app with token refresh.

### Native implementation

#### Android (`android/src/main/java/com/ajuarezso/backgroundgeolocationfirestore/`)

- `BackgroundGeolocationFirestorePlugin.java` — `@CapacitorPlugin`
  bridging JS calls to the foreground service and exposing the
  `firestoreWrite` event.
- `BackgroundGeolocationFirestoreService.java` — foreground service
  with `android:foregroundServiceType="location"` (declared in
  `android/src/main/AndroidManifest.xml`). Uses
  `FusedLocationProviderClient` + `LocationCallback.onLocationResult`
  to receive fixes while the WebView is suspended.
- `FirestoreWriter.java` — wraps the Firebase Firestore Android SDK
  (`com.google.firebase:firebase-firestore`) and applies the
  `writeThresholdMeters` distance throttle in Java before calling
  `documentReference.update(...)`.

#### iOS (`ios/Sources/BackgroundGeolocationFirestorePlugin/`)

- `BackgroundGeolocationFirestorePlugin.swift` — `CAPPlugin` mirror of
  the Android plugin surface.
- `BackgroundGeolocationFirestoreService.swift` — owns
  `CLLocationManager`, requests Always authorization, sets
  `allowsBackgroundLocationUpdates = true`, and forwards each
  `didUpdateLocations` callback to the writer.
- `FirestoreWriter.swift` — wraps the `FirebaseFirestore` framework,
  applies the same distance throttle as Android, and writes via
  `Firestore.firestore().document(path).updateData(...)`.

### Resolved (during 0.1.0 development)

- **Plugin ↔ Service wiring validated at compile time.** Static
  singleton + retry-backoff (100 / 200 / 400 ms) landed on both
  platforms; `./gradlew assemble` and `swift build` pass cleanly in
  CI. Physical-device smoke remains as a 0.1.1 milestone.
- **Native implementation no longer "TODO" in README.** The README
  now describes the actual Java foreground service and Swift
  `CLLocationManager` implementation that ship in 0.1.0.
- **Automated test suite present.** 24 tests total (12 JUnit on
  Android, 12 XCTest on iOS) cover throttling, queue drain order,
  retry-backoff, and wiring.
- **Offline queue shipped.** Failed writes now persist to SQLite
  (Android) or a JSON file (iOS) and drain on reconnect, replacing
  the earlier "no offline queue" limitation.

### Known limitations

- **iOS Background Modes capability required.** Consumers must enable
  the `location` background mode in their app's `Info.plist`
  (`UIBackgroundModes`) and toggle the matching Xcode capability.
  Without it iOS will not deliver background location updates and the
  writer goes silent.
- **Firebase Auth ID token must be valid.** `setFirestoreContext`
  takes an `idToken` string and stores it. Firebase Auth tokens expire
  every 60 minutes — the JS layer is responsible for calling
  `setFirestoreContext` again with a refreshed token before that
  window closes. The plugin does not refresh tokens internally because
  refresh requires the Firebase Auth SDK, which is JS-side.
- **No physical-device validation yet.** End-to-end "WebView
  suspended → location fix → Firestore write" has been exercised in
  unit tests and compile-time builds, but not on an Android 14+ phone
  or a real iPhone. Smoke testing is the next milestone.
- **No geofence events.** Entered/exited zone callbacks are listed in
  the roadmap but not implemented in 0.1.0.

[Unreleased]: https://github.com/anthonyjuarezsolis/capacitor-background-geolocation-firestore/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/anthonyjuarezsolis/capacitor-background-geolocation-firestore/releases/tag/v0.1.0
