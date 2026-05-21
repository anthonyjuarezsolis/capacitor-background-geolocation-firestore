# Troubleshooting — `@ajuarezso/capacitor-background-geolocation-firestore`

This guide covers the most common failure modes when running the plugin on a real device, plus the diagnostic steps that surface the root cause quickly. Symptoms appear in the order they normally show up during integration.

---

## Enabling verbose logging

Before diagnosing anything, turn on verbose logs on both platforms. Most issues are observable in the device log.

### Android (adb logcat)

The native side tags every log line with prefixes that all start with `BgGeo`. Filter on those:

```bash
# Plugin + service + Firestore writer (recommended catch-all)
adb logcat -v time | grep -E "BgGeoFirestore"

# Just the plugin bridge
adb logcat -v time | grep "BgGeoFirestorePlugin"

# Just the foreground service
adb logcat -v time | grep "BgGeoFirestoreService"

# Firebase Firestore SDK internal logs (very chatty)
adb shell setprop log.tag.Firestore DEBUG
adb logcat -v time | grep -E "Firestore|BgGeoFirestore"
```

Clear the buffer before reproducing so the output is scoped to the run you care about:

```bash
adb logcat -c && adb logcat -v time | grep BgGeoFirestore
```

### iOS (Console.app or `log stream`)

iOS does not have an `adb logcat` equivalent, but `log stream` works equivalently over USB:

```bash
# All plugin output for a connected device (replace UDID)
log stream --device --predicate 'subsystem CONTAINS "BackgroundGeolocationFirestore"' --level debug

# Or via Console.app:
# 1. Open Console.app on macOS
# 2. Select the connected iPhone in the sidebar
# 3. Filter the search field with: BackgroundGeolocationFirestore
# 4. Set "Action" → "Include Info Messages" and "Include Debug Messages"
```

For Firebase SDK chatter on iOS, append `-FIRDebugEnabled` to the scheme arguments in Xcode (`Product → Scheme → Edit Scheme → Run → Arguments Passed On Launch`).

### JS side

The plugin emits a `firestoreWrite` event for every successful native write. Subscribe to it from JS as a sanity check that writes are happening even when the WebView is suspended later:

```ts
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';

BackgroundGeolocationFirestore.addListener('firestoreWrite', (e) => {
  console.log('[bg-geo] wrote', e);
});
```

---

## 1. No location updates in background

**Symptom**: location updates arrive while the app is in foreground but stop within seconds of backgrounding. The customer-facing map shows a stale pin.

**Cause**: usually one of three things — the foreground service notification is not visible (the OS killed the service), the Firestore SDK never initialized on the native side, or the user is not signed in with Firebase Auth so writes are rejected.

**Fix**:

1. Tail the logs:
   ```bash
   adb logcat -c && adb logcat -v time | grep BgGeoFirestore
   ```
2. Background the app and confirm you see the persistent notification (`backgroundTitle` / `backgroundMessage` from the `start()` call) in the status bar. If it disappears, the service is being killed — see section 7 (Doze mode).
3. In the logcat output, look for one of these lines:
   - `service start intent dispatched` — confirms the JS `start()` reached native.
   - `service listener attached (attempt=N)` — confirms the singleton wire-up worked.
   - `Firestore context set for docPath=...` — confirms `setFirestoreContext()` ran.
   - `firestore write OK` (or equivalent) — confirms writes leave the device.
4. If you see `service start intent dispatched` but never `firestore write OK`, dump the current Firebase user from JS:
   ```ts
   import { getAuth } from 'firebase/auth';
   console.log(getAuth().currentUser?.uid);
   ```
   If it is `null`, log in first. The native writer uses the ID token you passed to `setFirestoreContext()`; if the user was signed out the token is invalid and Firestore rejects every write.

---

## 2. FusedLocation blocked — too fast

**Symptom**: Android logcat shows repeated `FusedLocation: rejected location update — frequency exceeds limit` or location updates simply stop arriving after a few seconds, even though the service is alive.

**Cause**: `distanceFilter: 0` on Android asks for updates on every tick. Google Play Services throttles apps that pull location too aggressively (the FusedLocationProvider rate limiter).

**Fix**:

1. Change the JS call:
   ```ts
   await BackgroundGeolocationFirestore.start({
     // ...
     distanceFilter: 5,   // meters — Android safe minimum
   });
   ```
2. Stop and restart the watcher so the new value takes effect — the value is read in `actuallyStart()` and passed to the service via `EXTRA_DISTANCE_FILTER`. Updating it without `stop() + start()` does nothing.
3. If you need finer granularity (e.g. delivery driver Snake animation), keep `distanceFilter: 5` but lower `writeThresholdMeters` in `setFirestoreContext()` — that throttle is enforced inside `FirestoreWriter`, not by Google Play Services.

> iOS handles this differently — keep `distanceFilter: 0` on iOS (see section 6).

---

## 3. Firestore writes never appear

**Symptom**: logs show `firestore write OK` (or you see no errors), but the Firestore document is unchanged in the console.

**Cause**: almost always one of (a) `getAuth().currentUser` is `null` when `setFirestoreContext()` ran, so the ID token is empty/expired; or (b) Firestore security rules block the write.

