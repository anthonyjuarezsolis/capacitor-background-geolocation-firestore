import Foundation
import Capacitor
import CoreLocation
import FirebaseFirestore

#if os(iOS)

/**
 * Plugin Capacitor para geolocalización en background con escritura nativa
 * directa a Firestore. Equivalente iOS del `BackgroundGeolocationFirestorePlugin`
 * Java/Android.
 *
 * Responsabilidades:
 *  - Pedir permisos `When In Use` y luego `Always` (autorización para background).
 *  - Delegar la captura de locations al `BackgroundGeolocationFirestoreService`
 *    (wrapper Swift sobre `CLLocationManager` con `allowsBackgroundLocationUpdates`
 *    y `showsBackgroundLocationIndicator` activos para mantener el "blue pill"
 *    persistente — distanceFilter típicamente 0 en iOS).
 *  - Mantener vivo el `PluginCall` de `start()` con `keepAlive = true` para
 *    poder emitir cada location update al callback JS.
 *  - Pasar el contexto Firestore al `FirestoreWriter.shared` para que las
 *    escrituras ocurran nativamente desde Swift, independientes del estado
 *    del WebView (que iOS sí mantiene vivo bastante más que Android, pero
 *    igual queremos resiliencia frente a suspensión).
 *
 * NOTA: en iOS no existe el concepto de foreground service como en Android.
 * El equivalente es el `background mode` "location" en `Info.plist` +
 * `allowsBackgroundLocationUpdates = true`. Los args `backgroundTitle` y
 * `backgroundMessage` se reciben pero NO se usan en iOS (el sistema controla
 * el "Maps is using your location" pill por su cuenta) — se mantienen en la
 * API por paridad con Android.
 */
@available(iOS 14.0, *)
@objc(BackgroundGeolocationFirestorePlugin)
public class BackgroundGeolocationFirestorePlugin: CAPPlugin, CAPBridgedPlugin {

