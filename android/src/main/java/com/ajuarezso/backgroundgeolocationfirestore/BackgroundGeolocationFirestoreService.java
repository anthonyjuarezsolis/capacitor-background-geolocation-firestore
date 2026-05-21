package com.ajuarezso.backgroundgeolocationfirestore;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;

/**
 * Foreground service that runs the FusedLocationProvider in background and
 * writes location updates DIRECTLY to Firestore (via FirestoreWriter) from
 * the native location callback. The JS bridge is also notified for diagnostics
 * but it's NOT the canonical write path — that way, even if the WebView is
 * suspended (Android 14+ background mode), the location updates still reach
 * Firestore.
 *
 * Wake lock keeps the CPU alive to prevent Doze from stopping the callback.
 */
public class BackgroundGeolocationFirestoreService extends Service {
    private static final String TAG = "BgGeoFirestoreSvc";
    private static final String NOTIFICATION_CHANNEL_ID = "background_geolocation_firestore_channel";
    private static final int NOTIFICATION_ID = 1738;

    public static final String EXTRA_BACKGROUND_TITLE = "backgroundTitle";
    public static final String EXTRA_BACKGROUND_MESSAGE = "backgroundMessage";
    public static final String EXTRA_DISTANCE_FILTER = "distanceFilter";

    private FusedLocationProviderClient fusedLocationClient;
    private LocationCallback locationCallback;
    private PowerManager.WakeLock wakeLock;
    private @Nullable PluginLocationListener listener;

    /**
     * Singleton estatico expuesto para que el Plugin pueda alcanzar la
     * instancia del Service tras dispararlo con startForegroundService().
     *
     * Patron canon: como el Service corre como foreground (vida util larga
     * y unica instancia), no usamos bindService() + ServiceConnection — basta
     * con publicar la referencia desde onCreate() y limpiarla en onDestroy().
     *
     * El Plugin hace un lookup con retry-backoff (100ms / 200ms / 400ms)
     * porque puede haber un gap entre startService() y onCreate() del Service.
     */
    public static @Nullable BackgroundGeolocationFirestoreService instance;

    /** Interface for the plugin to receive location callbacks for JS-side diagnostics. */
    public interface PluginLocationListener {
        void onLocation(Location location);
        void onError(String message);
    }

    public void setListener(@Nullable PluginLocationListener l) {
        this.listener = l;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this);
        // Publicar la instancia para que el Plugin pueda registrarse como listener.
        instance = this;
        // Inicializar la cola SQLite con el ApplicationContext (no el del
        // Service para evitar leaks). Idempotente — re-llamadas no rompen.
        LocationQueueDao.init(getApplicationContext());
        // Limpiar entries muy viejas (>24h) — si el driver dejo la app cerrada
        // por dias, no tiene sentido empujar ubicaciones rancias.
        LocationQueueDao dao = LocationQueueDao.getInstance();
        if (dao != null) {
            dao.pruneOld(24L * 60L * 60L * 1000L);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String title = intent != null
            ? intent.getStringExtra(EXTRA_BACKGROUND_TITLE)
            : null;
        String message = intent != null
            ? intent.getStringExtra(EXTRA_BACKGROUND_MESSAGE)
            : null;
        double distanceFilter = intent != null
            ? intent.getDoubleExtra(EXTRA_DISTANCE_FILTER, 5.0)
            : 5.0;

        startForeground(NOTIFICATION_ID, buildNotification(title, message));
        acquireWakeLock();
        startLocationUpdates(distanceFilter);

        Log.i(TAG, "service started, distanceFilter=" + distanceFilter);
        return START_STICKY;
    }

    private Notification buildNotification(@Nullable String title, @Nullable String message) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Background Geolocation",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Active location tracking notification");
            nm.createNotificationChannel(channel);
        }

        return new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title != null ? title : "Tracking active")
            .setContentText(message != null ? message : "Sharing your location")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build();
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "BgGeoFirestore::LocationWakeLock"
        );
        wakeLock.acquire(60 * 60 * 1000L); // 1h max — re-acquired by callback activity
        Log.i(TAG, "wake lock acquired");
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            Log.i(TAG, "wake lock released");
        }
        wakeLock = null;
    }

    private void startLocationUpdates(double distanceFilter) {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "missing ACCESS_FINE_LOCATION — cannot start");
            stopSelf();
            return;
        }

        LocationRequest request = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .setMinUpdateDistanceMeters((float) distanceFilter)
            .setWaitForAccurateLocation(false)
            .build();

        locationCallback = new LocationCallback() {
            @Override
            public void onLocationResult(LocationResult result) {
                Location loc = result.getLastLocation();
                if (loc == null) return;
                Log.v(TAG, "onLocationResult lat=" + loc.getLatitude() + " lng=" + loc.getLongitude());

                // 1. Write to Firestore NATIVELY (survives WebView suspension)
                FirestoreWriter.getInstance().maybeWrite(loc);

                // 2. Notify JS bridge for diagnostics (may not arrive if WebView is suspended)
                if (listener != null) listener.onLocation(loc);
            }
        };

        fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper());
        Log.i(TAG, "location updates requested");
    }

    @Override
    public void onDestroy() {
        if (locationCallback != null) {
            fusedLocationClient.removeLocationUpdates(locationCallback);
        }
        releaseWakeLock();
        listener = null;
        // Limpiar el singleton — evita que el Plugin retenga referencia muerta.
        if (instance == this) {
            instance = null;
        }
        Log.i(TAG, "service destroyed");
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
