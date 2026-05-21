import { WebPlugin } from '@capacitor/core';
import type {
  BackgroundGeolocationFirestorePlugin,
  StartOptions,
  LocationData,
  FirestoreContextOptions,
} from './definitions';

/** Implementación web (browser dev). El web NO necesita background geo
 *  nativo — usa `navigator.geolocation.watchPosition` directo. Las
 *  escrituras a Firestore las maneja el consumer con el SDK JS normal,
 *  porque el bridge no suspende en browser. */
export class BackgroundGeolocationFirestoreWeb
  extends WebPlugin
  implements BackgroundGeolocationFirestorePlugin
{
  private watchId: number | null = null;

  async start(
    _options: StartOptions,
    callback: (location: LocationData | null, error?: any) => void,
  ): Promise<string> {
    if (!navigator.geolocation) {
      callback(null, new Error('Geolocation API not available'));
      return 'web-unavailable';
    }
    this.watchId = navigator.geolocation.watchPosition(
      pos => callback({
        latitude: pos.coords.latitude,
        longitude: pos.coords.longitude,
        accuracy: pos.coords.accuracy,
        altitude: pos.coords.altitude ?? undefined,
        speed: pos.coords.speed ?? undefined,
        bearing: pos.coords.heading ?? undefined,
        time: pos.timestamp,
      }),
      err => callback(null, err),
      { enableHighAccuracy: true, maximumAge: 5000, timeout: 10000 },
    );
    return `web-${this.watchId}`;
  }

  async stop(): Promise<void> {
    if (this.watchId !== null) {
      navigator.geolocation.clearWatch(this.watchId);
      this.watchId = null;
    }
  }

  async setFirestoreContext(_options: FirestoreContextOptions): Promise<void> {
    /* En web no hace nada — el consumer usa el SDK JS de Firestore directo. */
  }

  async clearFirestoreContext(): Promise<void> {
    /* No-op en web. */
  }
}
