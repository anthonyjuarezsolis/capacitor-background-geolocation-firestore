package com.ajuarezso.backgroundgeolocationfirestore;

import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * Helper testable que encapsula la lógica de retry-backoff usada por el
 * Plugin para alcanzar el Service singleton tras dispararlo con
 * startForegroundService(). Se extrajo del Plugin para poder probarlo en
 * isolation sin levantar un Service real ni depender de Handler/Looper.
 *
 * <p>Patrón canon: como hay un gap entre startService() y el onCreate()
 * del Service, hacemos lookup recursivo con backoff (100ms / 200ms / 400ms).
 * Si tras 3 reintentos sigue null, se loguea y el listener queda sin
 * registrar — el flujo de Firestore nativo del Service sigue funcionando,
 * solo se pierden los callbacks JS hasta el próximo start().</p>
 *
 * <p>La API pública del Plugin no cambia — esta clase es package-private
 * y se invoca desde el Plugin.</p>
 */
final class ServiceListenerAttacher {
    private static final String TAG = "BgGeoListenerAttach";

    static final int MAX_ATTEMPTS = 3;
    static final long BASE_DELAY_MS = 100L;

    /**
     * Abstracción inyectable para schedule de runnables con delay. En prod
     * lo envuelve un {@link android.os.Handler}; en tests un TestExecutor
     * captura los runnables y los ejecuta on-demand.
     */
    interface RetryScheduler {
        /**
         * Programa {@code r} para ejecución tras {@code delayMs} milisegundos.
         */
        void schedule(Runnable r, long delayMs);

        /**
         * Cancela todos los runnables pendientes — usado al hacer stop()
         * para evitar attaches tardíos sobre un Service ya muerto.
         */
        void cancelAll();
    }

    /**
     * Proveedor del singleton del Service. Se inyecta para que los tests
     * puedan simular la transición null → instancia real sin levantar un
     * Service.
     */
    interface ServiceProvider {
        @Nullable BackgroundGeolocationFirestoreService get();
    }

    /**
     * Acción de attach que se invoca con la instancia del Service cuando
     * aparece. Permite que el Plugin pase {@code svc -> svc.setListener(...)}
     * sin que esta clase sepa de la interfaz {@code PluginLocationListener}.
     */
    interface AttachAction {
        void attach(BackgroundGeolocationFirestoreService svc);
    }

    private final RetryScheduler scheduler;
    private final ServiceProvider provider;
    private final AttachAction action;

    ServiceListenerAttacher(RetryScheduler scheduler,
                            ServiceProvider provider,
                            AttachAction action) {
        this.scheduler = scheduler;
        this.provider = provider;
        this.action = action;
    }

    /**
     * Punto de entrada — equivalente al {@code attachServiceListener(0)}
     * original. Si el Service ya existe, attach inmediato; si no, programa
     * retries con backoff 100, 200, 400 ms.
     */
    void start() {
        tryAttach(0);
    }

    /**
     * Cancela cualquier retry pendiente. Se llama desde {@code stop()} del
     * Plugin para que no quede un attach colgando tras matar el Service.
     */
    void cancel() {
        scheduler.cancelAll();
    }

    /**
     * Lookup recursivo. Visible solo para tests — el flujo normal arranca
     * desde {@link #start()}.
     */
    @VisibleForTesting
    void tryAttach(int attempt) {
        BackgroundGeolocationFirestoreService svc = provider.get();
        if (svc != null) {
            action.attach(svc);
            Log.i(TAG, "service listener attached (attempt=" + attempt + ")");
            return;
        }

        if (attempt >= MAX_ATTEMPTS) {
            Log.w(TAG, "service singleton still null after " + MAX_ATTEMPTS
                    + " retries — JS callbacks disabled until next start");
            return;
        }

        long delayMs = delayForAttempt(attempt);
        scheduler.schedule(() -> tryAttach(attempt + 1), delayMs);
    }

    /**
     * Backoff exponencial: 100, 200, 400 ms para attempts 0, 1, 2.
     * Extraído para que los tests verifiquen los delays exactos sin
     * depender de Math.pow runtime.
     */
    @VisibleForTesting
    static long delayForAttempt(int attempt) {
        return BASE_DELAY_MS * (long) Math.pow(2, attempt);
    }
}
