//
//  BackgroundGeolocationFirestoreService.swift
//  CapacitorBackgroundGeolocationFirestore
//
//  Background-capable CoreLocation wrapper that writes location updates
//  DIRECTLY to Firestore (via `FirestoreWriter.shared`) from the native
//  `CLLocationManagerDelegate` callback. The JS bridge is also notified via
//  the `LocationDelegate` protocol for diagnostics, but it is NOT the
//  canonical write path — that way, even if the WebView is suspended (iOS
//  paused JS while app is backgrounded), location updates still reach
//  Firestore.
//
//  REQUIREMENTS (must be set by the consuming Capacitor app):
//
//  1. Info.plist
//     - `NSLocationWhenInUseUsageDescription` (string copy)
//     - `NSLocationAlwaysAndWhenInUseUsageDescription` (string copy)
//     - `UIBackgroundModes` must include `location`
//       (Xcode → Signing & Capabilities → Background Modes → Location updates)
//
//  2. Authorization
//     The consuming app is responsible for requesting `Always` authorization
//     BEFORE calling `start(...)`. This Service does NOT request permission
//     itself — it only checks the current status and bails with an error if
//     the user has not granted `authorizedAlways` or `authorizedWhenInUse`.
//
//  3. Persistent blue pill (iOS 16.4+)
//     iOS suspends the app in background if `distanceFilter > 0` and the
//     user doesn't move that distance. To keep the blue pill visible and
//     ensure continuous deliveries, the caller should pass `distanceFilter: 0`
//     and rely on `FirestoreWriter.shared` to throttle writes by distance
//     in JS-configured meters.
//

import CoreLocation
import Foundation
import os.log

#if os(iOS)

/// Callback protocol consumed by the Capacitor Plugin layer. Used ONLY for
/// JS-side diagnostics — the canonical Firestore write happens inside this
/// Service via `FirestoreWriter.shared.maybeWrite(_:)`.
@available(iOS 14.0, *)
public protocol LocationDelegate: AnyObject {
    /// Fired on every CoreLocation update, after the native Firestore write
    /// has been attempted. May not arrive at the JS layer if the WebView is
    /// suspended.
    func onLocation(_ location: CLLocation)

    /// Fired when CoreLocation returns an error or the Service cannot start
    /// (e.g. permission denied, location services disabled).
    func onError(_ message: String)
}

/// Singleton CoreLocation wrapper for background tracking. Mirrors the
/// Android `BackgroundGeolocationFirestoreService` foreground service.
///
/// Lifecycle:
///   1. `start(distanceFilter:delegate:)` — configure CLLocationManager and
///      begin `startUpdatingLocation()`. Idempotent — calling it twice with
///      a different delegate just swaps the delegate and re-applies config.
///   2. `stop()` — stop the watcher and clear the delegate.
///
/// Thread safety: the manager runs on the main thread (CoreLocation
/// requirement). All `start`/`stop` calls dispatch to main if needed.
@available(iOS 14.0, *)
public final class BackgroundGeolocationFirestoreService: NSObject {
    // MARK: - Singleton

    public static let shared = BackgroundGeolocationFirestoreService()

    // MARK: - State

    private let log = OSLog(
        subsystem: "com.ajuarezso.backgroundgeolocationfirestore",
        category: "BgGeoFirestoreSvc"
    )

    private let manager = CLLocationManager()
    private weak var delegate: LocationDelegate?
    private var isRunning: Bool = false

    // MARK: - Init

    private override init() {
        super.init()
        // Delegate must be set once on the manager. Per-call delegate
        // swapping happens via the `LocationDelegate` weak ref above.
        manager.delegate = self
    }

    // MARK: - Public API

