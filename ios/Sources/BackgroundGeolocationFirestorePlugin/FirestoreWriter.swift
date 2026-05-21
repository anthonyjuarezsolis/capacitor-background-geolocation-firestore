import Foundation
import CoreLocation
import FirebaseFirestore
import os.log

/// Singleton wrapper sobre `FirebaseFirestore` para escribir updates de
/// ubicación desde el servicio nativo en background. Usa el usuario Firebase
/// actualmente autenticado (manejado por la app Capacitor vía
/// `@capacitor-firebase/authentication` o equivalente) — no requiere manejo
/// explícito de tokens, el SDK refresca el ID token automáticamente.
///
/// Throttle: solo escribe si el conductor se movió al menos
/// `thresholdMeters` desde la última escritura exitosa. Esto previene la
/// quema de cuota de Firestore con frecuencias altas de GPS (simulación 5x,
/// conductores rápidos, etc.).
///
/// Thread-safety: el estado interno se protege con `os_unfair_lock`. Los
/// updates de ubicación pueden llegar desde cualquier hilo (típicamente el
/// hilo del `CLLocationManagerDelegate`), y el SDK de Firestore es
/// thread-safe — offloadea la llamada de red a su worker interno.
@objc public final class FirestoreWriter: NSObject {

    // MARK: - Singleton

    @objc public static let shared = FirestoreWriter()

    private override init() {
        super.init()
    }

    // MARK: - Logging

    private static let log = OSLog(
        subsystem: "com.ajuarezso.backgroundgeolocationfirestore",
        category: "FirestoreWriter"
    )
    private static let tag = "[FirestoreWriter]"

    // MARK: - State (guarded by `lock`)

    private var lock = os_unfair_lock_s()

    private var docPath: String?
    private var locationField: String = "currentLocation"
    private var thresholdMeters: Double = 20.0
    private var lastWrittenLocation: CLLocation?

    // MARK: - Public API

    /// Configura el writer. Llamar desde el lado JS vía el método
    /// `setFirestoreContext` del plugin antes de iniciar el tracking.
    @objc public func setContext(
        docPath: String,
        locationField: String?,
        thresholdMeters: Double
    ) {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        self.docPath = docPath
        self.locationField = locationField ?? "currentLocation"
        self.thresholdMeters = thresholdMeters > 0 ? thresholdMeters : 20.0
        self.lastWrittenLocation = nil // fuerza primera escritura

        os_log(
            "%{public}@ context set: docPath=%{public}@ field=%{public}@ threshold=%.1fm",
            log: Self.log,
            type: .info,
            Self.tag,
            docPath,
            self.locationField,
            self.thresholdMeters
        )
    }

    /// Limpia el contexto configurado — los siguientes updates de ubicación
    /// no se escribirán hasta que se vuelva a llamar `setContext`.
    @objc public func clearContext() {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        self.docPath = nil
        self.lastWrittenLocation = nil

        os_log(
            "%{public}@ context cleared",
            log: Self.log,
            type: .info,
            Self.tag
        )
    }

    @objc public func hasContext() -> Bool {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return docPath != nil
    }

    /// Escribe la ubicación en Firestore si el conductor se movió >= threshold
    /// desde la última escritura exitosa. La escritura es asíncrona y se
    /// dispara via el callback de Firestore (no bloquea el hilo llamador).
    ///
    /// IMPORTANTE: esta corre EN EL HILO LLAMADOR (típicamente el hilo del
    /// callback de ubicación). El SDK FirebaseFirestore es thread-safe y
    /// offloadea la llamada de red a su worker interno. Marca
    /// `lastWrittenLocation` al momento de encolar (no al completar) para
    /// evitar dispatches duplicados mientras el write está en vuelo.
    /// Decisión de escritura extraída de `maybeWrite(_:)` para poder ser
    /// unit-testeada sin inicializar Firebase. Devuelve `true` si la escritura
    /// debería proceder para la ubicación dada.
    ///
    /// Reglas:
    ///  - sin contexto configurado → no escribir
    ///  - sin último escrito → primer write siempre procede
    ///  - distancia >= threshold → procede
    ///  - distancia < threshold → skip
    internal func shouldWrite(_ location: CLLocation) -> Bool {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        guard self.docPath != nil else {
            return false
        }
        guard let last = self.lastWrittenLocation else {
            return true
        }
        let distance = location.distance(from: last)
        return distance >= self.thresholdMeters
    }

    /// Accessor interno para tests — devuelve la última location persistida
    /// internamente, sin tocar Firestore.
    internal func getLastWrittenLocationForTest() -> CLLocation? {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return self.lastWrittenLocation
    }

    /// Setter interno para tests — permite simular un write exitoso previo
    /// sin pasar por Firebase.
    internal func setLastWrittenLocationForTest(_ location: CLLocation?) {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        self.lastWrittenLocation = location
    }

    @objc public func maybeWrite(_ location: CLLocation) {
        os_unfair_lock_lock(&lock)

        guard let currentPath = self.docPath else {
            os_unfair_lock_unlock(&lock)
            return
        }

        if let last = self.lastWrittenLocation {
            let distance = location.distance(from: last)
            if distance < self.thresholdMeters {
                let threshold = self.thresholdMeters
                os_unfair_lock_unlock(&lock)
                os_log(
                    "%{public}@ skip — moved %.2fm < threshold %.2fm",
                    log: Self.log,
                    type: .debug,
                    Self.tag,
                    distance,
                    threshold
                )
                return
            }
        }

        // Capturar estado para log/escritura
        let capturedField = self.locationField
        let capturedLocation = location
        self.lastWrittenLocation = capturedLocation

        os_unfair_lock_unlock(&lock)

        let coord: [String: Any] = [
            "lat": capturedLocation.coordinate.latitude,
            "lng": capturedLocation.coordinate.longitude,
            "accuracy": capturedLocation.horizontalAccuracy,
            "updatedAt": FieldValue.serverTimestamp()
        ]

        let update: [String: Any] = [
            capturedField: coord
        ]

        os_log(
            "%{public}@ writing to %{public}@ lat=%f lng=%f",
            log: Self.log,
            type: .info,
            Self.tag,
            currentPath,
            capturedLocation.coordinate.latitude,
            capturedLocation.coordinate.longitude
        )

        Firestore.firestore()
            .document(currentPath)
            .setData(update, merge: true) { error in
                if let error = error {
                    os_log(
                        "%{public}@ write FAILED %{public}@: %{public}@",
                        log: Self.log,
                        type: .error,
                        Self.tag,
                        currentPath,
                        error.localizedDescription
                    )
                } else {
                    os_log(
                        "%{public}@ write ok %{public}@",
                        log: Self.log,
                        type: .info,
                        Self.tag,
                        currentPath
                    )
                }
            }
    }
}
