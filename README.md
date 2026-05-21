# @ajuarezso/capacitor-background-geolocation-firestore

Capacitor plugin that combines background geolocation with **native Firestore writes**. The foreground service writes location updates directly to Firestore from native code (Java/Swift), bypassing the JS bridge — so location tracking keeps working even when the Capacitor WebView is suspended in Android 14+ background mode.

## Why this plugin exists

Standard Capacitor background-geolocation plugins (`@capgo/background-geolocation`, `@capacitor-community/background-geolocation`) all deliver location callbacks through the JS bridge. On Android 14+, when the app goes to background, the WebView suspends JS execution — the native service keeps running and queues callbacks, but they don't reach JS until the WebView resumes. The result: a delivery driver's app shows no location updates for the customer until the driver re-opens the app.

The only existing solution is `@transistorsoft/capacitor-background-geolocation` — commercial, ~$300/year. This plugin is the free open-source equivalent: it writes location updates **directly from Java/Swift** to Firestore using the Firebase SDK, without going through the JS bridge.

## Status

🚧 **Work in progress** — scaffold created, native implementation pending.

| Component | Status |
|---|---|
| TypeScript API + definitions | ✅ Done |
| Web fallback (browser dev) | ✅ Done |
| Package scaffold (npm/rollup/tsconfig) | ✅ Done |
| Android native (Java + Firebase Firestore SDK) | 🚧 TODO |
| iOS native (Swift + FirebaseFirestore framework) | 🚧 TODO |
| Authentication / ID token refresh | 🚧 TODO |
| Headless mode (survives WebView suspension) | 🚧 TODO |
| README ES | 🚧 TODO |

## API

```ts
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';

// 1. Start the watcher
await BackgroundGeolocationFirestore.start({
  backgroundTitle: 'My App — Delivery in progress',
  backgroundMessage: 'Sharing location with the customer',
  distanceFilter: 5,    // Android: 5m to avoid FusedLocation rate limit
  requestPermissions: true,
}, (location, error) => {
  if (location) console.log('Foreground tick:', location);
});

// 2. Configure native Firestore writes — bypasses JS bridge
await BackgroundGeolocationFirestore.setFirestoreContext({
  docPath: 'drivers/abc123',
  locationField: 'currentLocation',
  projectId: 'my-firebase-project',
  idToken: await user.getIdToken(),
  writeThresholdMeters: 20,
});

// 3. Refresh the ID token every ~50 minutes (tokens expire at 60min)
setInterval(async () => {
  await BackgroundGeolocationFirestore.setFirestoreContext({
    ...options,
    idToken: await user.getIdToken(true),
  });
}, 50 * 60 * 1000);

// 4. When done
await BackgroundGeolocationFirestore.clearFirestoreContext();
await BackgroundGeolocationFirestore.stop();
```

## How it works (planned implementation)

### Android

1. Foreground service with `android:foregroundServiceType="location"` (inherited from base plugin)
2. `LocationCallback.onLocationResult` triggers on every fix
3. Distance throttle in Java (default 20m write threshold)
4. Firebase Firestore Android SDK (`com.google.firebase:firebase-firestore`) writes the doc using the stored ID token
5. `notifyListeners("firestoreWrite", ...)` emits to JS for diagnostics — but the write succeeds regardless of JS state

### iOS

1. Background location authorization (Always)
2. `CLLocationManagerDelegate.locationManager(_:didUpdateLocations:)` triggers on every fix
3. Same throttle + Firebase Firestore iOS SDK pattern

### ID Token refresh

The JS layer must call `setFirestoreContext` again before the current token expires (Firebase Auth tokens last 1 hour). The plugin doesn't auto-refresh — that's the consumer's responsibility, because token refresh requires the Firebase Auth SDK which is JS-side.

## Roadmap

- [ ] Implement Android native (Java + Firebase Firestore SDK)
- [ ] Implement iOS native (Swift + FirebaseFirestore)
- [ ] SQLite queue for offline retries
- [ ] Geofence native events (entered/exited zone)
- [ ] Tests
- [ ] CI/CD via GitHub Actions
- [ ] Publish to npm

## License

MIT © Anthony Juarez Solis
