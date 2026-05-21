import Foundation
import os.log

/// Item encolado en disco que representa una escritura de ubicación que
/// no pudo persistirse en Firestore (típicamente por falta de red o
/// porque el proceso fue killed antes de que el SDK pudiera flushear su
/// cola interna).
///
/// El SDK de Firestore ya tiene persistencia offline, pero si el proceso
/// es terminado por el OS (memory pressure, force-kill por el usuario,
/// crash) entre el momento del `setData` y el ACK del servidor, esa
/// escritura se pierde. Este cache es una segunda red de seguridad basada
/// en archivo JSON que sobrevive a kills del proceso.
public struct QueuedLocation: Codable, Equatable {
    /// Path del documento Firestore destino (ej. `tenants/abc/drivers/xyz`).
    public let docPath: String
    /// Nombre del field donde se escribe el mapa de ubicación
    /// (típicamente `currentLocation`).
    public let field: String
    public let lat: Double
    public let lng: Double
    public let accuracy: Double
    /// Timestamp del cliente al momento de encolar — se usa para
    /// `pruneOld` y, opcionalmente, para reconstruir el orden temporal
    /// si se quiere escribir el original en vez del momento del flush.
    public let clientTimestamp: TimeInterval
    /// Número de intentos de flush ya realizados — se usa para descartar
    /// items "venenosos" que fallan repetidamente.
    public var attempts: Int

    public init(
        docPath: String,
        field: String,
        lat: Double,
        lng: Double,
        accuracy: Double,
        clientTimestamp: TimeInterval,
        attempts: Int = 0
    ) {
        self.docPath = docPath
        self.field = field
        self.lat = lat
        self.lng = lng
        self.accuracy = accuracy
        self.clientTimestamp = clientTimestamp
        self.attempts = attempts
    }
}

/// Cache en archivo (JSON) de escrituras de ubicación pendientes que
/// fallaron al impactar Firestore. Singleton, thread-safe vía una
/// `DispatchQueue` serial.
///
/// Path canon: `Application Support/BgGeoFirestore/queue.json`. Se elige
/// Application Support en vez de Documents porque NO es backupeable a
/// iCloud y NO es accesible vía Files.app — un cache puramente interno.
///
/// Capacidad máxima: 1000 entradas. Si se intenta encolar superando ese
/// límite, se descartan las más antiguas (FIFO). Esto evita que un device
/// offline durante días termine acumulando un archivo de cientos de MB
/// que ralentice cada `enqueue`.
public final class LocationQueueCache {

    // MARK: - Singleton

    public static let shared = LocationQueueCache()

    // MARK: - Logging

    private static let log = OSLog(
        subsystem: "com.ajuarezso.backgroundgeolocationfirestore",
        category: "LocationQueueCache"
    )
    private static let tag = "[LocationQueueCache]"

    // MARK: - Config

    /// Tope superior del archivo. Por encima de este número se descartan
    /// las entradas más antiguas (FIFO drop).
    private let maxEntries: Int = 1000

    // MARK: - State

    /// Cola serial para serializar lecturas/escrituras del archivo y
    /// proteger cualquier estado interno. Todas las APIs públicas son
    /// síncronas y hacen `queue.sync` internamente.
    private let queue = DispatchQueue(
        label: "com.ajuarezso.backgroundgeolocationfirestore.LocationQueueCache",
        qos: .utility
    )

    /// URL al archivo de cola. Lazy porque crear el directorio
    /// `Application Support/BgGeoFirestore/` puede fallar (caso raro: FS
    /// read-only) y queremos loggearlo, no crashear el init.
    private lazy var fileURL: URL? = Self.buildFileURL()