    /// Start background location updates.
    ///
    /// - Parameters:
    ///   - distanceFilter: Minimum distance (meters) before the next callback.
    ///     Pass `0` on iOS to keep the blue pill persistent and let
    ///     `FirestoreWriter` handle distance throttling in JS-configured
    ///     meters. Any value > 0 risks iOS suspending the app in background.
    ///   - delegate: The Plugin instance (weak ref) that receives diagnostic
    ///     callbacks. The Service uses `FirestoreWriter.shared` directly for
    ///     the canonical native write.
    public func start(distanceFilter: Double, delegate: LocationDelegate) {
        let work = { [weak self] in
            guard let self = self else { return }
            self.delegate = delegate

            // Authorization gate — caller is responsible for requesting it.
            let status: CLAuthorizationStatus
            if #available(iOS 14.0, *) {
                status = self.manager.authorizationStatus
            } else {
                status = CLLocationManager.authorizationStatus()
            }

            guard status == .authorizedAlways || status == .authorizedWhenInUse else {
                let msg = "missing location authorization (status=\(status.rawValue)) — caller must request before start()"
                os_log("%{public}@", log: self.log, type: .error, "[BgGeoFirestoreSvc] \(msg)")
                delegate.onError(msg)
                return
            }

            guard CLLocationManager.locationServicesEnabled() else {
                let msg = "location services disabled at OS level"
                os_log("%{public}@", log: self.log, type: .error, "[BgGeoFirestoreSvc] \(msg)")
                delegate.onError(msg)
                return
            }

            // Apply config every start — caller may have changed distanceFilter.
            self.manager.desiredAccuracy = kCLLocationAccuracyBest
            self.manager.distanceFilter = distanceFilter > 0 ? distanceFilter : kCLDistanceFilterNone
            self.manager.allowsBackgroundLocationUpdates = true
            self.manager.pausesLocationUpdatesAutomatically = false
            self.manager.showsBackgroundLocationIndicator = true
            self.manager.activityType = .automotiveNavigation

            self.manager.startUpdatingLocation()
            self.isRunning = true

            os_log(
                "%{public}@",
                log: self.log,
                type: .info,
                "[BgGeoFirestoreSvc] started — distanceFilter=\(distanceFilter), auth=\(status.rawValue)"
            )
        }

        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.async(execute: work)
        }
    }

    /// Stop background location updates. Idempotent — safe to call when not
    /// running.
    public func stop() {
        let work = { [weak self] in
            guard let self = self else { return }
            guard self.isRunning else {
                os_log("%{public}@", log: self.log, type: .info, "[BgGeoFirestoreSvc] stop() called but not running — noop")
                return
            }
            self.manager.stopUpdatingLocation()
            self.isRunning = false
            self.delegate = nil
            os_log("%{public}@", log: self.log, type: .info, "[BgGeoFirestoreSvc] stopped")
        }

        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.async(execute: work)
        }
    }

    /// Current run state. Useful for the Plugin to expose `isTracking()` to JS.
    public var running: Bool {
        return isRunning
    }
}

// MARK: - CLLocationManagerDelegate

extension BackgroundGeolocationFirestoreService: CLLocationManagerDelegate {
    public func locationManager(
        _ manager: CLLocationManager,
        didUpdateLocations locations: [CLLocation]
    ) {
        guard let location = locations.last else { return }

        os_log(
            "%{public}@",
            log: log,
            type: .debug,
            "[BgGeoFirestoreSvc] didUpdateLocations lat=\(location.coordinate.latitude) lng=\(location.coordinate.longitude) acc=\(location.horizontalAccuracy)"
        )

        // 1. Native canonical write — does NOT depend on JS bridge being alive.
        FirestoreWriter.shared.maybeWrite(location)

        // 2. Diagnostic JS callback — may not arrive if WebView is suspended.
        delegate?.onLocation(location)
    }

    public func locationManager(
        _ manager: CLLocationManager,
        didFailWithError error: Error
    ) {
        let nsError = error as NSError
        // kCLErrorLocationUnknown (1) is transient — CoreLocation will retry
        // automatically; we don't propagate it as a hard error.
        if nsError.domain == kCLErrorDomain && nsError.code == CLError.locationUnknown.rawValue {
            os_log("%{public}@", log: log, type: .info, "[BgGeoFirestoreSvc] transient locationUnknown — ignoring")
            return
        }

        let msg = "CoreLocation error: \(nsError.domain) code=\(nsError.code) \(nsError.localizedDescription)"
        os_log("%{public}@", log: log, type: .error, "[BgGeoFirestoreSvc] \(msg)")
        delegate?.onError(msg)
    }

    public func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        os_log(
            "%{public}@",
            log: log,
            type: .info,
            "[BgGeoFirestoreSvc] authorization changed → \(status.rawValue)"
        )

        // If the user revokes authorization while we're running, stop and
        // surface the error to the JS layer.
        if isRunning && status != .authorizedAlways && status != .authorizedWhenInUse {
            let msg = "authorization revoked at runtime (status=\(status.rawValue)) — stopping tracker"
            os_log("%{public}@", log: log, type: .error, "[BgGeoFirestoreSvc] \(msg)")
            delegate?.onError(msg)
            stop()
        }
    }
}

#endif
