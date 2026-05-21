# Migration — `@capgo/background-geolocation` → `@ajuarezso/capacitor-background-geolocation-firestore`

> ES version pending.

This guide is for projects already running `@capgo/background-geolocation` that want to switch to this plugin to fix background location loss on Android 14+ (and to stop paying the `@transistorsoft` license).

---

## 1. Why migrate

`@capgo/background-geolocation` (and every other free Capacitor background-geolocation plugin) delivers location updates **through the JS bridge**. The native foreground service keeps running, but on Android 14+ the WebView suspends JS execution as soon as the app goes to background. The native callbacks pile up internally and never reach JavaScript — meaning `BackgroundGeolocation.start(opts, cb)` stops firing `cb` until the user re-opens the app.

For a delivery app this is fatal: the customer sees the driver "frozen" the moment the driver locks the phone or switches apps.

This plugin keeps the same watcher API but adds `setFirestoreContext(...)`, which gives the native side a Firestore doc path + Firebase ID token. From that point on, **every location fix is written to Firestore directly from Java / Swift** using the Firebase SDK. The JS callback is still emitted (useful for the in-app map while the app is open) but it is no longer the source of truth — Firestore is.

Net effect: customer keeps seeing live location even with the driver's WebView fully suspended.

---

## 2. Before / After API comparison

| Concern | `@capgo/background-geolocation` (before) | `@ajuarezso/capacitor-background-geolocation-firestore` (after) |
|---|---|---|
| Import | `import { BackgroundGeolocation } from '@capgo/background-geolocation';` | `import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';` |
| Start watcher | `BackgroundGeolocation.start(opts, cb)` | `BackgroundGeolocationFirestore.start(opts, cb)` — same shape |
| Stop watcher | `BackgroundGeolocation.stop()` | `BackgroundGeolocationFirestore.stop()` |
| `StartOptions` fields | `backgroundTitle`, `backgroundMessage`, `requestPermissions`, `stale`, `distanceFilter` | identical |
| Callback shape | `(location, error) => void` with `latitude/longitude/accuracy/altitude/speed/bearing/time` | identical |
| Native Firestore writes | not supported — you write from JS via `updateDoc(...)` inside the callback | `setFirestoreContext({ docPath, projectId, idToken, ... })` — native writes from Java/Swift |
| Token refresh | n/a (JS handles it implicitly via Firebase Auth SDK) | call `setFirestoreContext(...)` again every ~50min with a fresh `getIdToken(true)` |
| Stop writing but keep watcher | n/a | `clearFirestoreContext()` |
| Diagnostic of native writes | n/a (JS owns the write) | `addListener('firestoreWrite', ...)` |

The watcher API is intentionally a drop-in replacement. The only new surface is the Firestore context calls.

---

## 3. Step-by-step migration

### Step 1 — Install the new plugin

```bash
npm install @ajuarezso/capacitor-background-geolocation-firestore
```

### Step 2 — Remove the old plugin

```bash
npm uninstall @capgo/background-geolocation
```

### Step 3 — Update imports

Find every reference and rename. In a typical Angular project there is one service that owns the watcher (e.g. `capacitor-geo.service.ts`). Find/replace:

```ts
// before
import { BackgroundGeolocation } from '@capgo/background-geolocation';

// after
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';
```

And every usage:

```ts
// before
await BackgroundGeolocation.start(opts, cb);
await BackgroundGeolocation.stop();

// after
await BackgroundGeolocationFirestore.start(opts, cb);
await BackgroundGeolocationFirestore.stop();
```

### Step 4 — Update the `start()` call

The `StartOptions` shape is the same. No code change required unless you want to clean up. Keep the platform-specific `distanceFilter`:

- **iOS:** `0` (`kCLDistanceFilterNone`) — required so iOS does not suspend the app in background and the blue pill stays visible.
- **Android:** `5` minimum — without it, FusedLocationProvider rate-limits as `blocked - too fast` once the app goes to background.

```ts
const isAndroid = Capacitor.getPlatform() === 'android';
await BackgroundGeolocationFirestore.start(
  {
    backgroundTitle: 'Master Pedidos — Entrega activa',
    backgroundMessage: 'Compartiendo tu ubicación con el cliente',
    requestPermissions: true,
    stale: false,
    distanceFilter: isAndroid ? 5 : 0,
  },
  (location, error) => {
    if (error || !location) return;
    // keep the JS callback for the in-app live map — it still fires while
    // the WebView is alive. Firestore writes happen natively regardless.
    this.handleLocation(driverId, location);
  },
);
```

