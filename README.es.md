# @ajuarezso/capacitor-background-geolocation-firestore

plugin Capacitor que combina geolocalización en background con **escritura nativa a Firestore**. el foreground service escribe los updates de ubicación directo a Firestore desde código nativo (Java/Swift), sin pasar por el JS bridge — así el tracking sigue funcionando aunque el WebView de Capacitor esté suspendido en background de Android 14+.

## por qué existe este plugin

los plugins estándar de background-geolocation para Capacitor (`@capgo/background-geolocation`, `@capacitor-community/background-geolocation`) entregan los callbacks de ubicación a través del JS bridge. en Android 14+, cuando la app pasa a background, el WebView suspende la ejecución de JS — el service nativo sigue corriendo y encola los callbacks, pero no llegan a JS hasta que el WebView vuelve a despertar.

resultado típico: la app del repartidor deja de mostrar updates de ubicación al cliente hasta que el repartidor vuelve a abrir la app. el cliente ve un punto congelado en el mapa.

la única solución existente que resuelve esto es `@transistorsoft/capacitor-background-geolocation` — comercial, ~$300/año por app. este plugin es el equivalente open source gratuito: escribe los updates de ubicación **directamente desde Java/Swift** a Firestore usando el SDK nativo de Firebase, sin tocar el JS bridge.

la diferencia clave en una línea: el JS puede dormirse, el location seguirá llegando al cliente igual.

## estado actual

en desarrollo — el scaffold está listo, la implementación nativa está pendiente.

| componente | estado |
|---|---|
| API TypeScript + definitions | listo |
| fallback web (para dev en browser) | listo |
| scaffold del paquete (npm/rollup/tsconfig) | listo |
| Android nativo (Java + Firebase Firestore SDK) | pendiente |
| iOS nativo (Swift + framework FirebaseFirestore) | pendiente |
| autenticación / refresh del ID token | pendiente |
| modo headless (sobrevive suspensión del WebView) | pendiente |
| README en español | listo |

mientras los nativos no estén, en device físico el plugin se comporta como cualquier background-geolocation normal — el bridge sigue siendo el cuello de botella. la magia recién aparece cuando los Java/Swift estén implementados.

## API

los 4 métodos públicos. el caso de uso real abajo es una app de delivery donde el repartidor comparte su ubicación con el cliente mientras está en ruta.

```ts
import { BackgroundGeolocationFirestore } from '@ajuarezso/capacitor-background-geolocation-firestore';
import { getAuth } from 'firebase/auth';

const auth = getAuth();
const driverId = auth.currentUser!.uid;

// 1. arranca el watcher nativo + foreground service
//    el callback se dispara en cada fix (foreground o background)
await BackgroundGeolocationFirestore.start(
  {
    backgroundTitle: 'Master Pedidos — entrega en curso',
    backgroundMessage: 'compartiendo ubicación con el cliente',
    distanceFilter: 5,        // Android: 5m mínimo entre callbacks (evita rate limit del FusedLocationProvider)
    requestPermissions: true, // pide los permisos si no están concedidos
    stale: false,             // ignora locations cacheadas en el primer fix
  },
  (location, error) => {
    if (error) {
      console.error('error en watcher:', error);
      return;
    }
    if (location) {
      // este callback puede no llegar en background Android 14+
      // (el bridge está dormido). para eso está setFirestoreContext abajo.
      console.log('tick foreground:', location.latitude, location.longitude);
    }
  },
);

// 2. configura la escritura nativa a Firestore
//    desde acá, cada update se escribe directo desde Java/Swift
//    al doc del repartidor — el JS bridge ya no participa.
const idToken = await auth.currentUser!.getIdToken();

await BackgroundGeolocationFirestore.setFirestoreContext({
  docPath: `drivers/${driverId}`,
  locationField: 'currentLocation',
  projectId: 'master-pedidos-empresas',
  idToken,
  writeThresholdMeters: 20, // solo escribe si se movió >=20m desde el último write
});

// 3. refrescar el ID token cada ~50 minutos
//    Firebase Auth los expira a los 60min, así que reseteamos antes.
//    el SDK nativo de Firebase también puede refrescar solo (ver sección "ID token refresh"),
//    pero por ahora el flow canon es JS-driven.
const tokenRefresh = setInterval(async () => {
  const freshToken = await auth.currentUser!.getIdToken(true);
  await BackgroundGeolocationFirestore.setFirestoreContext({
    docPath: `drivers/${driverId}`,
    locationField: 'currentLocation',
    projectId: 'master-pedidos-empresas',
    idToken: freshToken,
    writeThresholdMeters: 20,
  });
}, 50 * 60 * 1000);

// 4. al terminar la entrega
clearInterval(tokenRefresh);
await BackgroundGeolocationFirestore.clearFirestoreContext();
await BackgroundGeolocationFirestore.stop();
```

opcional — escuchar eventos de escritura para diagnóstico:

