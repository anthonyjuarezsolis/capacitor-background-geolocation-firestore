package com.ajuarezso.backgroundgeolocationfirestore;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

@CapacitorPlugin(
    name = "BackgroundGeolocationFirestore",
    permissions = {
        @Permission(
            strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION },
            alias = "location"
        ),
        @Permission(
            strings = { Manifest.permission.ACCESS_BACKGROUND_LOCATION },
            alias = "backgroundLocation"
        ),
        @Permission(
            strings = { Manifest.permission.POST_NOTIFICATIONS },
            alias = "notifications"
        )
    }
)
public class BackgroundGeolocationFirestorePlugin extends Plugin {
    private static final String TAG = "BgGeoFirestorePlugin";
    private @Nullable PluginCall savedStartCall;

    /**
     * Handler en el main looper usado para el retry-backoff del lookup del
     * Service singleton. Compartido por todas las invocaciones — envuelto
     * abajo en {@link ServiceListenerAttacher.RetryScheduler} para que la
     * lógica de retries sea testeable sin Android framework.
     */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /**
     * Listener instanciado una sola vez — wrappea {@link #onLocationFromService}
     * y {@link #onErrorFromService} en la interfaz que espera el Service.
     */
    private final BackgroundGeolocationFirestoreService.PluginLocationListener serviceListener =
        new BackgroundGeolocationFirestoreService.PluginLocationListener() {
            @Override
            public void onLocation(Location location) {
                onLocationFromService(location);
            }

            @Override
            public void onError(String message) {
                onErrorFromService(message);
            }
        };

    /**
     * Wrapper de {@link Handler#postDelayed} expuesto como
     * {@link ServiceListenerAttacher.RetryScheduler}. Inyectable.
     */
    private final ServiceListenerAttacher.RetryScheduler retryScheduler =
        new ServiceListenerAttacher.RetryScheduler() {
            @Override
            public void schedule(Runnable r, long delayMs) {
                mainHandler.postDelayed(r, delayMs);
            }

            @Override
            public void cancelAll() {
                mainHandler.removeCallbacksAndMessages(null);
            }
        };

    /**
     * Helper que encapsula la lógica de retry-backoff para attach del
     * listener al Service singleton. Ver {@link ServiceListenerAttacher}.
     */
    private final ServiceListenerAttacher attacher = new ServiceListenerAttacher(
        retryScheduler,
        () -> BackgroundGeolocationFirestoreService.instance,
        svc -> svc.setListener(serviceListener)
    );

    /**
     * Starts the foreground service watcher. The JS callback receives location
     * updates as long as the WebView is alive. The Firestore write happens
     * natively from the service callback — independent of JS state.
     */
    @PluginMethod(returnType = PluginMethod.RETURN_CALLBACK)
    public void start(PluginCall call) {
        boolean requestPermissions = call.getBoolean("requestPermissions", true);

        if (requestPermissions && getPermissionState("location") != PermissionState.GRANTED) {
            savedStartCall = call;
            call.setKeepAlive(true);
            requestPermissionForAlias("location", call, "locationPermissionCallback");
            return;
        }

        actuallyStart(call);
    }

    @PermissionCallback
    private void locationPermissionCallback(PluginCall call) {
        if (getPermissionState("location") != PermissionState.GRANTED) {
            call.reject("Location permission denied", "NOT_AUTHORIZED");
            return;
        }
        actuallyStart(call);
    }

    private void actuallyStart(PluginCall call) {
        call.setKeepAlive(true);
        savedStartCall = call;

        String title = call.getString("backgroundTitle", "Tracking active");
        String message = call.getString("backgroundMessage", "Sharing your location");
        double distanceFilter = call.getDouble("distanceFilter", 5.0);

        Context ctx = getContext();
        Intent intent = new Intent(ctx, BackgroundGeolocationFirestoreService.class);
        intent.putExtra(BackgroundGeolocationFirestoreService.EXTRA_BACKGROUND_TITLE, title);
        intent.putExtra(BackgroundGeolocationFirestoreService.EXTRA_BACKGROUND_MESSAGE, message);
        intent.putExtra(BackgroundGeolocationFirestoreService.EXTRA_DISTANCE_FILTER, distanceFilter);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(intent);
        } else {
            ctx.startService(intent);
        }