**Fix**:

1. Verify the current user exists right before the call:
   ```ts
   const user = getAuth().currentUser;
   if (!user) throw new Error('not signed in');
   await BackgroundGeolocationFirestore.setFirestoreContext({
     docPath: `drivers/${user.uid}`,
     locationField: 'currentLocation',
     projectId: 'my-firebase-project',
     idToken: await user.getIdToken(),
   });
   ```
2. Open the Firestore rules and confirm the write target is allowed. A common minimal rule for `drivers/{uid}.currentLocation`:
   ```
   match /drivers/{uid} {
     allow update: if request.auth != null
                   && request.auth.uid == uid
                   && request.resource.data.diff(resource.data).changedKeys().hasOnly(['currentLocation', 'updatedAt']);
   }
   ```
3. Refresh the ID token periodically. Firebase Auth tokens expire after 60 minutes; the plugin does not auto-refresh. Re-call `setFirestoreContext()` every ~50 minutes with `user.getIdToken(true)` (force refresh).
4. If you still see no document changes, hit the Firebase Console → Firestore → "Rules Playground" with a simulated write to confirm the rule path matches.

---

## 4. Service singleton null after 3 retries

**Symptom**: logcat shows:

```
W BgGeoFirestorePlugin: service singleton still null after 3 retries — JS callbacks disabled until next start
```

**Cause**: the foreground service never reached `onCreate()`, so its static `instance` field was never set. The two reasons this happens:

1. The `<service>` entry in `AndroidManifest.xml` is missing or its `android:name` does not match the actual class name of `BackgroundGeolocationFirestoreService`.
2. `POST_NOTIFICATIONS` permission is denied on Android 13+ — the service tries to call `startForeground()` with a notification and crashes silently before the singleton is published.

**Fix**:

1. Confirm the merged manifest in `android/app/build/intermediates/merged_manifest/debug/AndroidManifest.xml` contains:
   ```xml
   <service
     android:name="com.ajuarezso.backgroundgeolocationfirestore.BackgroundGeolocationFirestoreService"
     android:enabled="true"
     android:exported="false"
     android:foregroundServiceType="location" />
   ```
   If it is missing, run `npx cap sync android` and rebuild.
2. Check the notifications permission state from JS:
   ```ts
   const status = await BackgroundGeolocationFirestore.checkPermissions();
   console.log(status);
   ```
   If `notifications` is `denied`, prompt the user to enable notifications in system settings. The plugin requests `POST_NOTIFICATIONS` via its `@Permission(alias = "notifications")` declaration, but a previously denied permission requires manual user intervention.
3. Verify the service runtime error in logcat is not crashing `onCreate()`:
   ```bash
   adb logcat -v time | grep -E "AndroidRuntime|BgGeoFirestoreService"
   ```
   A `FATAL EXCEPTION` here is the real root cause; the "singleton null" warning is only a downstream symptom.

---

## 5. App crashes on start

**Symptom**: the app crashes immediately on cold start, before any UI renders. Logcat or Xcode console reports a Firebase initialization error.

**Cause**: the Firebase config file is missing from the native project, so `FirebaseApp.initializeApp(context)` throws.

**Fix (Android)**:

1. Place `google-services.json` at `android/app/google-services.json` (project root: the `android/app/` folder of the consumer app, not the plugin).
2. Confirm `android/app/build.gradle` applies the Google Services plugin:
   ```gradle
   apply plugin: 'com.google.gms.google-services'
   ```
3. Confirm `android/build.gradle` declares the classpath:
   ```gradle
   classpath 'com.google.gms:google-services:4.4.2'
   ```
4. Rebuild from clean: `cd android && ./gradlew clean && cd .. && npx cap sync android`.

**Fix (iOS)**:

1. Place `GoogleService-Info.plist` at `ios/App/App/GoogleService-Info.plist`.
2. Open the Xcode project and confirm the file is added to the `App` target (right-click → "Add Files to App…" → check the App target). If the file lives on disk but is not in the target, Xcode does not bundle it and the app crashes at launch.
3. In `AppDelegate.swift` ensure `FirebaseApp.configure()` runs in `application(_:didFinishLaunchingWithOptions:)`.
4. Clean build folder (`⇧⌘K`) and rebuild.

---

## 6. Blue pill disappears on iOS

**Symptom**: the iOS "blue pill" (the persistent location indicator at the top of the screen) appears for a few seconds, then vanishes while the app is backgrounded. Location updates stop.

**Cause**: iOS suspends apps that request distance-filtered location updates after the user moves less than the filter distance. With `distanceFilter > 0`, iOS interprets long idle periods as "the app does not need to be alive" and suspends it; the blue pill goes away with it.

**Fix**:

1. Always pass `distanceFilter: 0` on iOS. The plugin handles the platform difference at the JS layer if you split your config, or you can pass `0` for both platforms and rely on the native `writeThresholdMeters` (in `setFirestoreContext()`) for throttling:
   ```ts
   await BackgroundGeolocationFirestore.start({
     distanceFilter: 0,
     // ...
   });
   await BackgroundGeolocationFirestore.setFirestoreContext({
     writeThresholdMeters: 20,  // throttle Firestore writes, not iOS callbacks
     // ...
   });
   ```
