# migración — `@capgo/background-geolocation` → `@ajuarezso/capacitor-background-geolocation-firestore`

esta guía es para proyectos que ya corren `@capgo/background-geolocation` y quieren cambiarse a este plugin para arreglar la pérdida de ubicación en background en android 14+ (y de paso dejar de pagar la licencia de `@transistorsoft`).

---

## 1. por qué migrar

`@capgo/background-geolocation` (y todos los demás plugins gratuitos de background-geolocation para capacitor) entregan los updates de ubicación **a través del bridge JS**. el foreground service nativo sigue corriendo, pero en android 14+ el WebView suspende la ejecución de JS apenas la app pasa a background. los callbacks nativos se acumulan internamente y nunca llegan a javascript — o sea que `BackgroundGeolocation.start(opts, cb)` deja de disparar `cb` hasta que el user vuelve a abrir la app.

para una app de delivery esto es fatal: el cliente ve al repartidor "congelado" desde el momento en que el repartidor bloquea el teléfono o cambia de app.

este plugin mantiene la misma API del watcher pero agrega `setFirestoreContext(...)`, que le pasa al lado nativo un doc path de Firestore + el ID token de Firebase. desde ahí, **cada fix de ubicación se escribe a Firestore directo desde Java / Swift** usando el SDK de Firebase. el callback de JS se sigue emitiendo (útil para el mapa in-app mientras la app está abierta) pero ya no es la fuente de verdad — Firestore lo es.

efecto neto: el cliente sigue viendo ubicación en vivo aunque el WebView del repartidor esté completamente suspendido.

---

## 2. comparación de API antes / después

| tema | `@capgo/background-geolocation` (antes) | `@ajuarezso/capacitor-background-geolocation-firestore` (después) |
|---|---|---|
| import | `import { BackgroundGeolocation } from '@capgo/background-geolocation';` | `import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';` |
| iniciar watcher | `BackgroundGeolocation.start(opts, cb)` | `BackgroundGeolocationFirestore.start(opts, cb)` — mismo shape |
| detener watcher | `BackgroundGeolocation.stop()` | `BackgroundGeolocationFirestore.stop()` |
| campos de `StartOptions` | `backgroundTitle`, `backgroundMessage`, `requestPermissions`, `stale`, `distanceFilter` | idénticos |
| shape del callback | `(location, error) => void` con `latitude/longitude/accuracy/altitude/speed/bearing/time` | idéntico |
| writes nativos a Firestore | no soportado — escribes desde JS con `updateDoc(...)` dentro del callback | `setFirestoreContext({ docPath, projectId, idToken, ... })` — writes nativos desde Java/Swift |
| refresh del token | n/a (JS lo maneja implícito vía Firebase Auth SDK) | llamar `setFirestoreContext(...)` de nuevo cada ~50min con un `getIdToken(true)` fresco |
| parar de escribir pero mantener watcher | n/a | `clearFirestoreContext()` |
| diagnóstico de writes nativos | n/a (JS dueño del write) | `addListener('firestoreWrite', ...)` |

la API del watcher es a propósito un drop-in replacement. lo único nuevo son las llamadas del Firestore context.

---

## 3. migración paso a paso

### paso 1 — instalar el plugin nuevo

```bash
npm install @ajuarezso/capacitor-background-geolocation-firestore
```

### paso 2 — desinstalar el plugin viejo

```bash
npm uninstall @capgo/background-geolocation
```

### paso 3 — actualizar imports

busca cada referencia y renómbrala. en un proyecto angular típico hay un service que es dueño del watcher (ej. `capacitor-geo.service.ts`). find/replace:

```ts
// antes
import { BackgroundGeolocation } from '@capgo/background-geolocation';

// después
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';
```

y cada uso:

```ts
// antes
await BackgroundGeolocation.start(opts, cb);
await BackgroundGeolocation.stop();

// después
await BackgroundGeolocationFirestore.start(opts, cb);
await BackgroundGeolocationFirestore.stop();
```

### paso 4 — actualizar la llamada a `start()`

el shape de `StartOptions` es el mismo. no hace falta cambiar código salvo que quieras limpiar. mantén el `distanceFilter` específico por plataforma:

