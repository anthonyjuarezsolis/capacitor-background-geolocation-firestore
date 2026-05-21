# Architecture — `@ajuarezso/capacitor-background-geolocation-firestore`

A Capacitor 7 plugin that streams device location updates straight into Firebase
Firestore from native code (Java / Swift), so the canonical write path no longer
depends on the JS / WebView bridge being alive.

---

## 1. Problem statement

Capacitor apps that need to share a courier's live location with a backend
typically use one of these two patterns:

1. Run a JS interval (`setInterval` / RxJS) that reads `Geolocation.getCurrentPosition`
   and pushes the coord to Firestore from JS.
2. Use a generic background-geolocation plugin (Transistorsoft, Capgo, etc.)
   that delivers the location to JS via an event, and JS does the Firestore write.

Both rely on the JS bridge being alive when the location callback fires.

On **Android 14+** (API 34, SDK 34), the JS bridge inside Capacitor's WebView
is **aggressively suspended** the moment the app moves to background — even
when a foreground service is running and the location callback is firing
correctly at the native layer. Symptoms observed in production:

- Native `LocationCallback` fires every 1–2 s while the phone screen is off.
- The corresponding `notifyListeners(...)` over the JS bridge **never reaches
  the JS handler** until the user re-foregrounds the app.
- When the user finally opens the app, dozens of queued `resolve()` calls
  arrive at once — too late to be useful (the courier already finished the
  trip).

The same scenario on iOS is less severe (iOS keeps the WebView's JS context
warmer in background mode `location`), but still not bullet-proof under memory
pressure or after several minutes paused.

**This plugin solves the problem by moving the Firestore write into the native
code**, so the WebView's state is irrelevant. The location callback fires →
native code writes to Firestore via the Firebase SDK → done. The JS bridge is
still notified for diagnostics (UI updates, optimistic tracking on the map),
but it is **no longer on the critical path**.

---

## 2. High-level architecture

```
+---------------------------------------------------------------------------+
|                              JS / WebView                                  |
|                                                                            |
|   import { BackgroundGeolocationFirestore } from '@ajuarezso/...';         |
|                                                                            |
|   BackgroundGeolocationFirestore.setFirestoreContext({ docPath, ... });    |
|   BackgroundGeolocationFirestore.start({...}, (loc, err) => { ... });      |
+---------------------------------------+-----------------------------------+
                                        |
                                        |  Capacitor bridge (postMessage)
                                        |
+---------------------------------------v-----------------------------------+
|                              Native Plugin                                 |
|                                                                            |
|   Android: BackgroundGeolocationFirestorePlugin.java   (extends Plugin)    |
|   iOS:     BackgroundGeolocationFirestorePlugin.swift  (CAPPlugin)         |
|                                                                            |
|   - Validates / requests location permissions.                             |
|   - Retains the start() PluginCall with keepAlive=true.                    |
|   - Forwards setFirestoreContext() to FirestoreWriter singleton.           |
|   - Starts the native Service.                                             |
+---------------------------------------+-----------------------------------+
                                        |
                                        |  Android: Intent + static singleton
                                        |  iOS: direct method call (singleton)
                                        |
+---------------------------------------v-----------------------------------+
|                              Native Service                                |
|                                                                            |
|   Android: BackgroundGeolocationFirestoreService.java                      |
|            (Foreground Service + WakeLock + Notification)                  |
|   iOS:     BackgroundGeolocationFirestoreService.swift                     |
|            (CLLocationManager wrapper, UIBackgroundModes=location)         |
|                                                                            |
|   - Owns the location provider lifecycle.                                  |
|   - On each fix:                                                           |
|       1. FirestoreWriter.maybeWrite(location)   (canonical path)           |
|       2. listener.onLocation(location)          (diagnostic JS callback)   |
+--------------+----------------------------------------+-------------------+
               |                                        |
               |                                        |  delegate / listener
               |                                        |
+--------------v-------------------+    +---------------v-------------------+
|     FusedLocationProvider        |    |        FirestoreWriter            |
|     (Android — Google Play)      |    |                                   |
|                                  |    |   Android: FirestoreWriter.java   |
|     CLLocationManager            |    |   iOS:     FirestoreWriter.swift  |
|     (iOS — CoreLocation)         |    |                                   |
|                                  |    |   - docPath / locationField cfg   |
|     - Returns Location / CLLoc.  |    |   - lastWrittenLocation cache     |
|     - Honors distanceFilter.     |    |   - distance threshold check      |
+----------------------------------+    +---------------+-------------------+
                                                        |
                                                        |  FirebaseFirestore SDK
                                                        |  .document(path).set(..., merge)
                                                        |
                                        +---------------v-------------------+
                                        |        Firebase Firestore SDK     |
                                        |                                   |
                                        |   - Auth token refresh            |
                                        |   - Offline persistence queue     |
                                        |   - Exponential backoff retry     |
                                        |   - gRPC channel mgmt             |
                                        +---------------+-------------------+
                                                        |
                                                        |  HTTPS / gRPC
                                                        v
                                        +-----------------------------------+
                                        |   Firestore (Google Cloud)        |
                                        +-----------------------------------+
```