2. Confirm `Info.plist` declares the always-authorization usage string and `UIBackgroundModes` includes `location`:
   ```xml
   <key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
   <string>We share your location with the customer during deliveries.</string>
   <key>UIBackgroundModes</key>
   <array>
     <string>location</string>
   </array>
   ```
3. Re-prompt for "Always" authorization if the user only granted "While Using". The blue pill requires Always authorization to remain persistent.

> The trade-off: with `distanceFilter: 0`, iOS calls `didUpdateLocations` constantly. The throttle in `FirestoreWriter` (`writeThresholdMeters`) prevents the write storm — Firestore writes only happen when the device has moved enough.

---

## 7. Doze mode kills tracking

**Symptom**: on Android, after the device has been stationary for ~15 minutes (screen off, no charger), the foreground service notification is still visible but no location updates arrive. As soon as the screen turns on, updates resume.

**Cause**: Android Doze mode aggressively suspends background tasks. The foreground service survives Doze, but if the CPU is not held awake the location callback fires far less frequently. Missing `WAKE_LOCK` permission makes this dramatically worse.

**Fix**:

1. Confirm the manifest declares the wake lock permission. This plugin already ships it in `android/src/main/AndroidManifest.xml`:
   ```xml
   <uses-permission android:name="android.permission.WAKE_LOCK" />
   ```
   If a consumer app overrode the manifest and stripped it, add it back.
2. Confirm the service is acquiring a `PARTIAL_WAKE_LOCK` in `onCreate()` and releasing it in `onDestroy()`. If you forked the plugin and removed the wake lock acquisition, restore it.
3. Ask the user to disable battery optimization for the app:
   - Android Settings → Apps → [Your app] → Battery → Unrestricted.
   - Or programmatically: open `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` from JS via a native bridge.
4. Validate with `adb shell dumpsys deviceidle`:
   ```bash
   adb shell dumpsys deviceidle force-idle
   adb logcat -v time | grep BgGeoFirestore
   ```
   This forces Doze mode for testing. If location updates continue at a reasonable cadence under forced idle, the wake lock is working.

---

## 8. "Cannot find 'FirestoreWriter' in scope" (Swift LSP)

**Symptom**: SourceKit-LSP (VSCode, Cursor, Sublime, Neovim) flags `FirestoreWriter` as undefined in the Swift plugin source, with a red squiggle. `xcodebuild` and Xcode itself compile cleanly.

**Cause**: false positive from SourceKit-LSP. The LSP resolves Swift modules through `compile_commands.json`, which does not exist for SwiftPM packages indexed through a Capacitor plugin. Only Xcode's native build system fully resolves the module graph.

**Fix**:

1. Ignore the LSP error if `xcodebuild` succeeds. Verify with:
   ```bash
   cd ios && xcodebuild -workspace App.xcworkspace -scheme App -configuration Debug -sdk iphonesimulator build
   ```
   If this returns success, the source is fine.
2. (Optional) Regenerate the LSP index by quitting and reopening the editor, or running the editor's "Restart language server" command.
3. Do not attempt to "fix" the error by adding redundant imports or stub classes — that breaks the real Xcode build. The compiler is the source of truth, not the LSP.

---

## 9. Plugin not detected by Capacitor

**Symptom**: at runtime the JS layer throws `"BackgroundGeolocationFirestore" plugin is not implemented on android` (or `ios`), even though `npm install @ajuarezso/capacitor-background-geolocation-firestore` succeeded.

**Cause**: `npx cap sync` did not register the plugin with the native project. Usually because the install happened after the last sync, or `node_modules/@ajuarezso/capacitor-background-geolocation-firestore` is a broken symlink (e.g. from `npm link` during local development).

**Fix**:

1. Verify the package exists and is not a broken symlink:
   ```bash
   ls -la node_modules/@ajuarezso/capacitor-background-geolocation-firestore
   cat node_modules/@ajuarezso/capacitor-background-geolocation-firestore/package.json | head -5
   ```
   If the second command fails, the install is broken — re-install:
   ```bash
   npm install @ajuarezso/capacitor-background-geolocation-firestore
   ```
2. Re-run `npx cap sync`:
   ```bash
   npx cap sync
   ```
   Confirm the output includes a line like `Found N Capacitor plugins for android` with this plugin listed.
3. On Android, confirm the plugin is registered in the generated `android/app/src/main/assets/capacitor.plugins.json`:
   ```bash
   grep BackgroundGeolocationFirestore android/app/src/main/assets/capacitor.plugins.json
   ```
   If missing, the plugin's `package.json` is missing the `capacitor` field — reinstall a fresh copy from npm.
4. On iOS, confirm the pod is in `ios/App/Podfile.lock`:
   ```bash
   grep BackgroundGeolocationFirestore ios/App/Podfile.lock
   ```
   If missing, run `cd ios/App && pod install`.
5. Rebuild and redeploy the native binary. Plugin registration is a native concern — an OTA web bundle does not pick up new native modules.
