# Angular + Capacitor — Delivery Driver Example

End-to-end integration of `@ajuarezso/capacitor-background-geolocation-firestore` in
an Angular 17+ standalone-component app. The driver opens the app, accepts an order,
and the customer sees the driver's live location on a map — even when the driver
locks the phone or switches to another app for several minutes.

This example mirrors the production pattern used in the Master Pedidos app.

---

## 1. Install

```bash
npm install @ajuarezso/capacitor-background-geolocation-firestore
npm install @capacitor/core @capacitor/geolocation firebase
npx cap sync
```

The plugin's merged `AndroidManifest.xml` declares the foreground-service permission
and the `location` foreground-service type. You usually don't need to touch the
manifest, but if your app has its own copy you must merge these entries.

### Android — `android/app/src/main/AndroidManifest.xml`

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
  <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
  <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
  <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
  <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
  <uses-permission android:name="android.permission.INTERNET" />

  <application>
    <!-- The plugin's service is merged in automatically; the line below is shown
         only so you know what gets contributed. Do not duplicate it. -->
    <!--
    <service
      android:name="com.ajuarezso.plugins.bgloc.BackgroundLocationService"
      android:foregroundServiceType="location"
      android:exported="false" />
    -->
  </application>
</manifest>
```

> Android 14+ requires `FOREGROUND_SERVICE_LOCATION` in addition to
> `FOREGROUND_SERVICE`. Without it, the OS kills the foreground service the moment
> the app is backgrounded.

### iOS — `ios/App/App/Info.plist`

```xml
<key>NSLocationWhenInUseUsageDescription</key>
<string>We use your location to show your live position to the customer during a delivery.</string>

<key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
<string>Your location is shared with the customer while you are completing a delivery, even when the app is in the background.</string>

<key>UIBackgroundModes</key>
<array>
  <string>location</string>
  <string>fetch</string>
  <string>remote-notification</string>
</array>
```

> Do not add `processing` to `UIBackgroundModes` unless you also declare
> `BGTaskSchedulerPermittedIdentifiers`. Apple rejects the upload otherwise.

### Firebase config files

```
android/app/google-services.json
ios/App/App/GoogleService-Info.plist
```

Both must be registered in the Xcode target (drag onto `App` target with
"Copy items if needed" checked). Without this the native Firebase SDK can't
authenticate and writes silently fail with "missing or insufficient permissions".

---

## 2. Angular service — `DriverLocationService`

```typescript
import { Injectable, inject } from '@angular/core';
import { Capacitor } from '@capacitor/core';
import { Auth } from 'firebase/auth';
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';
import type { PluginListenerHandle } from '@capacitor/core';
import { FirebaseAuthService } from './firebase-auth.service';
import { environment } from '../../environments/environment';

@Injectable({ providedIn: 'root' })
export class DriverLocationService {
  private readonly auth = inject(FirebaseAuthService);

  private watcherId: string | null = null;
  private diagListener: PluginListenerHandle | null = null;
  private tokenRefreshTimer: ReturnType<typeof setInterval> | null = null;
  private activeOrderId: string | null = null;

  /** Call this when the driver taps "Accept" on an incoming order. */
  async startTrackingForOrder(orderId: string, driverId: string): Promise<void> {
    if (this.watcherId) {
      console.warn('[DriverLocation] tracker already active, ignoring start');
      return;
    }
    if (!Capacitor.isNativePlatform()) {
      console.warn('[DriverLocation] native-only feature; skipping on web');
      return;
    }

    const user = await this.auth.requireSignedInUser();
    const idToken = await user.getIdToken();

    this.diagListener = await BackgroundGeolocationFirestore.addListener(
      'firestoreWrite',
      (event) => {
        if (!event.success) {
          console.error('[DriverLocation] native write failed:', event.error);
          return;
        }
        console.log('[DriverLocation] native write ok:', event.docPath);
      },
    );

    this.watcherId = await BackgroundGeolocationFirestore.start(
      {
        backgroundTitle: 'Delivery in progress',
        backgroundMessage: 'Sharing your location with the customer',
        requestPermissions: true,
        stale: false,
        // iOS: 0 keeps the blue pill persistent. Android: 5 avoids FusedLocation rate limit.
        distanceFilter: Capacitor.getPlatform() === 'android' ? 5 : 0,
      },
      (location, error) => {
        if (error || !location) return;
        // Foreground diagnostic only — the native side already wrote to Firestore.
        console.log('[DriverLocation] fg tick', location.latitude, location.longitude);
      },
    );

    await BackgroundGeolocationFirestore.setFirestoreContext({
      docPath: `drivers/${driverId}`,
      locationField: 'currentLocation',
      projectId: environment.firebase.projectId,
      idToken,
      writeThresholdMeters: 20,
    });

    // Firebase ID tokens expire after 1 hour. Refresh every 50 min while tracking.
    this.tokenRefreshTimer = setInterval(async () => {
      try {
        const freshToken = await user.getIdToken(true);
        await BackgroundGeolocationFirestore.setFirestoreContext({
          docPath: `drivers/${driverId}`,
          locationField: 'currentLocation',
          projectId: environment.firebase.projectId,
          idToken: freshToken,
          writeThresholdMeters: 20,
        });
      } catch (err) {
        console.error('[DriverLocation] token refresh failed', err);
      }
    }, 50 * 60 * 1000);

    this.activeOrderId = orderId;
  }

