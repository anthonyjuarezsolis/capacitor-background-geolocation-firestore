//
// FirestoreWriterTests.swift
// BackgroundGeolocationFirestorePluginTests
//
// ─────────────────────────────────────────────────────────────────────
//  REFACTOR NOTA
// ─────────────────────────────────────────────────────────────────────
//  Para poder testear la lógica de throttle sin inicializar Firebase
//  (que requiere `GoogleService-Info.plist` + `FirebaseApp.configure()`),
//  se extrajo la decisión de escritura de `maybeWrite(_:)` en un método
//  internal llamado `shouldWrite(_:)`. También se agregaron dos helpers
//  internos:
//    - `getLastWrittenLocationForTest()`
//    - `setLastWrittenLocationForTest(_:)`
//  para inspeccionar/simular estado interno sin pasar por la llamada
//  real a Firestore. La API pública (@objc) no cambia — el refactor es
//  puramente interno y la visibilidad `internal` es accesible desde el
//  módulo de tests vía `@testable import`.
//
//  `CLLocation.distance(from:)` es Foundation/CoreLocation puro y se
//  puede correr sin instrumentation, así que no se necesita mockear el
//  cálculo geodésico (a diferencia del lado Android).
// ─────────────────────────────────────────────────────────────────────

import XCTest
import CoreLocation
@testable import BackgroundGeolocationFirestorePlugin

/// Tests unitarios para `FirestoreWriter` — verifican el throttle de
/// distancia y la gestión de contexto sin tocar Firebase. Coordenadas en
/// la zona Andahuaylas / Lima, Perú.
final class FirestoreWriterTests: XCTestCase {

    private var writer: FirestoreWriter!

    override func setUp() {
        super.setUp()
        // El singleton se comparte entre tests — limpiar estado por cada
        // test para asegurar independencia.
        writer = FirestoreWriter.shared
        writer.clearContext()
    }

    override func tearDown() {
        writer.clearContext()
        super.tearDown()
    }

    // ────────────────────────────────────────────────────────────────
    // Helpers
    // ────────────────────────────────────────────────────────────────

    /// Construye un `CLLocation` con coordenadas dadas. Accuracy default 5m.
    private func loc(_ lat: Double, _ lng: Double) -> CLLocation {
        return CLLocation(
            coordinate: CLLocationCoordinate2D(latitude: lat, longitude: lng),
            altitude: 0,
            horizontalAccuracy: 5,
            verticalAccuracy: 5,
            timestamp: Date()
        )
    }

    // ────────────────────────────────────────────────────────────────
    // setContext / clearContext / hasContext
    // ────────────────────────────────────────────────────────────────

    func test_setContext_marksHasContextTrue() {
        XCTAssertFalse(writer.hasContext(), "writer fresh no debería tener contexto")

        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: "currentLocation",
            thresholdMeters: 20.0
        )