    private let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.outputFormatting = [.sortedKeys]
        return e
    }()
    private let decoder = JSONDecoder()

    private init() {}

    // MARK: - Public API

    /// Agrega un item al final de la cola. Si la cola supera
    /// `maxEntries`, descarta los más antiguos (FIFO).
    public func enqueue(_ item: QueuedLocation) {
        queue.sync {
            var items = self.readUnsafe()
            items.append(item)
            if items.count > self.maxEntries {
                let dropped = items.count - self.maxEntries
                items.removeFirst(dropped)
                os_log(
                    "%{public}@ enqueue dropped %d oldest (cap=%d)",
                    log: Self.log,
                    type: .info,
                    Self.tag,
                    dropped,
                    self.maxEntries
                )
            }
            self.writeUnsafe(items)
        }
    }

    /// Devuelve hasta `limit` items en orden FIFO (los más antiguos
    /// primero). NO los remueve — usar `remove(_:)` tras un flush
    /// exitoso.
    public func peekBatch(limit: Int) -> [QueuedLocation] {
        queue.sync {
            let items = self.readUnsafe()
            guard limit > 0 else { return [] }
            return Array(items.prefix(limit))
        }
    }

    /// Cuenta total de items en la cola — útil para tests y métricas.
    public func count() -> Int {
        queue.sync { self.readUnsafe().count }
    }

    /// Remueve items que matchean exactamente (por value equality) los
    /// dados. Se llama tras un flush exitoso.
    public func remove(_ items: [QueuedLocation]) {
        guard !items.isEmpty else { return }
        queue.sync {
            var current = self.readUnsafe()
            for target in items {
                if let idx = current.firstIndex(of: target) {
                    current.remove(at: idx)
                }
            }
            self.writeUnsafe(current)
        }
    }

    /// Incrementa el contador `attempts` de los items dados. Se usa para
    /// rastrear items "venenosos" que fallan repetidamente; el caller
    /// puede descartarlos al pasar cierto umbral.
    public func incrementAttempts(_ items: [QueuedLocation]) {
        guard !items.isEmpty else { return }
        queue.sync {
            var current = self.readUnsafe()
            for target in items {
                if let idx = current.firstIndex(of: target) {
                    current[idx].attempts += 1
                }
            }
            self.writeUnsafe(current)
        }
    }

    /// Descarta items cuyo `clientTimestamp` sea más antiguo que
    /// `maxAge` segundos respecto a ahora. Llamar periódicamente
    /// (por ejemplo en cada `flushQueue`) para que el archivo no se
    /// llene de ubicaciones obsoletas que ya no aportan info útil.
    public func pruneOld(maxAge: TimeInterval) {
        queue.sync {
            let cutoff = Date().timeIntervalSince1970 - maxAge
            let before = self.readUnsafe()
            let after = before.filter { $0.clientTimestamp >= cutoff }
            let dropped = before.count - after.count
            if dropped > 0 {
                os_log(
                    "%{public}@ pruneOld dropped %d entries older than %.0fs",
                    log: Self.log,
                    type: .info,
                    Self.tag,
                    dropped,
                    maxAge
                )
                self.writeUnsafe(after)
            }
        }
    }

    /// Borra completamente el archivo de cola. Útil para tests y para
    /// `clearContext` si se decidiera limpiar también la cola al
    /// desconfigurar.
    public func clearAll() {
        queue.sync {
            self.writeUnsafe([])
        }
    }

    // MARK: - File IO (debe llamarse SIEMPRE desde `queue`)

    /// Lee y deserializa el archivo de cola. Si no existe o el JSON está
    /// corrupto, devuelve `[]` y loggea — nunca crashea.
    private func readUnsafe() -> [QueuedLocation] {
        guard let url = self.fileURL else { return [] }
        guard FileManager.default.fileExists(atPath: url.path) else {
            return []
        }
        do {
            let data = try Data(contentsOf: url)
            if data.isEmpty { return [] }
            return try self.decoder.decode([QueuedLocation].self, from: data)
        } catch {
            os_log(
                "%{public}@ read FAILED, reseting: %{public}@",
                log: Self.log,
                type: .error,
                Self.tag,
                error.localizedDescription
            )
            // Archivo corrupto — lo limpiamos para que el siguiente
            // enqueue no siga fallando indefinidamente.
            try? FileManager.default.removeItem(at: url)
            return []
        }
    }

    /// Escribe la cola al archivo. `atomic: true` garantiza que un crash
    /// a mitad de write no deje un JSON medio escrito.
    private func writeUnsafe(_ items: [QueuedLocation]) {
        guard let url = self.fileURL else { return }
        do {
            let data = try self.encoder.encode(items)
            try data.write(to: url, options: [.atomic])
        } catch {
            os_log(
                "%{public}@ write FAILED: %{public}@",
                log: Self.log,
                type: .error,
                Self.tag,
                error.localizedDescription
            )
        }
    }

    // MARK: - Helpers

    /// Construye la URL `Application Support/BgGeoFirestore/queue.json`,
    /// creando el directorio si no existe.
    private static func buildFileURL() -> URL? {
        do {
            let baseURL = try FileManager.default.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: true
            )
            let dirURL = baseURL.appendingPathComponent("BgGeoFirestore", isDirectory: true)
            if !FileManager.default.fileExists(atPath: dirURL.path) {
                try FileManager.default.createDirectory(
                    at: dirURL,
                    withIntermediateDirectories: true
                )
            }
            return dirURL.appendingPathComponent("queue.json", isDirectory: false)
        } catch {
            os_log(
                "%{public}@ buildFileURL FAILED: %{public}@",
                log: Self.log,
                type: .error,
                Self.tag,
                error.localizedDescription
            )
            return nil
        }
    }
}
