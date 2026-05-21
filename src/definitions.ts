import type { PluginListenerHandle } from '@capacitor/core';

export interface StartOptions {
  /** Título de la notification persistente del foreground service Android. */
  backgroundTitle?: string;
  /** Body de la notification persistente. */
  backgroundMessage?: string;
  /** Pide permisos automáticamente si no están concedidos. */
  requestPermissions?: boolean;
  /** Habilitar locations "stale" (cacheadas) en el primer fix. */
  stale?: boolean;
  /** Filtro de distancia mínima en metros entre callbacks nativos.
   *  iOS: usar 0 (kCLDistanceFilterNone) para mantener el blue pill activo.
   *  Android: usar 5+ para evitar rate limit del FusedLocationProvider. */
  distanceFilter?: number;
}

export interface LocationData {
  latitude: number;
  longitude: number;
  accuracy?: number;
  altitude?: number;
  speed?: number;
  bearing?: number;
  time?: number;
}

export interface FirestoreContextOptions {
  /** Path completo del documento Firestore donde escribir el location.
   *  Ej: "drivers/abc123". El plugin escribe en este path en cada update. */
  docPath: string;
  /** Nombre del field map donde se persiste la coord.
   *  Default: "currentLocation". Resulta en `doc.currentLocation = { lat, lng, updatedAt }`. */
  locationField?: string;
  /** Database ID — para proyectos Firebase multi-database. Debe coincidir
   *  EXACTAMENTE con el `databaseId` que el consumer JS pasa a
   *  `getFirestore(app, databaseId)`. Si se omite, el plugin nativo usa la
   *  default database. */
  databaseId?: string;
  /** Throttle de escritura nativa en metros. Default: 20.
   *  Independiente del `distanceFilter` del watcher — controla cuánto debe
   *  moverse el driver antes de gatillar una escritura a Firestore. */
  writeThresholdMeters?: number;
}

export interface BackgroundGeolocationFirestorePlugin {
  /** Inicia el watcher nativo + foreground service.
   *  El callback se ejecuta SIEMPRE (foreground + background) cuando llega
   *  un location update. El JS bridge puede suspender en Android 14+, pero
   *  la escritura a Firestore sigue (ver setFirestoreContext). */
  start(
    options: StartOptions,
    callback: (location: LocationData | null, error?: any) => void,
  ): Promise<string>;

  /** Detiene el watcher y el foreground service. */
  stop(): Promise<void>;

  /** Configura el contexto de escritura nativa a Firestore. Una vez
   *  llamado, el plugin escribe cada update directamente desde Java/Swift
   *  sin pasar por el JS bridge. Sobrevive la suspensión del WebView.
   *  El idToken debe refrescarse antes de su expiración (1h) llamando
   *  `setFirestoreContext` de nuevo con el token nuevo. */
  setFirestoreContext(options: FirestoreContextOptions): Promise<void>;

  /** Limpia el contexto Firestore. El watcher sigue activo pero ya no
   *  escribe a Firestore nativamente. */
  clearFirestoreContext(): Promise<void>;

  /** Listener para eventos de escritura nativa exitosa. Útil para
   *  diagnóstico — sin esto no hay forma de saber desde JS qué se
   *  escribió en background. */
  addListener(
    eventName: 'firestoreWrite',
    listenerFunc: (event: { docPath: string; success: boolean; error?: string }) => void,
  ): Promise<PluginListenerHandle>;
}