- **ios:** `0` (`kCLDistanceFilterNone`) — necesario para que ios no suspenda la app en background y la pill azul quede visible.
- **android:** `5` mínimo — sin esto, FusedLocationProvider te limita con `blocked - too fast` apenas la app pasa a background.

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
    // mantén el callback de JS para el mapa en vivo in-app — sigue
    // disparándose mientras el WebView esté vivo. los writes a Firestore
    // ocurren de forma nativa de todos modos.
    this.handleLocation(driverId, location);
  },
);
```

### paso 5 — agregar `setFirestoreContext`

esta es la pieza nueva. llámala **justo después de `start()`**, cuando ya tengas el UID del repartidor y el ID token de Firebase. patrón:

```ts
const user = getAuth().currentUser;
if (!user) throw new Error('Firebase Auth not ready — login before tracking');

const idToken = await user.getIdToken();

await BackgroundGeolocationFirestore.setFirestoreContext({
  docPath: `drivers/${driverId}`,
  locationField: 'currentLocation',       // opcional, default 'currentLocation'
  projectId: 'master-pedidos-empresas',   // Firebase project ID
  idToken,
  writeThresholdMeters: 20,               // throttle nativo por distancia
});
```

después refresca el token antes de que expire (los tokens de Firebase duran 1h):

```ts
// programa un refresh cada ~50min mientras la entrega esté activa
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

### paso 6 — sincronizar los proyectos nativos

```bash
npx cap sync ios
npx cap sync android
```

esto jala el pod / módulo de gradle nuevo y saca el viejo. verifica:

- `ios/App/Podfile.lock` ya no referencia `CapgoBackgroundGeolocation`.
- `android/app/build.gradle` ya no referencia el módulo capacitor de `@capgo/background-geolocation`.

### paso 7 — recompilar el binario nativo (sin OTA)

este es un cambio nativo — **no se puede distribuir vía live update de Capgo / Capawesome**. el bundle web puede OTAear las llamadas en JS, pero el código Java/Swift que efectivamente escribe a Firestore vive dentro del IPA / APK.

```bash
# iPhone (device físico)
npm run deploy:iphone:no-ota

# device android
npm run build:apk        # o build:aab para Play Store

# releases a App Store / Play Store
npm run deploy:appstore  # ios
npm run build:aab        # android, después subir manual
```

bumpea la versión del binario (`npm run version:patch`) antes de subir a las tiendas — sino la tienda rechaza el upload.

---

## 4. patrones nuevos (ejemplos realistas)

### iniciar tracking cuando se acepta una entrega

```ts
async onDeliveryAccepted(driverId: string, destination: LatLng) {
  // 1. watcher arriba (igual que antes)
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

  // 2. pasa el target de Firestore al lado nativo
  const user = getAuth().currentUser;
  if (!user) return;
  await BackgroundGeolocationFirestore.setFirestoreContext({
    docPath: `drivers/${driverId}`,
    projectId: 'master-pedidos-empresas',
    idToken: await user.getIdToken(),
    writeThresholdMeters: 20,
  });

  // 3. programa el refresh del token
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

### detener tracking cuando termina la entrega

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

`clearFirestoreContext()` está separado de `stop()` a propósito. si quieres mantener el watcher vivo (ej. para que el mapa in-app siga actualizándose sin quemar writes a Firestore), llama solo a `clearFirestoreContext()`.

### diagnóstico — confirmar que los writes nativos están ocurriendo

```ts
const handle = await BackgroundGeolocationFirestore.addListener(
  'firestoreWrite',
  ({ docPath, success, error }) => {
    if (success) console.log('[BG-LOC] native write ok →', docPath);
    else console.warn('[BG-LOC] native write FAILED →', docPath, error);
  },
);
// guarda el `handle` y llama handle.remove() en stopTracking()
```

es la forma más limpia de validar la migración: con el plugin viejo nunca sabías si un write en background ocurrió (no ocurría); con este obtienes un stream de eventos `firestoreWrite` que sigue tickeando aunque el WebView esté suspendido.

---

## 5. gotchas comunes

### Firebase Auth tiene que estar listo ANTES de `setFirestoreContext`

`setFirestoreContext` requiere un ID token de Firebase válido. si lo llamas desde el constructor de un service o desde un path de bootstrap de la app donde `getAuth().currentUser` todavía es `null`, la llamada o bien tira error o se manda silenciosa con un token vacío y todos los writes son rechazados por las security rules de Firestore.

patrón: gatear la llamada detrás de una señal explícita de auth ready (`authState` observable, `onAuthStateChanged`, o el signal user-loaded de tu app). nunca inicies tracking desde el `ngOnInit` del componente root.

### android — declarar `FOREGROUND_SERVICE_LOCATION`

android 14+ rechaza foreground services con `foregroundServiceType="location"` si no se declara el permiso. en `android/app/src/main/AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
```

sin `FOREGROUND_SERVICE_LOCATION` el service crashea en `startForeground()` en runtime en devices android 14+.

### ios — capability Background Modes

en xcode → target `App` → Signing & Capabilities → agregar **Background Modes** y marcar **Location updates**. esto se persiste en `ios/App/App/App.entitlements` y `Info.plist`:

```xml
<key>UIBackgroundModes</key>
<array>
  <string>location</string>
  <string>fetch</string>
  <string>remote-notification</string>