### Step 5 — Add `setFirestoreContext`

This is the new piece. Call it **right after `start()`**, once you know the driver UID and the Firebase ID token. Pattern:

```ts
const user = getAuth().currentUser;
if (!user) throw new Error('Firebase Auth not ready — login before tracking');

const idToken = await user.getIdToken();

await BackgroundGeolocationFirestore.setFirestoreContext({
  docPath: `drivers/${driverId}`,
  locationField: 'currentLocation',       // optional, defaults to 'currentLocation'
  projectId: 'master-pedidos-empresas',   // Firebase project ID
  idToken,
  writeThresholdMeters: 20,               // native distance throttle
});
```

Then refresh the token before it expires (Firebase tokens last 1h):

```ts
// schedule a refresh every ~50min while the delivery is active
this.tokenRefreshTimer = setInterval(async () => {
  const fresh = await getAuth().currentUser?.getIdToken(true);
  if (!fresh) return;
  await BackgroundGeolocationFirestore.setFirestoreContext({
    docPath: `drivers/${driverId}`,
    projectId: 'master-pedidos-empresas',
    idToken: fresh,
    writeThresholdMeters: 20,
  });
}, 50 * 60 * 1000);
```

### Step 6 — Sync native projects

```bash
npx cap sync ios
npx cap sync android
```

This pulls the new pod / gradle module in and removes the old one. Verify:

- `ios/App/Podfile.lock` no longer references `CapgoBackgroundGeolocation`.
- `android/app/build.gradle` no longer references `@capgo/background-geolocation` capacitor module.

### Step 7 — Rebuild the native binary (no OTA)

This is a native change — **it cannot ship via Capgo / Capawesome live update**. The bundled web layer can OTA the JS call sites, but the Java/Swift code that actually writes to Firestore lives inside the IPA / APK.

```bash
# iPhone (physical device)
npm run deploy:iphone:no-ota

# Android device
npm run build:apk        # or build:aab for Play Store

# App Store / Play Store releases
npm run deploy:appstore  # iOS
npm run build:aab        # Android, then upload manually
```

Bump the binary version (`npm run version:patch`) before submitting to stores — otherwise the store rejects the upload.

---

## 4. New patterns (realistic examples)

### Start tracking when a delivery is accepted

```ts
async onDeliveryAccepted(driverId: string, destination: LatLng) {
  // 1. Watcher up (same as before)
  const isAndroid = Capacitor.getPlatform() === 'android';
  await BackgroundGeolocationFirestore.start(
    {
      backgroundTitle: 'Master Pedidos — Entrega activa',
      backgroundMessage: 'Compartiendo tu ubicación con el cliente',
      requestPermissions: true,
      stale: false,
      distanceFilter: isAndroid ? 5 : 0,
    },
    (location, err) => {
      if (err || !location) return;
      this.mapService.updateDriverPosition(
        { lat: location.latitude, lng: location.longitude },
        this.calculateBearing(this.lastPos, location),
      );
    },
  );

  // 2. Hand the Firestore target to native
  const user = getAuth().currentUser;
  if (!user) return;
  await BackgroundGeolocationFirestore.setFirestoreContext({
    docPath: `drivers/${driverId}`,
    projectId: 'master-pedidos-empresas',
    idToken: await user.getIdToken(),
    writeThresholdMeters: 20,
  });

  // 3. Schedule token refresh
  this.tokenRefreshTimer = setInterval(async () => {
    const fresh = await getAuth().currentUser?.getIdToken(true);
    if (!fresh) return;
    await BackgroundGeolocationFirestore.setFirestoreContext({
      docPath: `drivers/${driverId}`,
      projectId: 'master-pedidos-empresas',
      idToken: fresh,
      writeThresholdMeters: 20,
    });
  }, 50 * 60 * 1000);
}
```

### Stop tracking when delivery completes

```ts
async onDeliveryCompleted() {
  if (this.tokenRefreshTimer) {
    clearInterval(this.tokenRefreshTimer);
    this.tokenRefreshTimer = null;
  }
  await BackgroundGeolocationFirestore.clearFirestoreContext();
  await BackgroundGeolocationFirestore.stop();
}
```

`clearFirestoreContext()` is separate from `stop()` on purpose. If you want to keep the watcher alive (e.g. to keep the in-app map updating without burning Firestore writes), call only `clearFirestoreContext()`.

