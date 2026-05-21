import { registerPlugin } from '@capacitor/core';
import type { BackgroundGeolocationFirestorePlugin } from './definitions';

const BackgroundGeolocationFirestore = registerPlugin<BackgroundGeolocationFirestorePlugin>(
  'BackgroundGeolocationFirestore',
  {
    web: () => import('./web').then(m => new m.BackgroundGeolocationFirestoreWeb()),
  },
);

export * from './definitions';
export { BackgroundGeolocationFirestore };