    public let identifier = "BackgroundGeolocationFirestorePlugin"
    public let jsName = "BackgroundGeolocationFirestore"

    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "start", returnType: CAPPluginReturnCallback),
        CAPPluginMethod(name: "stop", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setFirestoreContext", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "clearFirestoreContext", returnType: CAPPluginReturnPromise),
    ]

    private static let TAG = "BgGeoFirestorePlugin"

    /// Call de `start()` retenido para entregar location updates al JS
    /// múltiples veces (`keepAlive = true`). Equivalente al `savedStartCall`
    /// del lado Android.
    private var savedStartCall: CAPPluginCall?

    /// Service nativo que maneja `CLLocationManager`. Asumimos que su API
    /// expone `start(distanceFilter:)`, `stop()` y un delegate/closure-based
    /// callback hacia este plugin.
    private lazy var service: BackgroundGeolocationFirestoreService = {
        let svc = BackgroundGeolocationFirestoreService()
        svc.delegate = self
        return svc
    }()

    /// Pedido de autorización en curso. Mientras está seteado, los cambios
    /// de status de `CLLocationManager` continúan el flow de `start()`.
    private var pendingAuthCall: CAPPluginCall?

    // MARK: - Lifecycle

    public override func load() {
        super.load()
        CAPLog.print("[\(Self.TAG)] plugin loaded")
    }

    // MARK: - start

    /**
     * Inicia el watcher nativo. Pide permisos `Always` si `requestPermissions`
     * es true y la autorización actual no lo cubre.
     *
     * El call queda con `keepAlive = true` para emitir cada update como un
     * `resolve()` nuevo (patrón Capacitor para callbacks recurrentes).
     */
    @objc func start(_ call: CAPPluginCall) {
        let requestPermissions = call.getBool("requestPermissions", true)

        let status = service.currentAuthorizationStatus()
        if requestPermissions && status != .authorizedAlways {
            // Guardamos el call y disparamos el request. El service nos
            // avisa via delegate cuando el status cambia.
            call.keepAlive = true
            pendingAuthCall = call
            savedStartCall = call

            // Si el status es notDetermined, primero `WhenInUse`, luego en
            // un segundo paso el service pedirá `Always`. Esa lógica vive
            // adentro del service para mantener el flow centralizado.
            service.requestAuthorization()
            return
        }

        if status == .denied || status == .restricted {
            call.reject("Location permission denied", "NOT_AUTHORIZED")
            return
        }

        actuallyStart(call)
    }

    /**
     * Lanza efectivamente el watcher después de validar permisos. Marca el
     * call como `keepAlive` y guarda referencia para emitir updates.
     */
    private func actuallyStart(_ call: CAPPluginCall) {
        call.keepAlive = true
        savedStartCall = call

        // backgroundTitle / backgroundMessage se ignoran en iOS — el sistema
        // controla el indicator. Se siguen leyendo solo para no romper la
        // forma del call.
        _ = call.getString("backgroundTitle", "Tracking active")
        _ = call.getString("backgroundMessage", "Sharing your location")

        // iOS recomienda `kCLDistanceFilterNone` (0) para mantener el blue
        // pill persistente. Android usa 5+ para evitar rate limit. El default
        // del plugin sigue la convención iOS-friendly.
        let distanceFilter = call.getDouble("distanceFilter") ?? 0.0

        service.start(distanceFilter: distanceFilter)
        CAPLog.print("[\(Self.TAG)] service started, distanceFilter=\(distanceFilter)")
    }

    // MARK: - stop

    /**
     * Detiene el watcher y libera el call retenido. Después de esto, el
     * callback JS de `start()` ya no recibe más updates.
     */
    @objc func stop(_ call: CAPPluginCall) {
        service.stop()
        if let saved = savedStartCall {
            bridge?.releaseCall(saved)
            savedStartCall = nil
        }
        pendingAuthCall = nil
        call.resolve()
    }

    // MARK: - setFirestoreContext

    /**
     * Configura el path Firestore donde el plugin va a escribir cada update
     * directamente desde Swift, sin pasar por el JS bridge. Sobrevive a la
     * suspensión del WebView (que en iOS es menos agresiva que Android, pero
     * igual puede ocurrir bajo presión de memoria).
     *
     * El `idToken` se refresca llamando este mismo método con el token nuevo
     * antes de que expire (1h).
     */
    @objc func setFirestoreContext(_ call: CAPPluginCall) {
        guard let docPath = call.getString("docPath"), !docPath.isEmpty else {
            call.reject("docPath is required")
            return
        }

        let locationField = call.getString("locationField", "currentLocation") ?? "currentLocation"
        let projectId = call.getString("projectId") ?? ""
        let idToken = call.getString("idToken") ?? ""
        let writeThresholdMeters = call.getDouble("writeThresholdMeters") ?? 20.0

        FirestoreWriter.shared.setContext(
            docPath: docPath,
            locationField: locationField,
            projectId: projectId,
            idToken: idToken,
            writeThresholdMeters: writeThresholdMeters
        )
        CAPLog.print("[\(Self.TAG)] Firestore context set for docPath=\(docPath)")
        call.resolve()
    }

    // MARK: - clearFirestoreContext

    /**
     * Limpia el contexto Firestore. El watcher sigue activo pero ya no
     * escribe nativamente — útil cuando el user hace logout o cambia de rol.
     */
    @objc func clearFirestoreContext(_ call: CAPPluginCall) {
        FirestoreWriter.shared.clearContext()
        call.resolve()
    }
}

// MARK: - BackgroundGeolocationFirestoreServiceDelegate

/**
 * Protocolo que el `BackgroundGeolocationFirestoreService` usa para informar
 * al plugin sobre location updates, cambios de autorización y errores. La
 * implementación del service vive en otro archivo Swift (otro agente la está
 * escribiendo) — acá solo definimos el contrato.
 */