  /** Call this when the delivery is marked completed or cancelled. */
  async stopTracking(): Promise<void> {
    if (this.tokenRefreshTimer) {
      clearInterval(this.tokenRefreshTimer);
      this.tokenRefreshTimer = null;
    }
    if (this.diagListener) {
      await this.diagListener.remove();
      this.diagListener = null;
    }
    if (this.watcherId) {
      try {
        await BackgroundGeolocationFirestore.clearFirestoreContext();
        await BackgroundGeolocationFirestore.stop();
      } catch (err) {
        console.warn('[DriverLocation] stop failed', err);
      }
      this.watcherId = null;
    }
    this.activeOrderId = null;
  }
}
```

---

## 3. Wire it into the order-detail component

```typescript
import { Component, inject } from '@angular/core';
import { DriverLocationService } from '../../core/services/driver-location.service';
import { OrdersService } from '../../core/services/orders.service';
import { AuthService } from '../../core/services/auth.service';

@Component({
  selector: 'app-driver-order-detail',
  standalone: true,
  template: `
    <button (click)="acceptOrder()">Accept order</button>
    <button (click)="completeOrder()">Mark delivered</button>
  `,
})
export class DriverOrderDetailComponent {
  private readonly driverLocation = inject(DriverLocationService);
  private readonly orders = inject(OrdersService);
  private readonly auth = inject(AuthService);

  orderId = 'order-abc-123';

  async acceptOrder(): Promise<void> {
    const driverId = this.auth.currentUser()!.uid;
    await this.orders.assignToDriver(this.orderId, driverId);
    await this.driverLocation.startTrackingForOrder(this.orderId, driverId);
  }

  async completeOrder(): Promise<void> {
    await this.orders.markDelivered(this.orderId);
    await this.driverLocation.stopTracking();
  }
}
```

---

## 4. Firestore schema

```
drivers/{driverId}
  ├── displayName: string
  ├── phone: string
  └── currentLocation: {
        lat: number
        lng: number
        accuracy: number
        updatedAt: timestamp (server time)
      }
```

The plugin writes the `currentLocation` map field on the document at `docPath`.
The rest of the doc (displayName, phone, etc.) is owned by the regular app code
and the plugin never touches it.

---

## 5. Firestore security rules

The driver writes their own location. The customer reads it only while an
order assigned to that driver is in an active state.

```javascript
rules_version = '2';
service cloud.firestore {
  match /databases/{database}/documents {

    match /drivers/{driverId} {
      // Driver can read and update their own profile.
      allow read: if request.auth != null;

      // Driver can write only their own currentLocation field.
      allow update: if request.auth.uid == driverId
        && request.resource.data.diff(resource.data).affectedKeys()
            .hasOnly(['currentLocation']);

      // Customers with an active order assigned to this driver can read
      // the location. The order doc must exist with status in (assigned, on-route).
      allow read: if request.auth != null
        && exists(/databases/$(database)/documents/orders/$(request.auth.token.lastOrderId))
        && get(/databases/$(database)/documents/orders/$(request.auth.token.lastOrderId)).data.driverId == driverId
        && get(/databases/$(database)/documents/orders/$(request.auth.token.lastOrderId)).data.status in ['assigned', 'on-route'];
    }

    match /orders/{orderId} {
      allow read: if request.auth != null
        && (resource.data.customerId == request.auth.uid
            || resource.data.driverId == request.auth.uid);
      allow update: if request.auth != null
        && resource.data.driverId == request.auth.uid;
    }
  }
}
```

> The `lastOrderId` is a custom claim added to the customer's auth token when
> they place an order, via a Cloud Function. If you don't use custom claims,
> swap it for a `get()` over an `assignments/{customerId}` doc instead — but
> remember each `get()` is a billable read.

---

## 6. Testing tips

### Android — fake a moving driver

1. Open Android Studio → Device Manager → Extended Controls (three-dot menu on
   the running emulator) → **Location**.
2. Paste a route in the **Routes** tab or drop pins in **Single points**.
3. Tap **Play route** with speed `× 5` for fast iteration.
4. Lock the emulator screen (Ctrl+P / Cmd+P) — the foreground notification stays
   pinned and the writes keep flowing.

### iOS — fake a moving driver

1. In Xcode, with the device running, choose **Debug → Simulate Location** in
   the top menu (or the location arrow at the bottom of the debug bar).
2. Pick a built-in city or load a `.gpx` route file (`File → New → File → Resource → GPX File`).
3. Hit the device's hardware lock button (or `Cmd+L` in the simulator) — verify
   the blue pill stays next to the notch / Dynamic Island.

### Verifying writes hit Firestore

Open the Firebase Console → Firestore → `drivers/{driverId}`. Keep the document
detail view open and watch the `currentLocation.updatedAt` field tick every
few seconds. The key checks:

- App in foreground → writes every ~1–2s while moving.
- App in background (screen locked) → writes continue at the same cadence.
  This is the part that does **not** work with bridge-based plugins on
  Android 14+ — if you see writes pause on lock and resume on unlock, the
  native Firestore write path isn't engaging. Re-check that
  `setFirestoreContext` was called with a valid `idToken`.
- After ~1 hour the writes will stop with permission-denied unless the token
  refresh interval in `DriverLocationService` is running. Force-quit the app
  and reopen to confirm the timer re-arms on the next `startTrackingForOrder`.

### Diagnostic logs

```bash
# Android
adb logcat | grep -E "BackgroundLocation|DriverLocation"

# iOS
# In Xcode: Window → Devices and Simulators → select device → Open Console
# Filter on subsystem: com.ajuarezso.plugins.bgloc
```

If you see foreground ticks in JS but the doc never updates, the native write
path is misconfigured — typically a stale `idToken` or a `docPath` that doesn't
match security rules. If you see neither JS ticks nor Firestore writes when the
app is backgrounded, location permission probably defaulted to "While in use"
instead of "Always" — re-prompt the user from system settings.