### Diagnostics — confirm native writes are happening

```ts
const handle = await BackgroundGeolocationFirestore.addListener(
  'firestoreWrite',
  ({ docPath, success, error }) => {
    if (success) console.log('[BG-LOC] native write ok →', docPath);
    else console.warn('[BG-LOC] native write FAILED →', docPath, error);
  },
);
// keep `handle` and call handle.remove() on stopTracking()
```

This is the cleanest way to validate the migration: with the old plugin you never knew if a background write happened (it didn't); with this one you get a stream of `firestoreWrite` events that keep ticking even while the WebView is suspended.

---

## 5. Common gotchas

### Firebase Auth must be ready BEFORE `setFirestoreContext`

`setFirestoreContext` requires a valid Firebase ID token. If you call it from a service constructor or an app-bootstrap path where `getAuth().currentUser` is still `null`, the call either throws or silently ships an empty token and every write is rejected by Firestore security rules.

Pattern: gate the call behind an explicit auth-ready signal (`authState` observable, `onAuthStateChanged`, or your app's user-loaded signal). Never start tracking from `ngOnInit` of the root component.

### Android — declare `FOREGROUND_SERVICE_LOCATION`

Android 14+ rejects foreground services with `foregroundServiceType="location"` unless the permission is declared. In `android/app/src/main/AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
```

Without `FOREGROUND_SERVICE_LOCATION` the service crashes on `startForeground()` at runtime on Android 14+ devices.

### iOS — Background Modes capability

In Xcode → target `App` → Signing & Capabilities → add **Background Modes** and check **Location updates**. This persists in `ios/App/App/App.entitlements` and `Info.plist`:

```xml
<key>UIBackgroundModes</key>
<array>
  <string>location</string>
  <string>fetch</string>
  <string>remote-notification</string>
</array>
```

Do **not** add `processing` unless you also declare `BGTaskSchedulerPermittedIdentifiers` — Apple rejects the upload with `Validation failed (409): Missing Info.plist value`.

Also required `Info.plist` keys:

```xml
<key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
<string>Need background location to share your position with the customer during deliveries.</string>
<key>NSLocationWhenInUseUsageDescription</key>
<string>Need location to share your position with the customer.</string>
```

### Firebase native SDKs must be reachable

This plugin writes through the native Firebase Firestore SDK, not the JS SDK. That means:

- **Android:** `android/app/google-services.json` must be present and the `com.google.gms.google-services` plugin applied in `android/app/build.gradle`. If you only initialized Firebase from JS, the native SDK has no config and writes will fail.
- **iOS:** `ios/App/App/GoogleService-Info.plist` must be present **and** added to the Xcode target (drag-and-drop is not enough — check it appears under "Copy Bundle Resources"). `FirebaseApp.configure()` must run inside `AppDelegate.application(_:didFinishLaunchingWithOptions:)`.

If you migrated to the JS Firebase SDK only and never set up the native side, you'll need to add both files now.

### `distanceFilter` is NOT the Firestore write threshold

Two different knobs:

- `StartOptions.distanceFilter` — minimum movement between **native location callbacks**. iOS = 0, Android ≥ 5.
- `FirestoreContextOptions.writeThresholdMeters` — minimum movement between **native Firestore writes**. Default 20m.

Keep them independent. The watcher fires often (every 1-2s on iOS with `distanceFilter: 0`); Firestore writes are throttled separately to keep document write costs predictable.

---

## 6. Rollback

If the migration breaks something (no writes, native crash, etc.), revert is straightforward — the old plugin still exists on npm:

```bash
npm uninstall @ajuarezso/capacitor-background-geolocation-firestore
npm install @capgo/background-geolocation
```

Then revert the service file (one find/replace) and:

```bash
npx cap sync ios
npx cap sync android
npm run deploy:iphone:no-ota   # or your equivalent rebuild path
```

Because this is a native rollback you need to rebuild the IPA/APK. The OTA channel cannot revert native code. Plan a quick patch release if you rolled out the new plugin to production before catching a regression.

If you want to keep the new plugin in place but disable native writes (e.g. temporarily, to confirm the bug is in this layer), call `clearFirestoreContext()` at start time and re-add the JS-side `updateDoc(...)` calls inside the watcher callback — the watcher still works as a plain `@capgo/background-geolocation` replacement.