Key invariant: the **canonical write path (Service → FirestoreWriter → Firebase
SDK → Firestore) never touches the JS bridge**. The JS callback is fire-and-forget
telemetry.

---

## 3. Threading model

### Android

| Component | Thread | Notes |
|---|---|---|
| `BackgroundGeolocationFirestorePlugin.start()` | Main looper | Capacitor invokes plugin methods on main. |
| `Handler mainHandler` (retry-backoff) | Main looper | Used by `attachServiceListener(attempt)` to poll for the Service singleton at 100 / 200 / 400 ms. |
| `BackgroundGeolocationFirestoreService.LocationCallback` | Main looper | `fusedLocationClient.requestLocationUpdates(req, cb, Looper.getMainLooper())` is explicitly given the main looper, matching CoreLocation's behaviour on iOS for symmetry. |
| `FirestoreWriter.maybeWrite(...)` | Whatever calls it (main looper, since the callback runs there) | All public methods are `synchronized` — guards `docPath`, `locationField`, `thresholdMeters`, `lastWrittenLocation`. |
| `FirebaseFirestore.document(path).set(...)` | Caller thread to enqueue; SDK's internal worker thread to actually push over gRPC | `addOnSuccessListener` / `addOnFailureListener` callbacks return on main looper by default. |
| `WakeLock` (`PARTIAL_WAKE_LOCK`) | n/a | Held by the Service for up to 1 h max; re-acquired by location activity in practice. Prevents Doze from stopping the location callback. |

### iOS

| Component | Thread | Notes |
|---|---|---|
| `BackgroundGeolocationFirestorePlugin` Obj-C selectors | Main thread (CoreLocation requirement) | The plugin's `start/stop/setFirestoreContext` dispatch back to main if needed. |
| `BackgroundGeolocationFirestoreService.start(...)` / `stop()` | Main thread | Explicitly `DispatchQueue.main.async(execute: work)` when off-main. |
| `CLLocationManagerDelegate` callbacks | Main thread (per Apple docs) | `didUpdateLocations` is delivered on the queue the `CLLocationManager` was instantiated on — singleton is created on main → callback on main. |
| `FirestoreWriter` state mutation | Any thread (typically main) | Guarded with `os_unfair_lock_s` for low-overhead mutual exclusion (no priority inversion guarantees needed; non-recursive). Lock is released **before** dispatching to the Firebase SDK so the gRPC enqueue does not happen under the lock. |
| `Firestore.firestore().document(path).setData(...)` | Caller thread to enqueue; Firestore SDK's internal serial queue to perform the network write | Completion handler is delivered on the main thread by default. |

Both platforms follow the same discipline:

1. **Mutation of `FirestoreWriter` state is short and locked.**
2. **The actual Firebase SDK call happens with the lock released** — Firebase SDKs
   are thread-safe and run their own worker queue, so re-entering would only
   create contention.

