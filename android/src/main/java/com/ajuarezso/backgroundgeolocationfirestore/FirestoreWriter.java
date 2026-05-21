package com.ajuarezso.backgroundgeolocationfirestore;

import android.location.Location;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.tasks.Task;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;

import java.util.HashMap;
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
    private double thresholdMeters = 20.0;

    private @Nullable Location lastWrittenLocation;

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
     */
    public synchronized void setContext(
        @NonNull String docPath,
        @Nullable String locationField,
        double thresholdMeters
    ) {
        this.docPath = docPath;
        this.locationField = locationField != null ? locationField : "currentLocation";
        this.thresholdMeters = thresholdMeters > 0 ? thresholdMeters : 20.0;
        this.lastWrittenLocation = null; // force first write
        Log.i(TAG, "context set: docPath=" + docPath + " field=" + this.locationField + " threshold=" + this.thresholdMeters + "m");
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

        Task<Void> task = FirebaseFirestore.getInstance()
            .document(capturedPath)
            .set(update, com.google.firebase.firestore.SetOptions.merge());

        task.addOnSuccessListener(unused ->
            Log.i(TAG, "write ok " + capturedPath)
        ).addOnFailureListener(e ->
            Log.e(TAG, "write FAILED " + capturedPath + ": " + e.getMessage(), e)
        );

        return task;
    }
}