```ts
const handle = await BackgroundGeolocationFirestore.addListener(
  'firestoreWrite',
  (event) => {
    if (event.success) {
      console.log('write OK a', event.docPath);
    } else {
      console.error('write falló:', event.error);
    }
  },
);

// al terminar
await handle.remove();
```

## cómo funciona internamente

### Android

1. foreground service con `android:foregroundServiceType="location"` declarado en el manifest. la notification persistente la dispara el plugin usando los strings de `backgroundTitle` / `backgroundMessage`.
2. el `LocationCallback.onLocationResult` del `FusedLocationProvider` se dispara en cada fix nuevo (sujeto al `distanceFilter` configurado).
3. throttle de distancia en Java: el plugin guarda la última coord escrita y compara contra el `writeThresholdMeters`. si la distancia es menor, descarta el write — esto evita saturar Firestore con coords casi iguales cuando el repartidor está parado en un semáforo.
4. si pasa el threshold, el plugin usa el **SDK Android de Firebase Firestore** (`com.google.firebase:firebase-firestore`) para escribir el doc. el SDK ya está autenticado con el `idToken` que pasaste vía `setFirestoreContext`.
5. después del write, dispara `notifyListeners("firestoreWrite", ...)` para que JS pueda loguear si está vivo. el write se completa igual aunque JS esté dormido — ese es el punto del plugin.

### iOS

1. autorización de ubicación en background (`NSLocationAlwaysAndWhenInUseUsageDescription` + capability "Location updates" en Background Modes).
2. `CLLocationManagerDelegate.locationManager(_:didUpdateLocations:)` se dispara en cada fix. en iOS conviene usar `distanceFilter: 0` (= `kCLDistanceFilterNone`) para que el "blue pill" / indicador azul de uso de ubicación se mantenga persistente — sino iOS suspende la app y el indicador se apaga.
3. mismo patrón de throttle: comparación de distancia en Swift contra `writeThresholdMeters`, descarta o procede.
4. el SDK iOS de Firebase Firestore escribe el doc usando el `idToken` configurado.

### ID token refresh

los ID tokens de Firebase Auth duran 1 hora. cuando expiran, los writes empiezan a fallar con `PERMISSION_DENIED`.

dos formas de manejarlo:

| estrategia | quién refresca | trade-off |
|---|---|---|
| JS-driven (default actual) | el consumer llama `setFirestoreContext` cada ~50min con un token nuevo de `getIdToken(true)` | requiere que JS esté vivo. si el WebView está dormido más de 60min, el token expira y los writes mueren hasta que JS despierte. |
| native-driven (a futuro) | el SDK nativo de Firebase refresca solo usando el refresh token | requiere inicializar Firebase Auth con credenciales persistidas en native. más complejo de implementar bien — por eso no está hoy. |

en la práctica, para una app de delivery donde el repartidor toca la app cada ~10-15min, el flow JS-driven funciona bien. para tracking 24/7 puro background, va a hacer falta el flow nativo.

el SDK nativo de Firebase Firestore es lo suficientemente robusto como para reintentar writes con backoff exponencial cuando hay errores transitorios — no requiere lógica de retry manual.

## permisos requeridos

### Android

en `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.INTERNET" />
```

el `requestPermissions: true` del `start()` se encarga de pedir los runtime permissions. el flow recomendado en UI es:
1. primero pedir `ACCESS_FINE_LOCATION` (foreground)
2. después `POST_NOTIFICATIONS` (Android 13+)
3. al final, abrir el system settings para que el user habilite `ACCESS_BACKGROUND_LOCATION` ("permitir todo el tiempo") — Android no permite pedirlo en runtime directo desde Android 11+, hay que mandar al user a Settings.

### iOS

en `Info.plist`:

```xml
<key>NSLocationWhenInUseUsageDescription</key>
<string>necesitamos tu ubicación para mostrarte locales cercanos</string>
<key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
<string>necesitamos tu ubicación en background para compartir tu posición con el cliente durante una entrega</string>
<key>UIBackgroundModes</key>
<array>
  <string>location</string>
</array>
```

en Xcode, en el target del App: Signing & Capabilities → Background Modes → marcar "Location updates".

el usuario va a ver dos prompts seguidos: primero "permitir mientras la app está en uso", después de un tiempo iOS pregunta "querés permitir siempre?". apple recomienda no pedir "Always" al primer toque — esperar a un momento donde tenga sentido en el flow (ej. el repartidor acepta su primera orden).

## roadmap

- [ ] implementar Android nativo (Java + Firebase Firestore SDK)
- [ ] implementar iOS nativo (Swift + FirebaseFirestore)
- [ ] cola SQLite para reintentar writes cuando no hay red
- [ ] eventos nativos de geofence (entró/salió de zona)
- [ ] refresh de ID token desde native sin requerir JS vivo
- [ ] suite de tests
- [ ] CI/CD via GitHub Actions
- [ ] publicar a npm

prioridad actual: terminar Android primero (es donde el problema del JS bridge es más severo por Android 14+ restrictions). iOS viene después.

## licencia

MIT © Anthony Juarez Solis