---

## 4. State management

State is intentionally spread across three lifetimes (Plugin / Service /
FirestoreWriter) so that suspending or rebuilding one does not lose the others.

```
+-----------------------------------------------------------------------------+
| Lifetime                | Owner                       | State held          |
+-------------------------+-----------------------------+---------------------+
| Per JS call             | Plugin                      | savedStartCall      |
|                         |                             | pendingAuthCall iOS |
|                         |                             | mainHandler retries |
+-------------------------+-----------------------------+---------------------+
| Service lifecycle       | Service (Android instance   | LocationCallback    |
| (foreground service /   | static singleton; iOS class | CLLocationManager   |
| CLLocationManager)      | singleton)                  | WakeLock (Android)  |
|                         |                             | isRunning           |
+-------------------------+-----------------------------+---------------------+
| App-process lifetime    | FirestoreWriter singleton   | docPath             |
| (survives stop/start)   |                             | locationField       |
|                         |                             | thresholdMeters     |
|                         |                             | lastWrittenLocation |
+-----------------------------------------------------------------------------+
```

### Why three lifetimes

- The **Plugin** holds the `savedStartCall` only so it can keep emitting JS
  callbacks; if JS calls `stop()` we release the call and drop it.
- The **Service** owns the platform-specific location machinery. On Android
  the JVM `static` singleton is published in `onCreate()` and cleared in
  `onDestroy()` — that is the bridge the Plugin uses to register the
  diagnostic listener.
- The **FirestoreWriter** is decoupled from both. It can be configured
  before `start()`, after `start()`, or while paused. Its `lastWrittenLocation`
  survives a stop / start cycle, which means a re-start that happens within
  a few meters of the previous fix won't duplicate the write.

---

## 5. Plugin ↔ Service wiring

Each platform takes a different path to the same outcome — the Plugin must
hand a callback target to the Service so JS gets notified.

### Android — static singleton + retry-backoff

```java
// Plugin
ctx.startForegroundService(intent);   // fire-and-forget
attachServiceListener(0);             // poll for the Service singleton
```

```java
// Service
public static @Nullable BackgroundGeolocationFirestoreService instance;

@Override public void onCreate() {
    super.onCreate();
    instance = this;                  // publish
}
```

```java
// Plugin (recursive backoff)
private void attachServiceListener(int attempt) {
    BackgroundGeolocationFirestoreService svc =
        BackgroundGeolocationFirestoreService.instance;
    if (svc != null) { svc.setListener(serviceListener); return; }
    if (attempt >= 3) { Log.w(TAG, "give up"); return; }
    long delayMs = 100L * (long) Math.pow(2, attempt); // 100, 200, 400
    mainHandler.postDelayed(() -> attachServiceListener(attempt + 1), delayMs);
}
```

### Why not `bindService()` + `ServiceConnection`

`bindService()` is the textbook way to talk to a Service from an Android
component, and it would give us a strongly-typed `IBinder`. We chose the static
singleton instead for three reasons:

1. **Foreground service = single instance, app-process lifetime.** There is no
   scenario where a second instance of this Service exists. Binder routing is
   over-engineering for a 1-to-1 link.
2. **No IPC boundary.** The Plugin and the Service live in the same process,
   so the Binder marshal/unmarshal of the `Location` callback would burn CPU
   for no isolation benefit.
3. **Simpler lifecycle.** `bindService()` brings its own quirks
   (`onServiceDisconnected` not called when the Service is killed by OOM,
   automatic rebind only with `BIND_AUTO_CREATE`, …). A `static` field that the
   Service nulls in `onDestroy()` is observably simpler — fewer null-after-OOM
   cases to reason about.

The retry-backoff exists because `startForegroundService()` returns
immediately, but `onCreate()` (where we publish `instance = this`) happens
on the next main-looper turn. We retry at 100 / 200 / 400 ms — empirically
this attaches on the first or second attempt on every device we've tested.
If all three attempts fail, the **native Firestore write still works**; we
simply skip the diagnostic JS callbacks until the next `start()`.