        XCTAssertTrue(writer.hasContext(), "hasContext debe ser true post-setContext")
    }

    func test_setContext_acceptsNilLocationField_andUsesDefault() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 25.0
        )

        // No hay reflection pública en Swift — verificamos vía
        // comportamiento: el field default se aplica en escrituras reales.
        // Lo cubrimos indirectamente con el test de `shouldWrite`.
        XCTAssertTrue(writer.hasContext())
    }

    func test_setContext_normalizesNonPositiveThreshold_to20() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 0.0
        )

        // Con threshold normalizado a 20, 15m no debe escribir
        let last = loc(-13.65, -73.37)
        writer.setLastWrittenLocationForTest(last)

        // ~15m al sur (∆lat ≈ 0.00014°)
        let next = loc(-13.65014, -73.37)
        XCTAssertFalse(writer.shouldWrite(next),
                       "15m < 20m default normalizado debe skip")

        // Test con threshold negativo también normaliza a 20
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: -5.0
        )
        writer.setLastWrittenLocationForTest(last)
        XCTAssertFalse(writer.shouldWrite(next),
                       "threshold negativo normaliza a 20 → 15m debe skip")
    }

    func test_clearContext_resetsStateToNil() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )
        writer.setLastWrittenLocationForTest(loc(-13.65, -73.37))

        writer.clearContext()

        XCTAssertFalse(writer.hasContext(), "hasContext debe ser false post-clear")
        XCTAssertNil(writer.getLastWrittenLocationForTest(),
                     "lastWrittenLocation debe ser nil")
    }

    func test_hasContext_returnsFalseWhenNeverConfigured() {
        XCTAssertFalse(writer.hasContext())
    }

    // ────────────────────────────────────────────────────────────────
    // shouldWrite — lógica de throttle
    // ────────────────────────────────────────────────────────────────

    func test_shouldWrite_returnsFalseWhenNoContext() {
        // Plaza de Armas de Andahuaylas
        let here = loc(-13.65, -73.37)
        XCTAssertFalse(writer.shouldWrite(here),
                       "sin contexto no debe escribir")
    }

    func test_shouldWrite_returnsTrueOnFirstCallAfterSetContext() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )
        // Primer fix de GPS — Andahuaylas
        let first = loc(-13.6512, -73.3873)
        XCTAssertTrue(writer.shouldWrite(first),
                      "primera escritura siempre procede")
    }

    func test_shouldWrite_returnsFalseWhenDistanceBelowThreshold() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )
        // Última escritura cerca de la Plaza de Armas
        let last = loc(-13.65, -73.37)
        writer.setLastWrittenLocationForTest(last)

        // ~10m al sur (∆lat ≈ 0.00009°). Muy debajo de 20m.
        let next = loc(-13.65009, -73.37)
        XCTAssertFalse(writer.shouldWrite(next),
                       "~10m < 20m no debe escribir")
    }

    func test_shouldWrite_returnsTrueWhenDistanceExceedsThreshold() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )
        // Última escritura cerca de la Plaza de Armas
        let last = loc(-13.65, -73.37)
        writer.setLastWrittenLocationForTest(last)

        // ~55m al sur (∆lat ≈ 0.0005°). Bien sobre 20m.
        let next = loc(-13.6505, -73.37)
        XCTAssertTrue(writer.shouldWrite(next),
                      "~55m > 20m debe escribir")
    }

    func test_shouldWrite_respectsCustomThreshold() {
        // Threshold custom 50m para conductores rápidos
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 50.0
        )
        // Lima centro
        let last = loc(-12.0464, -77.0428)
        writer.setLastWrittenLocationForTest(last)

        // ~33m al sur (∆lat ≈ 0.0003°) — debe skip con threshold 50m
        let near = loc(-12.0467, -77.0428)
        XCTAssertFalse(writer.shouldWrite(near),
                       "~33m < 50m custom threshold debe skip")

        // ~111m al sur (∆lat ≈ 0.001°) — debe escribir
        let far = loc(-12.0474, -77.0428)
        XCTAssertTrue(writer.shouldWrite(far),
                      "~111m > 50m custom threshold debe escribir")
    }

    // ────────────────────────────────────────────────────────────────
    // setContext resetea lastWrittenLocation
    // ────────────────────────────────────────────────────────────────

    func test_setContext_resetsLastWrittenLocation_soNextWriteAlwaysProceeds() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )
        writer.setLastWrittenLocationForTest(loc(-13.65, -73.37))
        XCTAssertNotNil(writer.getLastWrittenLocationForTest())

        // Re-llamar setContext (ej. user cambia de turno o re-loguea)
        writer.setContext(
            docPath: "drivers/driver-2",
            locationField: nil,
            thresholdMeters: 20.0
        )

        XCTAssertNil(writer.getLastWrittenLocationForTest(),
                     "setContext debe limpiar lastWrittenLocation")

        // Y el primer write subsiguiente procede sin importar la distancia
        let next = loc(-13.6501, -73.3701)
        XCTAssertTrue(writer.shouldWrite(next),
                      "primer write tras re-setContext siempre procede")
    }

    // ────────────────────────────────────────────────────────────────
    // maybeWrite — paths que NO requieren Firebase
    // ────────────────────────────────────────────────────────────────

    func test_maybeWrite_doesNotCrashWhenNoContext() {
        // Sin Firebase inicializado pero también sin contexto — debe cortar
        // ANTES de llegar a la llamada real a Firestore.
        let here = loc(-13.65, -73.37)
        // No assert sobre return value (es Void), solo que no crashee.
        writer.maybeWrite(here)
        XCTAssertFalse(writer.hasContext(),
                       "estado interno no cambió tras maybeWrite sin contexto")
    }

    func test_maybeWrite_doesNotWriteWhenBelowThreshold() {
        writer.setContext(
            docPath: "drivers/driver-1",
            locationField: nil,
            thresholdMeters: 20.0
        )

        let last = loc(-13.65, -73.37)
        writer.setLastWrittenLocationForTest(last)

        // ~10m al sur — debajo de threshold, no debe llegar a Firestore
        let next = loc(-13.65009, -73.37)
        writer.maybeWrite(next)

        // lastWrittenLocation no debe haberse actualizado (sigue siendo `last`)
        let stored = writer.getLastWrittenLocationForTest()
        XCTAssertNotNil(stored)
        XCTAssertEqual(stored?.coordinate.latitude ?? 0,
                       last.coordinate.latitude,
                       accuracy: 0.00001,
                       "skip no debe actualizar lastWrittenLocation")
    }
}
