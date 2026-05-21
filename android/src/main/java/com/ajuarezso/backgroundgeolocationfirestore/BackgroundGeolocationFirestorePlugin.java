package com.ajuarezso.backgroundgeolocationfirestore;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.os.Build;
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

        // We rely on a bound service approach in production for the listener wiring,
        // but for simplicity here we use a static accessor in the service.
        // For now, the JS callbacks come via notifyListeners from the service directly.
        Log.i(TAG, "service start intent dispatched");
    }

    @PluginMethod
    public void stop(PluginCall call) {
        Context ctx = getContext();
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
        Double thresholdMeters = call.getDouble("writeThresholdMeters", 20.0);

        if (docPath == null || docPath.isEmpty()) {
            call.reject("docPath is required");
            return;
        }

        FirestoreWriter.getInstance().setContext(docPath, locationField, thresholdMeters);
        Log.i(TAG, "Firestore context set for docPath=" + docPath);
        call.resolve();
    }

    @PluginMethod
    public void clearFirestoreContext(PluginCall call) {
        FirestoreWriter.getInstance().clearContext();
        call.resolve();
    }

    /**
     * Emit a location event to JS. Called by the service via setListener().
     * If JS is suspended (background WebView), this just gets queued — but
     * the native Firestore write already happened, so the data is safe.
     */
    void notifyLocation(Location loc) {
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
}