### iOS — direct singleton

iOS does not have anything analogous to a foreground service or to
`bindService()`. The Plugin holds the Service singleton as a `lazy` property
and assigns itself as `delegate`. No backoff needed because there is no
Intent / process-boundary gap.

```swift
private lazy var service: BackgroundGeolocationFirestoreService = {
    let svc = BackgroundGeolocationFirestoreService()
    svc.delegate = self
    return svc
}()
```

The Service uses its own class-level `shared` singleton so that
`FirestoreWriter` and other code can address the same `CLLocationManager`
without re-instantiation.

---

## 6. Why Firebase SDK native and not REST

Initially we considered writing to Firestore via REST (`POST /v1/projects/.../databases/(default)/documents:commit`). The TS API even exposes
`projectId` and `idToken` for that path. We rejected it because the Firebase
SDK gives us four things for free that REST does not:

| Concern | Firebase SDK | REST |
|---|---|---|
| **Auth token refresh** | The SDK calls `FirebaseAuth.getInstance().getCurrentUser().getIdToken(true)` itself and stamps the request. | We would need to call `setFirestoreContext({ idToken })` again every <60 min from JS, then push the new token through the bridge. If the WebView is suspended, the token expires and writes start failing silently. |
| **Offline persistence** | Writes go into an on-disk queue and replay automatically when network returns. The Service can fire writes during a tunnel or elevator; they reach Firestore minutes later. | The plugin would need to implement its own outbox / SQLite queue + reconciliation. |
| **Exponential backoff retry** | Built-in for transient errors (5xx, network hiccup). | We'd write our own. |
| **gRPC channel + connection pooling** | Long-lived multiplexed channel; lower battery cost than spinning up TLS on every fix. | Every write = fresh HTTPS connection unless we keep-alive ourselves. |

Yes, it adds a few MB to the app binary (Firebase Firestore + dependencies),
but the host app already bundles Firebase for auth, FCM, and Firestore reads
in JS — so it is effectively zero marginal cost.

The TS `FirestoreContextOptions.projectId` and `idToken` fields are kept in
the API as **forward-compat hooks** in case a future variant needs the REST
path (e.g. on a stripped-down build that doesn't bundle the Firebase Android
/ iOS SDKs).

---

## 7. Sequence diagram — driver opens a delivery