</array>
```

**no** agregues `processing` salvo que también declares `BGTaskSchedulerPermittedIdentifiers` — apple rechaza el upload con `Validation failed (409): Missing Info.plist value`.

también se requieren las claves `Info.plist`:

```xml
<key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
<string>Need background location to share your position with the customer during deliveries.</string>
<key>NSLocationWhenInUseUsageDescription</key>
<string>Need location to share your position with the customer.</string>
```

### los SDKs nativos de Firebase tienen que estar accesibles

este plugin escribe a través del SDK nativo de Firebase Firestore, no del SDK de JS. eso significa:

- **android:** `android/app/google-services.json` debe estar presente y el plugin `com.google.gms.google-services` aplicado en `android/app/build.gradle`. si solo inicializaste Firebase desde JS, el SDK nativo no tiene config y los writes van a fallar.
- **ios:** `ios/App/App/GoogleService-Info.plist` debe estar presente **y** agregado al target de xcode (drag-and-drop no alcanza — verifica que aparezca en "Copy Bundle Resources"). `FirebaseApp.configure()` tiene que correr dentro de `AppDelegate.application(_:didFinishLaunchingWithOptions:)`.

si migraste solo al SDK de Firebase JS y nunca configuraste el lado nativo, ahora tienes que agregar los dos archivos.

### `distanceFilter` NO es el threshold de write a Firestore

dos perillas distintas:

- `StartOptions.distanceFilter` — movimiento mínimo entre **callbacks nativos de ubicación**. ios = 0, android ≥ 5.
- `FirestoreContextOptions.writeThresholdMeters` — movimiento mínimo entre **writes nativos a Firestore**. default 20m.

mantenlas independientes. el watcher dispara seguido (cada 1-2s en ios con `distanceFilter: 0`); los writes a Firestore se throttlean aparte para mantener los costos de write del documento predecibles.

---

## 6. rollback

si la migración rompe algo (sin writes, crash nativo, etc.), revertir es directo — el plugin viejo sigue existiendo en npm:

```bash
npm uninstall @ajuarezso/capacitor-background-geolocation-firestore
npm install @capgo/background-geolocation
```

después revierte el archivo del service (un find/replace) y:

```bash
npx cap sync ios
npx cap sync android
npm run deploy:iphone:no-ota   # o tu equivalente de rebuild
```

como este es un rollback nativo tienes que recompilar el IPA/APK. el canal OTA no puede revertir código nativo. planifica un patch release rápido si distribuiste el plugin nuevo a producción antes de detectar la regresión.

si quieres mantener el plugin nuevo pero deshabilitar los writes nativos (ej. temporalmente, para confirmar que el bug está en esta capa), llama a `clearFirestoreContext()` al inicio y vuelve a poner las llamadas `updateDoc(...)` del lado JS dentro del callback del watcher — el watcher sigue funcionando como un reemplazo plano de `@capgo/background-geolocation`.
