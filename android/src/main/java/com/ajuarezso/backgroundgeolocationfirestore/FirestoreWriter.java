package com.ajuarezso.backgroundgeolocationfirestore;

import android.location.Location;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.tasks.Task;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.SetOptions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Singleton wrapper around FirebaseFirestore for writing location updates
 * from the foreground service. Uses the currently authenticated Firebase
 * user (managed by the Capacitor app via @capacitor-firebase/authentication
 * or similar) — no explicit token handling required, the SDK refreshes the
 * ID token automatically.
 *
 * Throttle: only writes if the driver moved at least `thresholdMeters` since
 * the last successful write. This prevents Firestore quota burn at high
 * GPS update frequencies (5x simulation, fast drivers, etc.).
 */
public class FirestoreWriter {
    private static final String TAG = "FirestoreWriter";
    private static FirestoreWriter instance;

    private @Nullable String docPath;
    private @NonNull String locationField = "currentLocation";
    /** null = default DB; non-null = named DB (multi-db projects). */
    private @Nullable String databaseId;
    private double thresholdMeters = 20.0;

    private @Nullable Location lastWrittenLocation;

    /**
     * Contador de writes exitosos consecutivos — se usa para disparar un
     * intento de flush de la queue cada `FLUSH_EVERY_N` writes. La idea es
     * piggy-backear el reintento sobre writes que ya sabemos exitosos
     * (network OK) en vez de andar polleando con un timer.
     */
    private int successfulWritesSinceLastFlush = 0;
    private static final int FLUSH_EVERY_N = 10;
    private static final int FLUSH_BATCH_SIZE = 20;

    private FirestoreWriter() {}

    public static synchronized FirestoreWriter getInstance() {
        if (instance == null) {
            instance = new FirestoreWriter();
        }
        return instance;
    }

    /**
     * Configures the writer. Call from the JS side via the plugin's
     * `setFirestoreContext` method before starting tracking.
     *
     * @param databaseId null o "" = default DB; non-null = named DB
     *                   (multi-database projects). DEBE coincidir con lo que
     *                   el consumer JS pasa a `getFirestore(app, databaseId)`.
     */
    public synchronized void setContext(
        @NonNull String docPath,
        @Nullable String locationField,
        @Nullable String databaseId,
        double thresholdMeters
    ) {
        this.docPath = docPath;
        this.locationField = locationField != null ? locationField : "currentLocation";
        this.databaseId = (databaseId != null && !databaseId.isEmpty()) ? databaseId : null;
        this.thresholdMeters = thresholdMeters > 0 ? thresholdMeters : 20.0;
        this.lastWrittenLocation = null; // force first write
        Log.i(TAG, "context set: docPath=" + docPath + " field=" + this.locationField
            + " db=" + (this.databaseId != null ? this.databaseId : "(default)")
            + " threshold=" + this.thresholdMeters + "m");
    }

    /**
     * Devuelve la instancia de FirebaseFirestore apropiada según
     * `databaseId`. null → default DB. Llamado en cada write.
     */
    private synchronized FirebaseFirestore firestore() {
        return databaseId != null
            ? FirebaseFirestore.getInstance(databaseId)
            : FirebaseFirestore.getInstance();
    }

    /**
     * Clears the configured context — subsequent location updates won't be
     * written until `setContext` is called again.
     */
    public synchronized void clearContext() {
        this.docPath = null;
        this.lastWrittenLocation = null;
        Log.i(TAG, "context cleared");
    }

    public synchronized boolean hasContext() {
        return docPath != null;
    }

    /**
     * Package-private decision method extracted from {@link #maybeWrite(Location)}
     * so it can be unit-tested without initializing Firebase. Returns true if a
     * write to Firestore should proceed for the given location.
     *
     * Reglas:
     *  - sin contexto configurado → no escribir
     *  - sin último escrito → primer write siempre procede
     *  - distancia >= threshold → procede
     *  - distancia < threshold → skip
     */
    synchronized boolean shouldWrite(@NonNull Location loc) {
        if (docPath == null) {
            return false;
        }
        if (lastWrittenLocation == null) {
            return true;
        }
        double distance = lastWrittenLocation.distanceTo(loc);
        if (distance < thresholdMeters) {
            Log.v(TAG, "skip — moved " + distance + "m < threshold " + thresholdMeters + "m");
            return false;
        }
        return true;
    }

    /**
     * Package-private accessor for tests — devuelve la última location
     * persistida internamente, sin tocar Firestore.
     */
    @Nullable
    synchronized Location getLastWrittenLocationForTest() {
        return lastWrittenLocation;
    }

    /**
     * Package-private setter for tests — permite simular que ya hubo un write
     * exitoso previo sin pasar por Firebase.
     */
    synchronized void setLastWrittenLocationForTest(@Nullable Location loc) {
        this.lastWrittenLocation = loc;
    }