```
Driver        DriverApp (JS)         Plugin (Native)        Service             FusedLocation/        FirestoreWriter        Firebase SDK         Firestore
                                                                                 CLLocationManager
  |                |                       |                  |                        |                      |                      |                 |
  | tap "Start"    |                       |                  |                        |                      |                      |                 |
  |--------------->|                       |                  |                        |                      |                      |                 |
  |                | setFirestoreContext({docPath:"drivers/abc", ...})              |                      |                      |                 |
  |                |---------------------->|                  |                        |                      |                      |                 |
  |                |                       | FirestoreWriter.setContext(...)        |                      |                      |                 |
  |                |                       |---------------------------------->|                                                   |                 |
  |                |                       |                  |                  | docPath=drivers/abc                              |                 |
  |                |                       |                  |                  | lastWrittenLocation=nil                          |                 |
  |                |                       |<----------------------------------|                                                   |                 |
  |                |<----------------------|                  |                        |                      |                      |                 |
  |                |                       |                  |                        |                      |                      |                 |
  |                | start({...}, cb)      |                  |                        |                      |                      |                 |
  |                |---------------------->|                  |                        |                      |                      |                 |
  |                |                       | check permission |                        |                      |                      |                 |
  |                |                       | startForegroundService / start()           |                      |                      |                 |
  |                |                       |----------------->|                        |                      |                      |                 |
  |                |                       |                  | onCreate / init        |                      |                      |                 |
  |                |                       |                  | acquireWakeLock        |                      |                      |                 |
  |                |                       |                  | showNotification(Android)                     |                      |                 |
  |                |                       |                  | requestLocationUpdates |                      |                      |                 |
  |                |                       |                  |----------------------->|                      |                      |                 |
  |                |                       | attachListener (retry-backoff Android)    |                      |                      |                 |
  |                |                       |----------------->|                        |                      |                      |                 |
  |                |                       |                  | setListener(plugin)    |                      |                      |                 |
  |                |                       |                  |                        |                      |                      |                 |
  |                |                       |                  |                        | onLocationResult /   |                      |                 |
  |                |                       |                  |                        | didUpdateLocations   |                      |                 |
  |                |                       |                  |<-----------------------|                      |                      |                 |
  |                |                       |                  | maybeWrite(loc)        |                      |                      |                 |
  |                |                       |                  |--------------------------------------------->|                      |                 |
  |                |                       |                  |                        |                      | shouldWrite? yes     |                 |
  |                |                       |                  |                        |                      | doc.set({lat,lng,..},|                 |
  |                |                       |                  |                        |                      |  merge:true)         |                 |
  |                |                       |                  |                        |                      |--------------------->|                 |
  |                |                       |                  |                        |                      |                      | enqueue write   |
  |                |                       |                  |                        |                      |                      | (offline queue, |
  |                |                       |                  |                        |                      |                      |  gRPC channel)  |
  |                |                       |                  |                        |                      |                      |---------------->|
  |                |                       |                  |                        |                      |                      | ack             |
  |                |                       |                  |                        |                      |                      |<----------------|
  |                |                       |                  |                        |                      | onSuccess log        |                 |
  |                |                       |                  |                        |                      |<---------------------|                 |
  |                |                       |                  | listener.onLocation(loc)                     |                      |                 |
  |                |                       |<-----------------|                        |                      |                      |                 |
  |                | cb(location)          |                  |                        |                      |                      |                 |
  |                |<----------------------|                  |                        |                      |                      |                 |
  |                | map polyline updates  |                  |                        |                      |                      |                 |
  |                |                       |                  |                        |                      |                      |                 |
  | screen off /   |                       |                  |                        |                      |                      |                 |
  | app to bg      |                       |                  |  (WebView JS suspended on Android 14+)                                                  |
  |                |     X X X X X X X X X X X X X X X X X X X|                        |                      |                      |                 |
  |                |                       |                  |  (next fix arrives)    |                      |                      |                 |
  |                |                       |                  |<-----------------------|                      |                      |                 |
  |                |                       |                  | maybeWrite(loc)        |                      |                      |                 |
  |                |                       |                  |--------------------------------------------->|                      |                 |
  |                |                       |                  |                        |                      | doc.set ...          |                 |
  |                |                       |                  |                        |                      |--------------------->|                 |
  |                |                       |                  |                        |                      |                      |---------------->|
  |                |                       |                  |                        |                      |                      | ack             |
  |                |                       |                  | listener.onLocation (queued — WebView dead)                                            |
  |                |                       |                  |                        |                      |                      |                 |
  | bring app back |                       |                  |                        |                      |                      |                 |
  | to foreground  |                       |                  |                        |                      |                      |                 |
  |--------------->|<-- queued resolve() flushes here, late, but data already in Firestore ----------------->|                      |                 |
```

The crucial detail: between "screen off" and "bring app back", **the JS layer
is dead but Firestore has every fix**. The customer's tracking map (driven by
`onSnapshot` on the same `drivers/abc` doc from the customer's app)
continues to update in real time.

---

## 8. Failure modes