        Log.i(TAG, "service start intent dispatched");

        // Wire-up Plugin -> Service:
        // Tras disparar el Intent, hay un gap antes de que el Service ejecute
        // onCreate() y publique su singleton. Hacemos retry-backoff (100ms,
        // 200ms, 400ms) hasta encontrarlo. Si tras los 3 intentos sigue null,
        // logueamos y el flujo de Firestore nativo sigue funcionando — solo
        // se pierden los callbacks JS hasta el proximo start.
        attacher.start();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        Context ctx = getContext();

        // Cancelar cualquier retry pendiente del attacher.
        attacher.cancel();

        // Desregistrar el listener ANTES de matar el Service para evitar
        // callbacks tardios sobre un savedStartCall ya liberado.
        BackgroundGeolocationFirestoreService svc = BackgroundGeolocationFirestoreService.instance;
        if (svc != null) {
            svc.setListener(null);
        }

        ctx.stopService(new Intent(ctx, BackgroundGeolocationFirestoreService.class));
        if (savedStartCall != null) {
            savedStartCall.release(bridge);
            savedStartCall = null;
        }
        call.resolve();
    }

    /**
     * Configures native Firestore writes. Call this BEFORE start, or any time
     * after, with the Firestore doc path that should receive location updates.
     */
    @PluginMethod
    public void setFirestoreContext(PluginCall call) {
        String docPath = call.getString("docPath");
        String locationField = call.getString("locationField", "currentLocation");
        String databaseId = call.getString("databaseId");
        Double thresholdMeters = call.getDouble("writeThresholdMeters", 20.0);

        if (docPath == null || docPath.isEmpty()) {
            call.reject("docPath is required");
            return;
        }

        FirestoreWriter.getInstance().setContext(docPath, locationField, databaseId, thresholdMeters);
        Log.i(TAG, "Firestore context set for docPath=" + docPath
            + " db=" + (databaseId != null && !databaseId.isEmpty() ? databaseId : "(default)"));
        call.resolve();
    }

    @PluginMethod
    public void clearFirestoreContext(PluginCall call) {
        FirestoreWriter.getInstance().clearContext();
        call.resolve();
    }

    /**
     * Callback invocado por el Service (via {@link #serviceListener}) cuando
     * llega una nueva Location del FusedLocationProvider.
     *
     * Construye el payload y hace resolve() sobre el PluginCall guardado.
     * Como el start() usa setKeepAlive(true), multiples resolves son validos
     * y cada uno dispara el callback en JS.
     *
     * Si JS esta suspendido (WebView en background) el evento queda en cola
     * — pero la escritura nativa a Firestore ya ocurrio en el Service, asi
     * que la data esta a salvo.
     */
    private void onLocationFromService(Location loc) {
        if (savedStartCall == null) return;
        JSObject data = new JSObject();
        data.put("latitude", loc.getLatitude());
        data.put("longitude", loc.getLongitude());
        data.put("accuracy", loc.getAccuracy());
        data.put("altitude", loc.getAltitude());
        data.put("speed", loc.getSpeed());
        data.put("bearing", loc.getBearing());
        data.put("time", loc.getTime());
        savedStartCall.resolve(data);
    }

    /**
     * Callback de error invocado por el Service. Loguea y propaga al JS
     * via el mismo PluginCall (campo `error` en el payload).
     */
    private void onErrorFromService(String message) {
        Log.w(TAG, "service error: " + message);
        if (savedStartCall == null) return;
        JSObject data = new JSObject();
        data.put("error", message);
        savedStartCall.resolve(data);
    }
}
