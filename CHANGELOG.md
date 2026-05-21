# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

(intentionally empty for now)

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
- **Plugin ↔ Service wiring is freshly written and not yet exercised
  on a physical device.** The Java service compiles and the Swift
  service builds, but the end-to-end "WebView suspended → location
  fix → Firestore write" path has not been validated on an Android
  14+ phone or a real iPhone. Smoke testing is the next milestone.
- **No automated tests yet.** There is no unit, integration, or
  end-to-end test suite in the repo. Coverage will be added alongside
  the device-validation pass.
- **No offline queue.** If the device loses connectivity, writes will
  fail and are not retried. The Firebase SDK's own in-memory cache
  helps for short outages, but a durable SQLite-backed retry queue is
  on the roadmap.
- **No geofence events.** Entered/exited zone callbacks are listed in
  the roadmap but not implemented in 0.1.0.
- **README still labels Android/iOS native as "TODO".** That copy is
  out of date as of this release and will be refreshed in 0.1.1.

[Unreleased]: https://github.com/anthonyjuarezsolis/capacitor-background-geolocation-firestore/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/anthonyjuarezsolis/capacitor-background-geolocation-firestore/releases/tag/v0.1.0