@available(iOS 14.0, *)
protocol BackgroundGeolocationFirestoreServiceDelegate: AnyObject {
    func service(_ service: BackgroundGeolocationFirestoreService, didReceiveLocation location: CLLocation)
    func service(_ service: BackgroundGeolocationFirestoreService, didChangeAuthorization status: CLAuthorizationStatus)
    func service(_ service: BackgroundGeolocationFirestoreService, didFailWithError error: Error)
    func service(_ service: BackgroundGeolocationFirestoreService, didWriteToFirestore docPath: String, success: Bool, error: String?)
}

@available(iOS 14.0, *)
extension BackgroundGeolocationFirestorePlugin: BackgroundGeolocationFirestoreServiceDelegate {

    /**
     * Llega un location update — lo empujamos al callback JS. Equivalente a
     * `notifyLocation(Location)` del lado Android.
     *
     * NOTA: si el JS bridge está suspendido (background, app no activa), el
     * `resolve()` se encola y se entrega cuando el WebView vuelve a vivir.
     * Mientras tanto, `FirestoreWriter` ya escribió el location nativamente,
     * así que la data está a salvo.
     */
    func service(_ service: BackgroundGeolocationFirestoreService, didReceiveLocation location: CLLocation) {
        guard let call = savedStartCall else { return }

        var data: [String: Any] = [
            "latitude": location.coordinate.latitude,
            "longitude": location.coordinate.longitude,
            "accuracy": location.horizontalAccuracy,
            "altitude": location.altitude,
            "speed": location.speed,
            "bearing": location.course,
            "time": Int(location.timestamp.timeIntervalSince1970 * 1000),
        ]

        // Normalizar valores inválidos de iOS (-1 = "no medido"). Mantenerlos
        // crudos sería confuso para el consumer JS.
        if location.horizontalAccuracy < 0 { data["accuracy"] = nil }
        if location.speed < 0 { data["speed"] = nil }
        if location.course < 0 { data["bearing"] = nil }

        call.resolve(data)
    }

    /**
     * Cambió el authorization status. Si veníamos esperando una autorización
     * (`pendingAuthCall != nil`), encadenamos el resto del flow:
     *  - `authorizedAlways` o `authorizedWhenInUse` → seguimos a `actuallyStart`.
     *  - `denied` o `restricted` → rechazamos el call.
     *  - `notDetermined` → el sistema todavía no decidió, esperamos otro evento.
     */
    func service(_ service: BackgroundGeolocationFirestoreService, didChangeAuthorization status: CLAuthorizationStatus) {
        guard let call = pendingAuthCall else { return }

        switch status {
        case .authorizedAlways, .authorizedWhenInUse:
            pendingAuthCall = nil
            actuallyStart(call)
        case .denied, .restricted:
            pendingAuthCall = nil
            if let saved = savedStartCall {
                bridge?.releaseCall(saved)
                savedStartCall = nil
            }
            call.reject("Location permission denied", "NOT_AUTHORIZED")
        case .notDetermined:
            // Esperando decisión del user — no hacemos nada.
            break
        @unknown default:
            pendingAuthCall = nil
            call.reject("Unknown authorization status", "NOT_AUTHORIZED")
        }
    }

    /**
     * Error del `CLLocationManager`. Lo propagamos al callback JS sin matar
     * el watcher — `CLLocationManager` se recupera solo de la mayoría de
     * errores (red, etc.).
     */
    func service(_ service: BackgroundGeolocationFirestoreService, didFailWithError error: Error) {
        guard let call = savedStartCall else { return }
        call.reject(error.localizedDescription, nil, error)
    }

    /**
     * El `FirestoreWriter` reportó el resultado de una escritura nativa.
     * Lo notificamos al evento `firestoreWrite` para diagnóstico desde JS.
     * No bloqueamos nada — es solo telemetría.
     */
    func service(_ service: BackgroundGeolocationFirestoreService, didWriteToFirestore docPath: String, success: Bool, error: String?) {
        var data: [String: Any] = [
            "docPath": docPath,
            "success": success,
        ]
        if let err = error {
            data["error"] = err
        }
        notifyListeners("firestoreWrite", data: data)
    }
}

#endif