| Failure | What happens | Recovery |
|---|---|---|
| **No network** | `FirestoreWriter.maybeWrite()` returns instantly; Firebase SDK enqueues the write in the on-disk persistence queue. `addOnFailureListener` is **not** invoked yet — the SDK considers a queued offline write to be "in progress", not failed. | When network returns, the SDK drains the queue oldest-first. Writes can land minutes or hours later with their original `serverTimestamp()` resolved at server time, not client time — `updatedAt` will reflect the moment the server received the replay. |
| **Firebase not initialized** | `FirebaseFirestore.getInstance()` throws `IllegalStateException` (Android) / fatal error (iOS) the first time `maybeWrite()` is called. | Host app **must** call `FirebaseApp.configure()` (iOS, in `AppDelegate`) or have `google-services` Gradle plugin wire it (Android, automatic via `firebase-firestore` dependency). The plugin does NOT call `FirebaseApp.configure()` itself, by design — it would conflict with the host app's `@capacitor-firebase/authentication` setup. |
| **No authenticated user** | If Firestore Security Rules require `request.auth != null`, the write fails with `PERMISSION_DENIED`. `addOnFailureListener` logs `"write FAILED ..."`. On iOS the completion handler fires the same way. | The plugin emits `firestoreWrite` with `success: false` and the error message — JS can react and re-login the user. Rules-failed writes are **not retried** by the SDK (it can tell from the error code that retrying won't help). |
| **Service killed by OOM (Android)** | `instance` is reset to `null` (only via `onDestroy()`); foreground services are very resilient to OOM, but a truly low-memory device or aggressive OEM Doze (Xiaomi, Huawei, etc.) may kill it. `START_STICKY` causes the system to attempt restart, but **with a null Intent** — meaning `EXTRA_BACKGROUND_TITLE`, `EXTRA_BACKGROUND_MESSAGE`, `EXTRA_DISTANCE_FILTER` are lost; the service starts with defaults. The Plugin's `savedStartCall` is also gone if the JS process was killed. | If the JS process survived, JS can call `start()` again and the Service comes back up. If both JS and Service died, the host app's `App` plugin can detect resume and re-issue `start()` from a saved Driver state in `localStorage`. The previously-set `FirestoreWriter` context is also gone — the host app must re-issue `setFirestoreContext()` first. |
| **App suspended / killed by iOS** | iOS does NOT auto-restart background-location apps the way Android does. With `UIBackgroundModes=location` and `distanceFilter=0`, the system keeps the app alive in background indefinitely as long as the blue pill is visible. If the user kills the app via app-switcher, location stops and nothing brings it back. | This is a CoreLocation limitation, not a plugin bug. Workaround: in `Info.plist` add region monitoring or significant-location-change as a secondary trigger — out of scope for this plugin (single-responsibility). |
| **App uninstalled mid-tracking** | Service and FirestoreWriter cease to exist on the device. The last `lat/lng` written remains in Firestore forever (or until a host-app TTL job cleans it up). | Host app side: implement a server-side TTL or a Cloud Function that marks a delivery as "lost contact" after N minutes without a fresh `updatedAt`. |
| **`docPath` not set when location fires** | `FirestoreWriter.shouldWrite()` short-circuits to `false`; nothing is written. Diagnostic JS callback still fires. | The host app must call `setFirestoreContext()` before or shortly after `start()`. The Plugin tolerates the inverse order — Service can already be emitting locations while `docPath` is unset; those fixes are silently dropped (by design). |
| **Distance below threshold** | Skip. Logged at debug level only. | Expected. The threshold is configurable (`writeThresholdMeters`, default 20 m). |
| **`thresholdMeters <= 0`** | Constructor / setter clamps to default 20 m to avoid a divide-by-zero or always-write degenerate case. | n/a — defensive code only. |
| **Idle iPhone with `distanceFilter > 0`** | iOS suspends the app because no callback fires for a while; the blue pill disappears. | The plugin defaults `distanceFilter` to `0` on iOS for exactly this reason (see `BackgroundGeolocationFirestorePlugin.swift` `actuallyStart`). |
| **Android 14+ background restrictions** | The whole point of the plugin — JS callbacks suspend; native Firestore writes do not. | No recovery needed; this is the designed behaviour. |

---

## 9. Comparison with alternatives

| Feature | This plugin (`@ajuarezso/...firestore`) | Capgo `@capgo/capacitor-background-geolocation` | TransistorSoft `react-native-background-geolocation` (Capacitor port) | Tracelet |
|---|---|---|---|---|
| **Native Firestore write** | YES — built-in, no JS bridge dependency | NO — emits JS event only | NO — emits JS event; uses its own HTTP sync endpoint | NO |
| **Android 14+ JS-suspend resilient** | YES (writes bypass WebView) | NO (relies on JS to forward the event) | Partial (their HTTP sync runs natively, but to their config endpoint, not Firestore) | NO |
| **iOS background mode** | `location` + `distanceFilter=0` blue-pill persistent | Same | Same | Flutter only — does not apply |
| **Foreground service (Android)** | Yes — single notification, `PARTIAL_WAKE_LOCK` | Yes | Yes | n/a |
| **Distance throttling** | Server-side write throttling (`writeThresholdMeters`) and native `distanceFilter` are independent knobs | Single distance filter | Single distance filter + activity-based recognition | n/a |
| **Offline write queue** | Free — inherits Firebase SDK queue | Would need to implement in JS | Theirs is built-in but writes to their HTTP endpoint, not Firestore | n/a |
| **Token refresh** | Free — Firebase SDK refreshes ID token under the hood | JS must refresh and re-broadcast | JS must refresh | n/a |
| **License** | MIT | MIT | Commercial ($) per-build for the native SDK | n/a |
| **Bundle size** | +0 (host app already has Firebase Firestore for reads) | Small | Larger (heavier native lib) | n/a |
| **Platform** | iOS + Android (Capacitor 7) | iOS + Android | iOS + Android | Flutter only — **not Capacitor-compatible** |
| **Typical use case** | Driver app sharing live location with a Firestore-backed customer app | Generic "tell my JS where the phone is" | Mature general-purpose tracker with motion / activity / geofencing | Flutter trackers, off-topic |

**When NOT to use this plugin**: if the backend is not Firestore, or if the
host app does not already include the Firebase Firestore SDK natively. In
those cases, Capgo's or Transistorsoft's plugin + a custom JS-side write
loop will work and avoid the Firebase dependency.

**When TO use this plugin**: any Capacitor app that already runs Firebase
Firestore on the client and needs the courier's location to keep reaching
the database on Android 14+ even when the WebView is suspended.

---

## Appendix — file map

| File | Role |
|---|---|
| `src/definitions.ts` | TS plugin contract (`StartOptions`, `LocationData`, `FirestoreContextOptions`, `BackgroundGeolocationFirestorePlugin`). |
| `src/index.ts` / `src/web.ts` | Capacitor `registerPlugin` glue + a web stub that throws "unimplemented" for non-native platforms. |
| `android/.../BackgroundGeolocationFirestorePlugin.java` | Capacitor `Plugin` subclass — permission handling, `start/stop/setFirestoreContext/clearFirestoreContext` methods, retry-backoff to attach as listener of the Service. |
| `android/.../BackgroundGeolocationFirestoreService.java` | Foreground `Service` — owns `FusedLocationProviderClient`, builds the persistent notification, holds the `PARTIAL_WAKE_LOCK`, exposes `static instance` for the Plugin to reach. |
| `android/.../FirestoreWriter.java` | Singleton — `synchronized` accessors, distance-throttled `maybeWrite()`, writes via `FirebaseFirestore.getInstance().document(path).set(map, SetOptions.merge())`. |
| `ios/.../BackgroundGeolocationFirestorePlugin.swift` | `CAPPlugin` — permission handling via the Service's `requestAuthorization()`, retains `savedStartCall` with `keepAlive = true`, conforms to `BackgroundGeolocationFirestoreServiceDelegate`. |
| `ios/.../BackgroundGeolocationFirestoreService.swift` | `CLLocationManager` wrapper — singleton, sets `allowsBackgroundLocationUpdates`, `showsBackgroundLocationIndicator`, `pausesLocationUpdatesAutomatically=false`, `activityType=.automotiveNavigation`. |
| `ios/.../FirestoreWriter.swift` | Singleton — state guarded by `os_unfair_lock_s`, distance-throttled `maybeWrite(_:)`, writes via `Firestore.firestore().document(path).setData(map, merge: true)`. |