    /**
     * Writes the location to Firestore if the driver moved >= threshold from
     * the last successful write. Returns the in-flight Task or null if the
     * write was skipped (no context, or below threshold).
     *
     * IMPORTANT: this runs ON THE CALLING THREAD (typically the location
     * callback thread). FirebaseFirestore SDK is thread-safe and offloads
     * the actual network call to its internal worker.
     */
    @Nullable
    public synchronized Task<Void> maybeWrite(@NonNull Location loc) {
        if (!shouldWrite(loc)) {
            return null;
        }

        Map<String, Object> coord = new HashMap<>();
        coord.put("lat", loc.getLatitude());
        coord.put("lng", loc.getLongitude());
        coord.put("accuracy", loc.getAccuracy());
        coord.put("updatedAt", FieldValue.serverTimestamp());

        Map<String, Object> update = new HashMap<>();
        update.put(locationField, coord);

        // Capture state for log/event
        final String capturedPath = docPath;
        final Location capturedLoc = new Location(loc);
        lastWrittenLocation = capturedLoc;

        Log.i(TAG, "writing to " + capturedPath + " lat=" + loc.getLatitude() + " lng=" + loc.getLongitude());

        final String capturedField = locationField;
        final double capturedLat = loc.getLatitude();
        final double capturedLng = loc.getLongitude();
        final double capturedAcc = loc.getAccuracy();

        Task<Void> task = firestore()
            .document(capturedPath)
            .set(update, SetOptions.merge());

        task.addOnSuccessListener(unused -> {
            Log.i(TAG, "write ok " + capturedPath);
            onWriteSuccess();
        }).addOnFailureListener(e -> {
            Log.e(TAG, "write FAILED " + capturedPath + ": " + e.getMessage(), e);
            // Encolar en SQLite local para sobrevivir kills del proceso.
            // Si el DAO no fue inicializado (test, Service no levantado), no-op.
            LocationQueueDao dao = LocationQueueDao.getInstance();
            if (dao != null) {
                dao.enqueue(capturedPath, capturedField, capturedLat, capturedLng, capturedAcc);
            }
        });

        return task;
    }

    /**
     * Callback interno tras un write exitoso. Cuando llegamos a
     * `FLUSH_EVERY_N` writes ok consecutivos, intentamos drenar la queue
     * offline. Piggy-back sobre writes exitosos (no usamos timer).
     */
    private synchronized void onWriteSuccess() {
        successfulWritesSinceLastFlush++;
        if (successfulWritesSinceLastFlush >= FLUSH_EVERY_N) {
            successfulWritesSinceLastFlush = 0;
            tryFlushQueue();
        }
    }

    /**
     * Drena un batch de la queue offline y lo escribe a Firestore. Cada fila
     * exitosa se borra del SQLite; las que fallen se quedan (con attempts
     * incrementado) para el proximo flush.
     *
     * Es publico para permitir flush manual desde el plugin (ej. al ganar
     * conectividad o al recibir un trigger del JS). Idempotente — si la
     * queue esta vacia, retorna sin hacer nada.
     */
    public void tryFlushQueue() {
        LocationQueueDao dao = LocationQueueDao.getInstance();
        if (dao == null) {
            return;
        }
        List<LocationQueueDao.QueuedLocation> batch = dao.peekBatch(FLUSH_BATCH_SIZE);
        if (batch.isEmpty()) {
            return;
        }
        Log.i(TAG, "tryFlushQueue draining " + batch.size() + " queued writes");

        // Incrementamos attempts antes del flush para que filas envenenadas
        // (que fallan permanentemente) queden trackeables aunque crashee el
        // proceso entre el peek y el delete.
        List<Long> ids = new ArrayList<>(batch.size());
        for (LocationQueueDao.QueuedLocation q : batch) ids.add(q.id);
        dao.incrementAttempts(ids);

        FirebaseFirestore fs = firestore();
        for (LocationQueueDao.QueuedLocation q : batch) {
            Map<String, Object> coord = new HashMap<>();
            coord.put("lat", q.lat);
            coord.put("lng", q.lng);
            coord.put("accuracy", q.accuracy);
            coord.put("updatedAt", FieldValue.serverTimestamp());
            Map<String, Object> update = new HashMap<>();
            update.put(q.field, coord);

            final long capturedId = q.id;
            fs.document(q.docPath)
                .set(update, SetOptions.merge())
                .addOnSuccessListener(unused -> {
                    Log.d(TAG, "flushed queued row id=" + capturedId);
                    List<Long> single = new ArrayList<>(1);
                    single.add(capturedId);
                    LocationQueueDao d = LocationQueueDao.getInstance();
                    if (d != null) d.delete(single);
                })
                .addOnFailureListener(e ->
                    Log.w(TAG, "flush failed for id=" + capturedId + ": " + e.getMessage())
                );
        }
    }
}
